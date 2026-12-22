package com.vellivex.messenger

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerTextDraftUiTest {
    @get:Rule val compose = createComposeRule()
    private val owner = "@me:example.test"
    private val room = MessengerRoom("!room:example.test", "Contact", "@contact:example.test",
        MessengerMembership.Joined, true, true, contactKeyRevision = ContactKeyRevision("one"))
    private val notes = room.copy(id = "!notes:example.test", peerId = null, selfNotes = true, contactKeyRevision = null)
    private val state = mutableStateOf(MessengerState(userId = owner, recovery = MessengerRecovery.Ready,
        connection = MessengerConnection.Synced, rooms = listOf(room, notes), selectedRoomId = room.id))
    private val shares = MessengerShares()
    private val sends = mutableListOf<() -> Unit>()
    private var drafts: MessengerTextDrafts? = null

    private fun render() {
        compose.setContent {
            val current = state.value
            val session = rememberMessengerTextDrafts(current) { drafts = it }
            CompositionLocalProvider(LocalTextDrafts provides session) {
                MaterialTheme {
                    if (current.selectedRoomId != null) {
                        Chat(current, {}, { _, done -> sends.add(done) }, {}, {}, {},
                            media = ChatMediaActions({}, {}, {}, shares = shares))
                    }
                }
            }
        }
    }

    private fun choose(id: String?) = compose.runOnIdle { state.value = state.value.copy(selectedRoomId = id) }
    private fun type(body: String) = compose.onNode(hasSetTextAction()).performTextReplacement(body)

    @Test fun navigationRestoresWithoutSendingAndDelayedSuccessClearsOnlyTheSentEdit() {
        render()
        type("first")
        choose(null)
        compose.runOnIdle { assertTrue(requireNotNull(drafts).has(room)) }
        choose(notes.id)
        compose.onNodeWithText("first").assertDoesNotExist()
        type("mine")
        choose(room.id)
        compose.onNodeWithText("first").assertIsDisplayed()
        compose.runOnIdle { assertTrue(sends.isEmpty()) }
        compose.onNodeWithContentDescription("Send message").performClick()
        choose(notes.id)
        compose.onNodeWithText("mine").assertIsDisplayed()
        choose(room.id)
        compose.runOnIdle { sends.single().invoke() }
        compose.onNodeWithText("first").assertDoesNotExist()
        type("same")
        compose.onNodeWithContentDescription("Send message").performClick()
        choose(notes.id)
        choose(room.id)
        type("edited")
        type("same")
        compose.runOnIdle { sends.last().invoke() }
        compose.onNodeWithText("same").assertIsDisplayed()
    }

    @Test fun sharedTextOnlyEntersTheComposerOnReviewAndDoesNotReturnOnReopen() {
        render()
        type("my own draft")
        compose.runOnIdle {
            shares.routed = RoutedShare(owner, room.id, SharedContent("incoming", emptyList()))
        }
        compose.onNodeWithText("Review shared text").assertIsDisplayed()
        compose.onNodeWithText("my own draft").assertExists()
        compose.onNodeWithText("Use as draft").performClick()
        compose.onNodeWithText("incoming").assertIsDisplayed()
        type("incoming with edits")
        choose(null)
        compose.runOnIdle { assertFalse(requireNotNull(drafts).has(room)) }
        choose(room.id)
        compose.onNodeWithText("incoming with edits").assertDoesNotExist()
        compose.onNodeWithText("my own draft").assertDoesNotExist()
        compose.runOnIdle { assertTrue(sends.isEmpty()) }
    }

    @Test fun packageKeyRevisionAndLockClearTheRightComposer() {
        render()
        fun encoded(size: Int) = android.util.Base64.encodeToString(ByteArray(size), android.util.Base64.NO_WRAP)
        val packet = JSONObject().put("type", "VCMESSAGE2").put("id", "0".repeat(32))
            .put("from", encoded(32)).put("to", encoded(32)).put("iv", encoded(12)).put("wrapped", encoded(384))
            .put("cipher", encoded(40)).put("signature", encoded(64)).toString()
        type(packet)
        compose.onNodeWithText("Remove package").assertIsDisplayed()
        choose(null)
        compose.runOnIdle { assertFalse(requireNotNull(drafts).has(room)) }
        choose(room.id)
        type("first key")
        compose.runOnIdle {
            state.value = state.value.copy(rooms = listOf(room.copy(contactKeyRevision = ContactKeyRevision("two")), notes))
        }
        compose.onNodeWithText("first key").assertDoesNotExist()
        type("before lock")
        compose.runOnIdle { requireNotNull(drafts).clear() }
        compose.onNodeWithText("before lock").assertDoesNotExist()
        compose.runOnIdle { assertTrue(sends.isEmpty()) }
    }
}
