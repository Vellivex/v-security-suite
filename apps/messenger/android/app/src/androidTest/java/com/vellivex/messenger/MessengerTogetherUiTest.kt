package com.vellivex.messenger

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
        choose("Start round")
        repeat(5) {
            ui.onNodeWithTag("vx_pitch").performTouchInput { click(center) }
            ui.mainClock.advanceTimeBy(720)
            ui.waitForIdle()
        }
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
}
