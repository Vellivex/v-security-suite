package com.vellivex.messenger

import android.graphics.Bitmap
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import android.graphics.BitmapFactory
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerTogetherUiTest {
    @get:Rule val ui = createComposeRule()
    private val owner = "@me:test.invalid"
    private val peer = "@friend:test.invalid"
    private val room = MessengerRoom("!chat:test.invalid", "Weekend", peer, MessengerMembership.Joined,
        true, true, contactKeyRevision = ContactKeyRevision("original"))
    private val chat = mutableStateOf(MessengerState(userId = owner, rooms = listOf(room), selectedRoomId = room.id,
        connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready))
    private val sent = mutableListOf<String>()

    private fun start() {
        ui.setContent { VxTheme {
            Chat(chat.value, {}, { text, done -> sent.add(text); done() }, {}, {}, {})
        } }
    }
    private fun open() {
        ui.onNodeWithContentDescription("Conversation options").performClick()
        ui.onNodeWithText("Together · play & plan").performClick()
    }
    private fun choose(name: String) = ui.onNodeWithText(name).performScrollTo().performClick()
    private fun received(text: String) = MessengerMessage("event", peer, text, 1_720_000_000_000L, false, MessengerDelivery.Received)

    @Test fun inviteRequiresAnExplicitSendAndNoNetworkService() {
        start()
        open()
        choose("Catch up")
        choose("Free for a call?")
        choose("Review invitation")
        choose("Use in chat")
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
        ui.onNodeWithContentDescription("Send message").performClick()
        ui.runOnIdle { assertEquals(TogetherKind.Call, togetherCard(sent.single())?.kind) }
    }

    @Test fun changedRecipientEndsTheSession() {
        start()
        open()
        choose("Meet up")
        ui.onNodeWithTag("What and where").performTextInput("Lunch")
        ui.runOnIdle { chat.value = chat.value.copy(rooms = listOf(room.copy(contactKeyRevision = ContactKeyRevision("changed")))) }
        ui.onNodeWithText("Lunch").assertDoesNotExist()
        ui.onNodeWithText("Review invitation").assertDoesNotExist()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun reviewPreservesExistingDraft() {
        start()
        ui.onNode(hasSetTextAction()).performTextInput("Existing draft")
        open()
        choose("Team task")
        ui.onNodeWithTag("What needs doing").performTextInput("Bring plates")
        choose("Review invitation")
        ui.onNodeWithText("Use in chat").assertIsNotEnabled()
        ui.onNodeWithText("Close").performClick()
        ui.onNodeWithText("Existing draft").assertExists()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun challengeReturnsResponseAndClosesOnRemoval() {
        val card = TogetherCard(TogetherKind.Arm, "aa00112233445566", value = "150")
        chat.value = chat.value.copy(messages = listOf(received(card.body())))
        start()
        ui.onNodeWithText("Play challenge").performClick()
        choose("Take my turn")
        // Render the destination before taking over frame advancement. Starting
        // the clock manually while navigation is pending would freeze the old page.
        ui.waitForIdle()
        ui.onNodeWithText("Start round").performScrollTo().assertIsDisplayed()
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithText("Start round").performClick()
            ui.mainClock.advanceTimeBy(128)
            ui.waitForIdle()
            repeat(5) {
                ui.onNodeWithTag("vx_pitch").performTouchInput { click(center) }
                ui.mainClock.advanceTimeBy(96)
                ui.waitForIdle()
                ui.mainClock.advanceTimeBy(816)
                ui.waitForIdle()
            }
        } finally { ui.mainClock.autoAdvance = true }
        choose("Review score")
        ui.onNodeWithText("Use in chat").assertIsEnabled()
        ui.runOnIdle { chat.value = chat.value.copy(messages = emptyList()) }
        ui.onNodeWithText("Use in chat").assertDoesNotExist()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun smallerCopyPreservesSourceAndRespectsBounds() {
        val bitmap = Bitmap.createBitmap(2048, 1224, Bitmap.Config.ARGB_8888)
        val stream = ByteArrayOutputStream()
        bitmap.eraseColor(0xff4477bb.toInt())
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream))
        bitmap.recycle()
        val source = stream.toByteArray()
        val before = source.copyOf()
        val copy = requireNotNull(smallerChatPhoto(source))
        assertArrayEquals(before, source)
        assertTrue(copy.size in 1 until source.size)
        val thumb = BitmapFactory.decodeByteArray(copy,0,copy.size)
        assertTrue(maxOf(thumb.width,thumb.height) <= 960)
        thumb.recycle()
    }

    @Test fun shoppingListCanStartDirectlyInAGroupWithoutALocalCopy() {
        val group = room.copy(peerId = null, title = "Team", isGroup = true, members = listOf(
            MessengerGroupMember(owner, MessengerMembership.Joined, true),
            MessengerGroupMember(peer, MessengerMembership.Joined, true)))
        chat.value = chat.value.copy(rooms = listOf(group))
        start()
        open()
        ui.onNodeWithTag("new_Buy").performScrollTo().performClick()
        ui.onNodeWithTag("Title").performTextInput("Groceries")
        ui.onNodeWithTag("Add an item").performTextInput("Bread")
        choose("Add")
        choose("Review in chat")
        ui.onNodeWithText("To Team").assertExists()
        choose("Use in chat")
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
        ui.onNodeWithContentDescription("Send message").performClick()
        ui.runOnIdle {
            val shared = requireNotNull(dayPost(sent.single()))
            assertEquals(DayKind.Buy, shared.kind)
            assertEquals(listOf(DayRow("Bread")), shared.rows)
        }
    }

    @Test fun diaryAndReminderCanStartInsideADirectChat() {
        start()
        for (kind in listOf(DayKind.Diary,DayKind.Alert)) {
            open()
            ui.onNodeWithTag("new_" + kind.name).performScrollTo().performClick()
            ui.onNodeWithTag("Title").performTextInput("Visit")
            choose("Review in chat")
            ui.onNodeWithText("To Weekend").assertExists()
            choose("Use in chat")
            ui.onNodeWithContentDescription("Send message").performClick()
            ui.runOnIdle { assertEquals(kind, dayPost(sent.last())?.kind) }
        }
    }

    @Test fun groupUpdateDuringReviewBlocksAStaleTick() {
        val original = requireNotNull(DayItem(DayKind.Todo,title = "Jobs",rows = listOf(DayRow("Sweep"))).forChat("0".repeat(16)))
        val initial = received(original.text())
        chat.value = chat.value.copy(messages = listOf(initial))
        start()
        ui.onNodeWithText("Open shared list").performClick()
        ui.onNodeWithText("Sweep").performClick()
        choose("Review changes")
        ui.onNodeWithText("Use in chat").assertIsEnabled()
        ui.runOnIdle {
            val changed = original.copy(update = true,rows = listOf(DayRow("Wash")))
            chat.value = chat.value.copy(messages = listOf(initial, received(changed.text()).copy(id = "two")))
        }
        ui.onNodeWithText("Use in chat").assertIsNotEnabled()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun personalListEditorAllowsLocalSaveWithoutAChat() {
        val item = blankDay(DayKind.Todo)
        var saved: DayItem? = null
        ui.setContent { VxTheme {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {
                DayEditor(item, null) { saved = it }
            }
        } }
        ui.onNodeWithTag("Title").performTextInput("Jobs")
        ui.onNodeWithTag("Add an item").performTextInput("Clean")
        choose("Add")
        ui.onNodeWithText("Clean").performClick()
        choose("Save to My Day")
        ui.runOnIdle {
            assertEquals(listOf(DayRow("Clean", true)), saved?.rows)
            assertNull(saved?.alarm)
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun accountStorageRoundTripsAndSignOutRemovesLocalEntries() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "day_" + java.util.UUID.randomUUID().toString()
        val account = MessengerSessionStore(context, namespace)
        val fixture = account.newSession(org.matrix.rustcomponents.sdk.Session(
            accessToken = "synthetic-only", refreshToken = null, userId = owner, deviceId = "SYNTHETIC",
            homeserverUrl = "https://example.invalid", oauthData = null,
            slidingSyncVersion = org.matrix.rustcomponents.sdk.SlidingSyncVersion.NATIVE
        ))
        try {
            account.write(fixture)
            account.sdkDirectory(fixture)
            val item = DayItem(DayKind.Buy, title = "Weekend shop", rows = listOf(DayRow("Green apples", true)))
            val job = DayItem(DayKind.Alert, title = "Leave for meeting", time = 1_800_000_000_000L,
                alarm = java.util.UUID.randomUUID().toString())
            val book = DayBook(listOf(item,job))
            val options = LifeOptions(setOf(LifeModule.Games, LifeModule.Business))
            val world = WorldState(job = java.util.UUID.randomUUID().toString(), checked = 10L)
            account.saveLife(fixture.storeId, options)
            account.saveWorld(fixture.storeId, world)
            account.saveDay(fixture.storeId,book)
            val reopened = MessengerSessionStore(context,namespace)
            assertEquals(options, reopened.lifeModules(fixture.storeId))
            assertEquals(world, reopened.worldState(fixture.storeId))
            assertEquals(book,reopened.loadDay(fixture.storeId))
            assertTrue(reopened.loadDay(java.util.UUID.randomUUID().toString()).entries.isEmpty())
            val updated = book.updating(job, null)
            reopened.saveDay(fixture.storeId,updated)
            assertEquals(updated, account.loadDay(fixture.storeId))
            reopened.clear()
            assertFalse(account.exists())
            assertEquals(LifeOptions(), account.lifeModules(fixture.storeId))
            assertEquals(WorldState(), account.worldState(fixture.storeId))
            assertTrue(account.loadDay(fixture.storeId).entries.isEmpty())
        } finally {
            fixture.storeKey.fill(0)
            account.clear()
        }
    }

    @Test fun holdToReadKeepsSharedRowsOutOfChatPreviewsAndTheBoard() {
        val covered = mutableStateOf(true)
        val invite = requireNotNull(DayItem(DayKind.Chore, title = "Weekend rota",
            rows = listOf(DayRow("Water plants", assignee = "Rowan"))).forChat("abcde0123456789f"))
        chat.value = chat.value.copy(messages = listOf(received(invite.text())))
        ui.setContent { VxTheme {
            CompositionLocalProvider(LocalHoldToRead provides covered.value) {
                Chat(chat.value, {}, { text, done -> sent.add(text); done() }, {}, {}, {})
            }
        } }
        ui.onNodeWithText("Hold to read").assertExists()
        ui.onNodeWithText("Open shared list").assertDoesNotExist()
        ui.onAllNodesWithText("Weekend rota", substring = true).assertCountEquals(0)
        ui.onAllNodesWithText("Rowan", substring = true).assertCountEquals(0)
        open()
        choose("Shared here")
        ui.onNodeWithText("0 matches in loaded chat messages.", substring = true).assertExists()
        ui.onAllNodesWithText("Weekend rota", substring = true).assertCountEquals(0)
        ui.onNodeWithText("Close").performClick()
        ui.runOnIdle { covered.value = false }
        ui.onNodeWithText("Open shared list").assertExists()
        ui.onNodeWithText("Weekend rota").assertExists()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun aSharedListCanBeChangedAndSentFromInsideTheChat() {
        val post = requireNotNull(DayItem(DayKind.Buy, title = "Food", rows = listOf(
            DayRow("Apples"),DayRow("Potatoes"))).forChat("abcde0123456789f"))
        chat.value = chat.value.copy(messages = listOf(received(post.text())))
        start()
        ui.onNodeWithText("Open shared list").performClick()
        ui.onNodeWithText("Apples").performClick()
        choose("Review changes")
        choose("Use in chat")
        ui.onNodeWithContentDescription("Send message").performClick()
        ui.runOnIdle {
            val delta = requireNotNull(dayPost(sent.single()))
            assertTrue(delta.update)
            assertEquals(post.key,delta.key)
            assertEquals(listOf(DayRow("Apples",true)),delta.rows)
        }
    }

    @Test fun sharedBoardOnlyLoadsOlderListsWhenAsked() {
        var loads = 0
        val session = TogetherSession(null, "")
        val old = requireNotNull(DayItem(DayKind.Buy, title = "Road trip",
            rows = listOf(DayRow("Batteries"))).forChat("aaaa1111bbbb2222"))
        ui.setContent { VxTheme {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {
                SharedDayBoard(session, sharedDays(chat.value.messages), { extended, done ->
                    assertTrue(extended)
                    loads++
                    chat.value = chat.value.copy(messages = listOf(received(old.text())))
                    done(EarlierSearchResult.Start)
                }, false)
            }
        } }
        ui.runOnIdle { assertEquals(0,loads) }
        choose("Load up to 500 earlier messages")
        ui.onNodeWithTag("Find a list, item or date").performTextInput("Batteries")
        choose("Road trip")
        ui.runOnIdle { assertEquals(1,loads); assertEquals("event",session.dayRoot) }
    }
}
