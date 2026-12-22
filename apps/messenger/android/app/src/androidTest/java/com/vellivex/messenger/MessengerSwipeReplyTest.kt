package com.vellivex.messenger

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real conversation and synthetic events. No server, media storage or account access. */
@RunWith(AndroidJUnit4::class)
class MessengerSwipeReplyTest {
    @get:Rule val compose = createComposeRule()

    private val room = MessengerRoom("!swipe:example.test", "Fixture", "@peer:example.test",
        MessengerMembership.Joined, encrypted = true, peerVerified = true)
    private val incoming = MessengerMessage("\$incoming", requireNotNull(room.peerId), "Meet at four?", 1_750_000_000_000L,
        own = false, delivery = MessengerDelivery.Received)
    private val state = MessengerState(userId = "@owner:example.test", connection = MessengerConnection.Synced,
        recovery = MessengerRecovery.Ready, rooms = listOf(room), selectedRoomId = room.id, messages = listOf(incoming))
    private val sent = mutableListOf<Pair<String, String>>()
    private val actions = MessengerChatActions(
        reply = { id, body, accepted -> sent += id to body; accepted() },
        react = { _, _, _ -> error("A swipe cannot react") },
    )

    private fun swipeMessage(text: String, dx: Int) {
        compose.onNodeWithText(text).assertIsDisplayed().performTouchInput {
            swipe(center, center + Offset(dx.dp.toPx(), 0f), durationMillis = 180)
        }
    }

    @Test fun inwardSwipesSelectEitherSideAndLeaveTheDraftUntilExplicitSend() {
        val outgoing = incoming.copy(id = "\$outgoing", sender = requireNotNull(state.userId), text = "See you there",
            own = true, delivery = MessengerDelivery.Sent, timestampMillis = incoming.timestampMillis + 1L)
        compose.setContent {
            Chat(state.copy(messages = listOf(incoming, outgoing)), {}, { _, _ -> error("Expected reply") }, {}, {}, {},
                actions = actions)
        }
        compose.onNode(hasSetTextAction()).performTextReplacement("By the gate")
        swipeMessage(incoming.text, 88)
        compose.onNodeWithText("Reply to " + incoming.text).assertIsDisplayed()
        swipeMessage(outgoing.text, -88)
        compose.onNodeWithText("Reply to " + outgoing.text).assertIsDisplayed()
        compose.onNodeWithText("Cancel reply").performClick()
        compose.onNodeWithText("By the gate").assertIsDisplayed()
        swipeMessage(incoming.text, 88)
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.runOnIdle { assertEquals(listOf(incoming.id to "By the gate"), sent) }
    }

    @Test fun shortReversedCancelledAndOfflineDragsDoNotSelectAReply() {
        var current by mutableStateOf(state)
        compose.setContent { Chat(current, {}, { _, _ -> }, {}, {}, {}, actions = actions) }
        swipeMessage(incoming.text, 30)
        compose.onNodeWithText("Cancel reply").assertDoesNotExist()
        compose.onNodeWithText(incoming.text).performTouchInput {
            down(center)
            moveTo(center + Offset(92.dp.toPx(), 0f))
            moveTo(center + Offset(12.dp.toPx(), 0f))
            up()
        }
        compose.onNodeWithText("Cancel reply").assertDoesNotExist()
        compose.onNodeWithText(incoming.text).performTouchInput {
            down(center)
            moveTo(center + Offset(92.dp.toPx(), 0f))
            cancel()
        }
        compose.onNodeWithText("Cancel reply").assertDoesNotExist()
        compose.runOnIdle { current = current.copy(connection = MessengerConnection.Offline) }
        swipeMessage(incoming.text, 88)
        compose.onNodeWithText("Cancel reply").assertDoesNotExist()
    }

    @Test fun aVerticalSwipeStartingOnAMessageStillScrollsToEarlierHistory() {
        val history = List(24) { index ->
            incoming.copy(id = incoming.id + index, text = "Message $index", timestampMillis = incoming.timestampMillis + index)
        }
        compose.setContent { Chat(state.copy(messages = history), {}, { _, _ -> }, {}, {}, {}, actions = actions) }
        val target = compose.onNodeWithText(history[history.lastIndex - 1].text).assertIsDisplayed()
        val scroll = compose.onNodeWithTag("conversation_messages").fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
        val before = compose.runOnIdle { scroll.value() }
        target.performTouchInput { swipe(center, center + Offset(4.dp.toPx(), 88.dp.toPx()), durationMillis = 300) }
        compose.runOnIdle { assertTrue(scroll.value() < before) }
        compose.onNodeWithText("Cancel reply").assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun mirroredGestureAndAccessibleButtonKeepTimedMediaPrivate() {
        val now = System.currentTimeMillis()
        val file = MessengerAttachment(MessengerAttachmentKind.File, "agenda.txt", "text/plain", 120)
        val timed = incoming.copy(timestampMillis = now, text = "", attachment = file, expiresAt = now + 120_000L)
        val opened = mutableListOf<String>()
        val media = ChatMediaActions({}, { opened += it.id }, { error("No export of timed media") })
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Chat(state.copy(messages = listOf(timed)), {}, { _, _ -> }, {}, {}, {}, actions = actions, media = media)
            }
        }
        swipeMessage(file.name, -88)
        compose.onNodeWithText("Reply to Disappearing media").assertIsDisplayed()
        compose.onNodeWithText("Cancel reply").performClick()
        compose.onNodeWithContentDescription("Message actions").performCustomAccessibilityActionWithLabel("Reply")
        compose.onNodeWithText("Reply to Disappearing media").assertIsDisplayed()
        compose.runOnIdle { assertTrue(opened.isEmpty() && sent.isEmpty()) }
        compose.onNodeWithText("Open").performClick()
        compose.runOnIdle { assertEquals(listOf(timed.id), opened) }
    }
}
