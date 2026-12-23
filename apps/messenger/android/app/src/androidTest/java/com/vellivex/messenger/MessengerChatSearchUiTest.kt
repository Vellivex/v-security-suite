package com.vellivex.messenger

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerChatSearchUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun inboxMessageResultSelectsExactRoomAndVanishesWhenBlocked() {
        val owner = "@me:test.invalid"
        val peer = "@other:test.invalid"
        val chat = MessengerRoom("!chat:test.invalid", "Weekend plans", peer, MessengerMembership.Joined,
            true, true, contactKeyRevision = ContactKeyRevision("test"))
        val policy = mutableStateOf(MessengerSafetyPolicy())
        val fixture = MessengerState(userId = owner, rooms = listOf(chat),
            connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready)
        val example = MessengerMessage("\$sample", peer, "Next train at noon", 1_620_000_000_000L,
            false, MessengerDelivery.Received)
        var results = InboxMessagePage()
        runBlocking {
            searchInboxMessages(owner, fixture.rooms, policy.value, null, "train", ChatSearchFilter.All,
                read = { listOf(example) }, progress = { results = it })
        }
        val showMessages = mutableStateOf(false)
        var selected: InboxJump? = null
        compose.setContent {
            VxTheme {
                Column {
                    InboxSearchTabs(showMessages.value) { showMessages.value = it }
                    if (showMessages.value) InboxMessageResults(fixture, fixture.rooms, emptyMap(),
                        policy.value, "train", ChatSearchFilter.All, {}, false, {}, results, retry = {},
                        open = { selected = it.target })
                }
            }
        }
        compose.onNodeWithContentDescription("Search in messages").performClick()
        compose.onNodeWithText("1 matching message").assertIsDisplayed()
        compose.onNodeWithText(example.text).performClick()
        compose.runOnIdle {
            assertEquals(chat.id, selected?.room)
            assertEquals(example.id, selected?.event)
            policy.value = policy.value.phoneBlock(peer, group = false, block = true)
        }
        compose.onNodeWithText(example.text).assertDoesNotExist()
    }

    @Test fun movesBetweenMatchesAndKeepsTheSelectionWhenLoadingEarlierMessages() {
        val room = MessengerRoom("!search:test.invalid", "Contact", "@contact:test.invalid",
            MessengerMembership.Joined, true, true)
        fun row(i: Int) = MessengerMessage("\$event$i", "@contact:test.invalid",
            if (i % 30 == 0) "Match $i" else "Other $i", 1_800_000_000_000L + i, false, MessengerDelivery.Received)
        val messages = mutableStateOf((1..60).map(::row))
        val actions = MessengerChatActions(reply = { _, _, _ -> }, react = { _, _, _ -> },
            earlier = { done -> messages.value = listOf(row(0)) + messages.value; done(false) })
        compose.setContent {
            val state = MessengerState(userId = "@me:test.invalid", connection = MessengerConnection.Synced,
                recovery = MessengerRecovery.Ready, rooms = listOf(room), selectedRoomId = room.id, messages = messages.value)
            MaterialTheme { Chat(state, {}, { _, _ -> }, {}, {}, {}, actions = actions) }
        }
        fun expect(position: String, label: String) {
            compose.waitUntil(5_000) { compose.onAllNodesWithText(position).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("focused_search_result").assertIsDisplayed()
            compose.onNodeWithText(label).assertIsDisplayed()
        }
        compose.onNodeWithContentDescription("Conversation options").performClick()
        compose.onNodeWithText("Search conversation").performClick()
        compose.onNodeWithText("Text, sender or filename").performTextInput("match")
        expect("1 of 2", "Match 60")
        compose.onNodeWithContentDescription("Older match").performClick()
        expect("2 of 2", "Match 30")
        compose.onNodeWithContentDescription("Search earlier messages").performClick()
        expect("2 of 3", "Match 30")
        compose.onNodeWithContentDescription("Older match").performClick()
        expect("3 of 3", "Match 0")
        compose.onNodeWithContentDescription("Newer match").performClick()
        expect("2 of 3", "Match 30")
        compose.onNodeWithContentDescription("Close conversation search").performClick()
        compose.onNodeWithText("Match 30").assertIsDisplayed()
        compose.onNodeWithText("Write a message").assertIsDisplayed()
    }

    @Test fun restoredOnlySearchStaysLocalAndDoesNotFallBackAfterRelock() {
        val owner = "@me:test.invalid"
        val peer = "@friend:test.invalid"
        val room = MessengerRoom("!search:test.invalid", "Contact", peer, MessengerMembership.Joined, true, true)
        val live = MessengerMessage("\$live", peer, "Example live", 20, false, MessengerDelivery.Received)
        val archived = HistoryLine(room.id, "Contact", "\$copy", peer, 10, "Example backup")
        val state = MessengerState(owner, rooms = listOf(room), selectedRoomId = room.id,
            messages = listOf(live), connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready)
        val rows = mutableStateOf(chatTimeline(state.messages, listOf(archived)))
        val actions = MessengerChatActions(reply = { _, _, _ -> }, react = { _, _, _ -> },
            earlier = { error("The backup filter may not request live pages") })
        compose.setContent {
            VxTheme {
                Column {
                    ChatSearchBar(state, actions, androidx.compose.foundation.lazy.rememberLazyListState(),
                        androidx.compose.ui.unit.IntSize.Zero, rows.value) {}
                }
            }
        }
        fun waitFor(label: String) = compose.waitUntil(5_000L) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Text, sender or filename").performTextInput("example")
        waitFor("1 of 2")
        compose.onNodeWithContentDescription("Filter conversation search").performClick()
        compose.onNodeWithText("Restored messages only").performClick()
        waitFor("1 of 1")
        compose.onNodeWithContentDescription("Search earlier messages").assertDoesNotExist()
        compose.runOnIdle { rows.value = chatTimeline(state.messages, emptyList()) }
        waitFor("No matches")
        compose.onNodeWithContentDescription("Filter conversation search").performClick()
        compose.onNodeWithText("Include live messages").performClick()
        waitFor("1 of 1")
    }

    @Test fun restoredInboxResultIsLabelledAndCannotOpenAfterHistoryLocks() {
        val owner = "@me:test.invalid"
        val peer = "@other:test.invalid"
        val room = MessengerRoom("!chat:test.invalid", "Weekend plans", peer, MessengerMembership.Joined,
            true, true, contactKeyRevision = ContactKeyRevision("key"))
        val policy = MessengerSafetyPolicy()
        val state = MessengerState(userId = owner, rooms = listOf(room), connection = MessengerConnection.Synced,
            recovery = MessengerRecovery.Ready)
        val row = HistoryLine(room.id, "Old", "\$backup", peer, 1_620_000_000_000L, "London station")
        val grant = requireNotNull(RestoredChatScope.verifiedChats(state, "store", policy, true))
        val index = HistoryIndex(listOf(row), HistoryCount(1, 0, 0), owner, "store")
        val copies = mutableStateOf<RestoredChatCopies?>(RestoredChatCopies(index, grant))
        var results = InboxMessagePage()
        runBlocking {
            searchInboxPage(owner, state.rooms, policy, null, "station", ChatSearchFilter.All,
                InboxSearchDepth.Recent, null, copies.value, read = { _, _ ->
                    LocalInboxSnapshot(emptyList(), RestoredCopyGuard(owner, "store", room.id, true).snapshot())
                }, progress = { results = it })
        }
        var selected: HistoryLine? = null
        compose.setContent {
            VxTheme {
                InboxMessageResults(state, state.rooms, emptyMap(), policy, "station", ChatSearchFilter.All,
                    {}, false, {}, results, copies = copies.value, openCopy = {
                        selected = it.resolve(copies.value, owner, room, policy, null)
                    }, retry = {}, open = { error("A backup cannot open as a live message") })
            }
        }
        compose.onNodeWithText("Local backup · Recorded sender · $peer").assertIsDisplayed()
        compose.onNodeWithText(row.body).performClick()
        compose.runOnIdle {
            assertEquals(row, selected)
            copies.value = null
        }
        compose.onNodeWithText(row.body).assertDoesNotExist()
        compose.onNodeWithText("1 matching message").assertDoesNotExist()
    }

    @Test fun olderSearchIsOptInAndPreviousPageContainsTheOriginalLiveResult() {
        val owner = "@me:test.invalid"
        val peer = "@other:test.invalid"
        val room = MessengerRoom("!chat:test.invalid", "Travel", peer, MessengerMembership.Joined,
            true, true, contactKeyRevision = ContactKeyRevision("test"))
        val state = MessengerState(userId = owner, rooms = listOf(room),
            connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready)
        val policy = MessengerSafetyPolicy()
        val rows = (1..301).map { number ->
            MessengerMessage("\$event$number", peer, if (number <= 101) "Station $number" else "Other",
                1_620_000_000_000L + number, false, MessengerDelivery.Received)
        }
        fun page(depth: InboxSearchDepth, after: InboxPageCursor? = null) = runBlocking {
            var result = InboxMessagePage()
            searchInboxMessages(owner, state.rooms, policy, null, "station", ChatSearchFilter.All,
                read = { rows }, depth = depth, after = after, progress = { result = it })
            result
        }
        val first = page(InboxSearchDepth.Extended)
        val last = page(InboxSearchDepth.Extended, requireNotNull(first.next))
        val recent = page(InboxSearchDepth.Recent)
        val depth = mutableStateOf(InboxSearchDepth.Recent)
        val number = mutableStateOf(1)
        var selected: InboxJump? = null
        compose.setContent {
            VxTheme {
                val results = if (depth.value == InboxSearchDepth.Recent) recent else if (number.value == 1) first else last
                InboxMessageResults(state, state.rooms, emptyMap(), policy, "station", ChatSearchFilter.All,
                    {}, false, {}, results, depth = depth.value, changeDepth = { depth.value = it; number.value = 1 },
                    pageNumber = number.value, newer = { number.value-- }, older = { number.value++ },
                    retry = {}, open = { selected = it.target })
            }
        }
        compose.onNodeWithText("No matching messages").assertIsDisplayed()
        compose.onNodeWithText("Search older messages").performClick()
        compose.onNodeWithText("Station 101").assertIsDisplayed()
        compose.onNodeWithText("Older results").performClick()
        compose.onNodeWithText("Station 1").performClick()
        compose.runOnIdle {
            assertEquals(rows.first().id, selected?.event)
            assertEquals(InboxSearchDepth.Extended, selected?.depth)
        }
        compose.onNodeWithText("Newer results").performClick()
        compose.onNodeWithText("Station 101").assertIsDisplayed()
        compose.onNodeWithText("Recent only").performClick()
        compose.onNodeWithText("No matching messages").assertIsDisplayed()
    }

    @Test fun extendedInChatLoadNeedsATapAndKeepsTheSelectedEventAcrossPartialPages() {
        val owner = "@me:test.invalid"
        val peer = "@other:test.invalid"
        val room = MessengerRoom("!earlier:test.invalid", "Travel", peer, MessengerMembership.Joined,
            true, true, contactKeyRevision = ContactKeyRevision("test"))
        fun row(n: Int) = MessengerMessage("\$event$n", peer, "Station $n", 1_620_000_000_000L + n,
            false, MessengerDelivery.Received)
        val rows = mutableStateOf(listOf(row(3)))
        val requests = mutableListOf<Boolean>()
        val actions = MessengerChatActions(reply = { _, _, _ -> }, react = { _, _, _ -> },
            earlierSearch = { extended, done ->
                requests += extended
                if (requests.size == 1) {
                    rows.value = listOf(row(2), row(3))
                    done(EarlierSearchResult.More)
                } else {
                    rows.value = listOf(row(1), row(2), row(3))
                    done(EarlierSearchResult.Start)
                }
            })
        compose.setContent {
            val state = MessengerState(userId = owner, rooms = listOf(room), selectedRoomId = room.id,
                messages = rows.value, recovery = MessengerRecovery.Ready, connection = MessengerConnection.Synced)
            VxTheme { Chat(state, {}, { _, _ -> }, {}, {}, {}, actions = actions) }
        }
        compose.onNodeWithContentDescription("Conversation options").performClick()
        compose.onNodeWithText("Search conversation").performClick()
        compose.onNodeWithText("Text, sender or filename").performTextInput("station")
        fun expect(label: String) {
            compose.waitUntil(5_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("focused_search_result").assertIsDisplayed()
        }
        expect("1 of 1")
        compose.runOnIdle { assertEquals(0, requests.size) }
        compose.onNodeWithText("Load up to 500 earlier messages").performClick()
        expect("1 of 2")
        compose.onNodeWithContentDescription("Older match").performClick()
        expect("2 of 2")
        compose.onNodeWithContentDescription("Search earlier messages").performClick()
        expect("2 of 3")
        compose.runOnIdle { assertEquals(listOf(true, false), requests) }
        compose.onNodeWithText("Start of conversation reached").assertIsDisplayed()
        compose.onNodeWithText("Load up to 500 earlier messages").assertDoesNotExist()
    }
}
