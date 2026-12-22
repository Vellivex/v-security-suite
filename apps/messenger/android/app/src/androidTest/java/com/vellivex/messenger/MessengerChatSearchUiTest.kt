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
}
