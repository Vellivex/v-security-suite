package com.vellivex.messenger

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.awaitCancellation
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import java.util.UUID

import kotlinx.coroutines.runBlocking

import androidx.compose.ui.test.assertIsNotEnabled

import androidx.test.platform.app.InstrumentationRegistry

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Layout regressions use the real chat UI and fictional data, without server or key access. */
@RunWith(AndroidJUnit4::class)
class MessengerChatLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun privateKeyboardRequestPreservesMessageCompositionAndPinOptions() {
        val active = AtomicReference<Pair<EditorInfo, InputConnection>?>()
        // Act as the keyboard so this works regardless of the emulator's installed IME.
        val keyboard = PlatformTextInputInterceptor { request, _ ->
            val info = EditorInfo()
            val connection = request.createInputConnection(info)
            active.set(info to connection)
            try { awaitCancellation() } finally { connection.closeConnection() }
        }
        var showPin by mutableStateOf(false)
        val fixture = conversation(emptyList())
        compose.setContent {
            InterceptPlatformTextInput(keyboard) {
                VxTheme {
                    if (showPin) PinField("PIN", "", {}, true, onDone = {})
                    else Chat(state = fixture, back = {}, send = { _, _ -> }, retry = {}, verify = {}, join = {})
                }
            }
        }
        compose.onNode(hasSetTextAction()).performClick()
        compose.waitUntil(5_000) { active.get() != null }
        val (chat, connection) = checkNotNull(active.get())
        assertTrue(chat.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        assertEquals(InputType.TYPE_CLASS_TEXT, chat.inputType and InputType.TYPE_MASK_CLASS)
        compose.runOnIdle { connection.setComposingText("あ", 1) }
        compose.runOnIdle { connection.commitText("ありがとう", 1) }
        compose.onNodeWithText("ありがとう").assertIsDisplayed()

        compose.runOnIdle { showPin = true }
        compose.onNode(hasSetTextAction()).performClick()
        compose.waitUntil(5_000) { active.get()?.first?.let { it !== chat } == true }
        val pin = checkNotNull(active.get()).first
        assertTrue(pin.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        assertEquals(InputType.TYPE_CLASS_NUMBER, pin.inputType and InputType.TYPE_MASK_CLASS)
        assertEquals(InputType.TYPE_NUMBER_VARIATION_PASSWORD, pin.inputType and InputType.TYPE_MASK_VARIATION)
        assertEquals(EditorInfo.IME_ACTION_DONE, pin.imeOptions and EditorInfo.IME_MASK_ACTION)
    }

    @Test fun messageTextSizesKeepPlainAndFormattedBodiesWrapping() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = MatrixRepository(context, "appearance-" + UUID.randomUUID())
        var inbox by mutableStateOf<InboxController?>(null)
        var formatted by mutableStateOf(true)
        var picker by mutableStateOf(false)
        val body = "Words wrap across several lines."
        fun layout(): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            val visible = if (formatted) body else "**$body**"
            compose.onNodeWithText(visible).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.single()
        }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalInbox provides inbox) {
                    Box(Modifier.width(140.dp).verticalScroll(rememberScrollState())) {
                        StyledChatText("**$body**", formatted)
                    }
                    if (picker) ChatColours(checkNotNull(inbox), "!room:example.test") { picker = false }
                }
            }
            val baseline = layout().layoutInput.style
            assertEquals(16.sp, baseline.fontSize)
            assertEquals(23.sp, baseline.lineHeight)
            for (size in MessageTextSize.entries) {
                compose.runOnIdle {
                    inbox = InboxController("@local:example.test", repository, PersonalInbox(messageTextSize = size)) {
                        error("Rendering should never write settings")
                    }
                }
                for (markup in listOf(true, false)) {
                    compose.runOnIdle { formatted = markup }
                    val result = layout()
                    assertEquals(size.fontSp.sp, result.layoutInput.style.fontSize)
                    assertEquals(size.lineSp.sp, result.layoutInput.style.lineHeight)
                    assertEquals(baseline.color, result.layoutInput.style.color)
                    assertTrue(result.lineCount > 1 && !result.hasVisualOverflow)
                }
                compose.runOnIdle { picker = true }
                compose.onNodeWithText(size.label).performScrollTo().assertIsSelected().performClick()
                compose.onNodeWithText("Chat appearance").assertDoesNotExist()
            }
        } finally { runBlocking { repository.close() } }
    }

    @Test fun narrowChatShowsTheFullEncryptionStatusWithoutClipping() {
        val fixture = conversation(emptyList())
        val ready = fixture.rooms.single().copy(firstContact = false, automaticReady = true)
        compose.setContent {
            Box(Modifier.width(320.dp)) {
                Chat(state = fixture.copy(rooms = listOf(ready)), back = {}, send = { _, _ -> },
                    retry = {}, verify = {}, join = {})
            }
        }
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Post-quantum encryption", useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        assertTrue("Encryption status clipped", !results.single().hasVisualOverflow)
        compose.onNodeWithContentDescription("Conversation options").assertIsDisplayed()
        compose.onNodeWithText("Write a message").assertIsDisplayed()
    }

    @Test fun automaticProtectionDistinguishesSetupReadinessAndEarlierMessages() {
        val earlier = message(1)
        val protected = message(2).copy(automaticProtected = true)
        val initial = conversation(listOf(earlier, protected))
        var room by mutableStateOf(initial.rooms.single().copy(firstContact = true))
        compose.setContent {
            Chat(state = initial.copy(rooms = listOf(room), recoveredWithKey = false), back = {},
                send = { _, _ -> }, retry = {}, verify = {}, join = {})
        }
        compose.onNodeWithText("Setting up encryption…", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Write a message").assertIsDisplayed()
        compose.onNodeWithContentDescription("Contact verified").assertDoesNotExist()
        compose.onNodeWithContentDescription("Automatically encrypted").assertIsDisplayed()
        compose.runOnIdle { room = room.copy(automaticReady = true) }
        val reminder = "This phone remembered the first keys"
        compose.onNodeWithText("Compare security codes to confirm this contact’s identity.").assertIsDisplayed()
        compose.onNodeWithText(reminder, substring = true).assertDoesNotExist()
        compose.onNodeWithText("Post-quantum encryption", substring = true).assertIsDisplayed().performClick()
        compose.onNodeWithText("Encryption details").assertIsDisplayed()
        compose.onNodeWithText(reminder, substring = true).assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText(reminder, substring = true).assertDoesNotExist()
        compose.runOnIdle { room = room.copy(contactComparison = ContactComparison.Changed) }
        compose.onNodeWithText("Contact code changed").assertIsDisplayed()
        compose.onNodeWithText("Post-quantum encryption", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Write a message").assertDoesNotExist()
    }

    @Test fun composerRestoresMyTimerAfterTheExplicitUntimedTextAndProtectsOfflineSend() {
        val fixture = conversation(emptyList())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "timer-${UUID.randomUUID()}"
        val prefs = MessengerAlertPreferences(context, namespace)
        val repository = MatrixRepository(context, namespace)
        val account = requireNotNull(fixture.userId)
        val room = requireNotNull(fixture.selectedRoomId)
        val connection = mutableStateOf(MessengerConnection.Synced)
        val delivered = mutableListOf<ChatExpiry?>()
        try {
            assertTrue(prefs.setDefaultTextTimer(account, ChatTimerChoice(ChatExpiry.Day)))
            assertEquals(ChatTimerChoice(ChatExpiry.Day), prefs.textTimer(account, room))
            val actions = MessengerChatActions(reply = { _, _, _ -> }, react = { _, _, _ -> },
                timed = { _, duration, _, done -> delivered += duration; done() })
            compose.setContent {
                Chat(state = fixture.copy(connection = connection.value), back = {}, send = { _, done -> delivered.add(null); done() },
                    retry = {}, verify = {}, join = {}, activityRepository = repository, actions = actions)
            }
            val timedLabel = "Next text disappears after 24 hours"
            compose.waitUntil(10_000) { compose.onAllNodesWithText(timedLabel).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasSetTextAction()).performTextReplacement("First message")
            compose.onNodeWithContentDescription("Send message").performClick()
            compose.onNodeWithText(timedLabel).performClick()
            compose.onNodeWithText("Off").performClick()
            compose.onNode(hasSetTextAction()).performTextReplacement("One untimed text")
            compose.onNodeWithContentDescription("Send message").performClick()
            compose.onNodeWithText(timedLabel).assertIsDisplayed()
            compose.onNode(hasSetTextAction()).performTextReplacement("Wait for connection")
            compose.runOnIdle { connection.value = MessengerConnection.Offline }
            compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
            compose.runOnIdle { connection.value = MessengerConnection.Synced }
            compose.onNodeWithContentDescription("Send message").performClick()
            compose.runOnIdle { assertEquals(listOf(ChatExpiry.Day, null, ChatExpiry.Day), delivered) }
        } finally {
            runBlocking { repository.close() }
            prefs.clearForEmergency()
        }
    }

    @Test fun explicitChatOptOutIsVisibleAndAnUnavailableSharedTimerStillBlocksSending() {
        val fixture = conversation(emptyList())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "timer-${UUID.randomUUID()}"
        val prefs = MessengerAlertPreferences(context, namespace)
        val repository = MatrixRepository(context, namespace)
        val account = requireNotNull(fixture.userId)
        val room = requireNotNull(fixture.selectedRoom)
        val current = mutableStateOf(room)
        val sent = mutableListOf<TextTimerReview>()
        val off = ChatTimerChoice(null)
        try {
            assertTrue(prefs.setDefaultTextTimer(account, ChatTimerChoice(ChatExpiry.Hour)))
            assertTrue(prefs.setTextTimer(account, room.id, off))
            val actions = MessengerChatActions(reply = { _, _, _ -> }, react = { _, _, _ -> },
                reviewed = { _, _, _, review, done -> sent += review; done() })
            compose.setContent {
                Chat(state = fixture.copy(rooms = listOf(current.value)), back = {}, send = { _, _ -> error("Missing review") },
                    retry = {}, verify = {}, join = {}, activityRepository = repository, actions = actions)
            }
            compose.onNodeWithContentDescription("Conversation options").performClick()
            compose.onNodeWithText("Default timer for my texts").performScrollTo().performClick()
            val status = "This chat · Off\nAccount default · 1 hour"
            compose.waitUntil(10_000) { compose.onAllNodesWithText(status).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Use account default").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Close").performClick()
            compose.onNode(hasSetTextAction()).performTextReplacement("Explicit opt out")
            compose.onNodeWithContentDescription("Send message").performClick()
            compose.runOnIdle {
                assertEquals(listOf(TextTimerReview(off, off)), sent)
                current.value = room.copy(sharedTimerUnavailable = true)
            }
            compose.onNode(hasSetTextAction()).performTextReplacement("Waiting")
            compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
        } finally {
            runBlocking { repository.close() }
            prefs.clearForEmergency()
        }
    }

    @Test
    fun inboxSearchFindsGroupNamesAndDirectIdsAndOpensAMatch() {
        val fixture = conversation(emptyList())
        val direct = fixture.rooms.single().copy(title = "Casey")
        val group = direct.copy(id = "!group:example.test", title = "Weekend plans", isGroup = true, peerId = null)
        var opened: String? = null
        compose.setContent {
            Inbox(fixture.copy(rooms = listOf(direct, group)), profile = {}, newChat = {}, nearby = {},
                open = { opened = it }, refresh = {})
        }
        compose.onNodeWithContentDescription("Search chats").performClick()
        val input = compose.onNode(hasSetTextAction())
        input.performTextReplacement(" WEEKEND ")
        compose.onNodeWithText(group.title).assertIsDisplayed()
        compose.onNodeWithText(direct.title).assertDoesNotExist()
        input.performTextReplacement("@LAYOUT-PEER")
        compose.onNodeWithText(group.title).assertDoesNotExist()
        compose.onNodeWithText(direct.title).performClick()
        compose.runOnIdle { assertEquals(direct.id, opened) }
        input.performTextReplacement("missing")
        compose.onNodeWithText("No matching conversations").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close conversation search").performClick()
        compose.onNodeWithText(direct.title).assertIsDisplayed()
        compose.onNodeWithText(group.title).assertIsDisplayed()
    }

    @Test
    fun requestReviewDoesNotOpenOrAcceptAndResetsWhenTheInviterChanges() {
        val seed = conversation(emptyList())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = MatrixRepository(context, "review-" + UUID.randomUUID())
        val owner = requireNotNull(seed.userId)
        var started = 0
        var opened: String? = null
        val inbox = InboxController(owner, repository) { started++ }
        var pending by mutableStateOf(seed.rooms.single().copy(membership = MessengerMembership.Invited, peerVerified = false))
        try {
            compose.setContent {
                CompositionLocalProvider(LocalInbox provides inbox) {
                    Inbox(seed.copy(rooms = listOf(pending), selectedRoomId = null), profile = {}, newChat = {},
                        nearby = {}, open = { opened = it }, refresh = {})
                }
            }
            // The inbox has no loaded preferences yet. Only Requests may show invitations.
            compose.onNodeWithText("Review request").assertDoesNotExist()
            compose.onNodeWithText("Requests · 1").performClick()
            compose.onNodeWithText("Keep requests separate").assertIsDisplayed()
            compose.onNodeWithText("Review request").performClick()
            compose.onNodeWithText(requireNotNull(pending.peerId)).assertIsDisplayed()
            compose.onNodeWithText("Block inviter").performScrollTo().performClick()
            compose.onNodeWithText("Block on this phone").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Decline request").performScrollTo().performClick()
            compose.onNodeWithText("Decline this request?").assertIsDisplayed()
            compose.runOnIdle { pending = pending.copy(peerId = "@replacement:example.test") }
            compose.onNodeWithText("Decline this request?").assertDoesNotExist()
            compose.onNodeWithText("Review request").performClick()
            compose.onNodeWithText("@replacement:example.test").assertIsDisplayed()
            compose.onNodeWithText("Done").performClick()
            compose.runOnIdle {
                assertEquals(0, started)
                assertEquals(null, opened)
            }
            compose.onNodeWithText("Message request").assertDoesNotExist()
            compose.onNodeWithText("Conversation invitation").assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(pending.id, opened)
                assertEquals(0, started)
            }
            compose.onNodeWithText("Message request").assertDoesNotExist()
        } finally {
            runBlocking { repository.close() }
        }
    }

    @Test
    fun decliningADirectInvitationRequiresConfirmationAndNeverAcceptsIt() {
        val seed = conversation(emptyList())
        val pending = seed.rooms.single().copy(membership = MessengerMembership.Invited, peerVerified = false)
        var declined: String? = null
        var accepted = false
        compose.setContent {
            Chat(seed.copy(rooms = listOf(pending)), {}, { _, _ -> }, {}, {}, { accepted = true },
                declineInvitation = { declined = it })
        }
        compose.onNodeWithText("Decline invitation").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(null, declined) }
        compose.onNodeWithText("Decline invitation").performClick()
        compose.onNodeWithText("Decline", substring = false).performClick()
        compose.runOnIdle {
            assertEquals(pending.id, declined)
            assertEquals(false, accepted)
        }
    }

    @Test
    fun latestReplyRemainsVisibleWhenTheViewportShrinks() {
        var heightFraction by mutableFloatStateOf(1f)
        val state = conversation((0 until 8).map(::message))
        val latest = state.messages.last().text
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().fillMaxHeight(heightFraction)) {
                        Chat(state, {}, { _, _ -> }, {}, {}, {})
                    }
                }
            }
        }
        requireDisplayed(latest)
        val before = compose.onNodeWithTag("conversation_messages").fetchSemanticsNode().boundsInRoot
        val replyHeight = compose.onNodeWithText(latest).fetchSemanticsNode().boundsInRoot.height
        compose.runOnIdle { heightFraction = 0.65f }
        compose.waitForIdle()
        val after = compose.onNodeWithTag("conversation_messages").fetchSemanticsNode().boundsInRoot
        assertTrue("The test must leave a usable message viewport", after.height > 0)
        assertTrue("The latest reply must still fit in the smaller viewport", after.height >= replyHeight)
        assertTrue("The test must materially shrink the real message viewport", after.height < before.height * 0.7f)
        requireDisplayed(latest)
    }

    @Test
    fun newReplyBecomesVisibleAtTheVisibleMessageLimit() {
        var state by mutableStateOf(conversation((0 until 200).map(::message)))
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Chat(state, {}, { _, _ -> }, {}, {}, {})
            }
        }
        requireDisplayed(state.messages.last().text)
        val reply = message(200)
        compose.runOnIdle { state = state.copy(messages = state.messages.drop(1) + reply) }
        assertEquals("Exercise replacement at the repository's 200-message limit", 200, state.messages.size)
        requireDisplayed(reply.text)
    }

    @Test
    fun recoveredChatKeepsRepliesVisibleInTheSpaceAboveTheKeyboard() {
        var state by mutableStateOf(conversation(emptyList()))
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                // Match a compact phone's available chat space while the software keyboard is open.
                Box(Modifier.fillMaxWidth().height(260.dp)) {
                    Chat(state, {}, { _, _ -> }, {}, {}, {})
                }
            }
        }
        compose.onNodeWithText("Your recovery key restores your account’s encryption keys. In this alpha, it may not restore any earlier messages.")
            .assertIsDisplayed()
        val reply = message(1).copy(text = "Fictional encrypted reply to the recovered device.")
        compose.runOnIdle {
            state = state.copy(messages = listOf(
                message(0).copy(text = "Fictional encrypted message from the recovered device.", own = true),
                reply,
            ))
        }
        requireDisplayed(reply.text)
        compose.onNodeWithText("Write a message").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send message").assertIsDisplayed()
    }

    private fun requireDisplayed(text: String) {
        try {
            compose.waitUntil(5_000) {
                try {
                    compose.onNodeWithText(text).assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }
        } catch (error: ComposeTimeoutException) {
            val viewport = compose.onNodeWithTag("conversation_messages").fetchSemanticsNode().boundsInRoot
            throw AssertionError("The latest fixture reply was not displayed; viewport=$viewport", error)
        }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    private fun message(number: Int) = MessengerMessage(
        id = "fixture-message-$number",
        sender = "@layout-peer:example.test",
        text = "Fictional received reply $number.",
        timestampMillis = 1_700_000_000_000L + number,
        own = false,
        delivery = MessengerDelivery.Received,
    )

    private fun conversation(messages: List<MessengerMessage>): MessengerState {
        val room = MessengerRoom(
            id = "!layout-room:example.test",
            title = "Fictional layout conversation",
            peerId = "@layout-peer:example.test",
            membership = MessengerMembership.Joined,
            encrypted = true,
            peerVerified = true,
        )
        return MessengerState(
            userId = "@layout-user:example.test",
            connection = MessengerConnection.Synced,
            recovery = MessengerRecovery.Ready,
            recoveredWithKey = true,
            rooms = listOf(room),
            selectedRoomId = room.id,
            messages = messages,
        )
    }
}
