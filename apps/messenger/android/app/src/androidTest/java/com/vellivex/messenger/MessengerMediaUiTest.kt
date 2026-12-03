package com.vellivex.messenger

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerMediaUiTest {
    @get:Rule val compose = createComposeRule()

    private val room = MessengerRoom("!media:test.invalid", "Fixture contact", "@bob:test.invalid",
        MessengerMembership.Joined, true, true)
    private val sample = MessengerMessage("\$media", "@bob:test.invalid", "A caption", 1_800_000_000_000L, false,
        MessengerDelivery.Received, MessengerAttachment(MessengerAttachmentKind.File, "notes.txt", "text/plain", 512))
    private val state = MessengerState(userId = "@alice:test.invalid", connection = MessengerConnection.Synced,
        recovery = MessengerRecovery.Ready, rooms = listOf(room), selectedRoomId = room.id, messages = listOf(sample))

    @Test fun renderingDoesNotOpenOrSaveUntilTapped() {
        val events = mutableListOf<String>()
        val media = ChatMediaActions({ events += "attach" }, { events += "open ${it.id}" }, { events += "save ${it.id}" })
        compose.setContent { MaterialTheme { Chat(state, {}, { _, _ -> }, {}, {}, {}, media = media) } }
        compose.onNodeWithText("notes.txt").assertIsDisplayed()
        compose.onNodeWithText("A caption").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<String>(), events) }
        compose.onNodeWithText("Open").performClick()
        compose.onNodeWithText("Save a copy…").performClick()
        compose.onNodeWithContentDescription("Attach media or file").performClick()
        compose.runOnIdle { assertEquals(listOf("open ${sample.id}", "save ${sample.id}", "attach"), events) }
    }

    @Test fun savedOfflineSessionCanOpenNearbyDuringRestoreWithoutResettingAccount() {
        var nearbyOpens = 0
        val offline = MessengerState(hasSavedSession = true, connection = MessengerConnection.Offline)
        compose.setContent { MaterialTheme {
            SavedSessionScreen(offline, busy = true, restore = { error("Unexpected restore") }, reset = { error("Unexpected reset") },
                nearby = { nearbyOpens++ })
        } }
        compose.onNodeWithText("Nearby text without internet").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, nearbyOpens) }
    }

    @Test fun privateTextPreviewRendersInAppAndOmitsFormatControls() {
        val bytes = "Private\u202e notes".toByteArray()
        val attachment = MessengerAttachment(MessengerAttachmentKind.File, "notes.txt", "text/plain", bytes.size.toLong())
        compose.setContent { MaterialTheme { MessengerMediaPreview(attachment, bytes) } }
        compose.waitUntil(5_000) {
            runCatching { compose.onNodeWithText("Private notes").assertIsDisplayed() }.isSuccess
        }
        compose.onNodeWithText("Private notes").assertIsDisplayed()
    }

    @Test fun mobilePolicyPersistsOnlyTheSelectedDownloadChoice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val previous = mediaPolicy(context)
        try {
            setMediaPolicy(context, MobileMediaPolicy.Ask)
            compose.setContent { MaterialTheme { MessengerMediaSettings {} } }
            compose.onNodeWithText("Wi-Fi only").performClick()
            compose.runOnIdle { assertEquals(MobileMediaPolicy.WifiOnly, mediaPolicy(context)) }
            compose.onNodeWithText("Allow mobile data").performClick()
            compose.runOnIdle { assertEquals(MobileMediaPolicy.Allow, mediaPolicy(context)) }
        } finally { setMediaPolicy(context, previous) }
    }

    @Test fun searchFiltersCurrentChatAndClosesWithoutChangingTheComposer() {
        compose.setContent { MaterialTheme { Chat(state, {}, { _, _ -> }, {}, {}, {}) } }
        compose.onNodeWithText("Write a message").performTextInput("Unsent draft")
        compose.onNodeWithContentDescription("Conversation options").performClick()
        compose.onNodeWithText("Search messages").performClick()
        compose.onNodeWithText("Search recent messages").performTextInput("NOTES")
        compose.onNodeWithText("1 match").assertIsDisplayed()
        compose.onNodeWithText("notes.txt").assertIsDisplayed()
        compose.onNodeWithText("Search recent messages").performTextReplacement("unrelated")
        compose.onNodeWithText("No matches in the loaded messages").assertIsDisplayed()
        compose.onNodeWithText("Close search").performClick()
        compose.onNodeWithText("Unsent draft").assertIsDisplayed()
    }

    @Test fun editingAndDeletingOwnSentTextRequireExplicitConfirmation() {
        val original = sample.copy(text = "Before", timestampMillis = System.currentTimeMillis(),
            sender = requireNotNull(state.userId), own = true, delivery = MessengerDelivery.Sent,
            attachment = null, editableText = true)
        var edit: Triple<String, String, String>? = null
        var deleted: String? = null
        val actions = MessengerChatActions(reply = { _, _, _ -> }, react = { _, _, _ -> },
            edit = { id, before, after, done -> edit = Triple(id, before, after); done(true) },
            delete = { id, done -> deleted = id; done(true) })
        compose.setContent { MaterialTheme { Chat(state.copy(messages = listOf(original)), {}, { _, _ -> }, {}, {}, {}, actions = actions) } }
        compose.onNodeWithContentDescription("Message actions").performClick()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithText("Message").performTextReplacement("After")
        compose.runOnIdle { assertNull(edit) }
        compose.onNodeWithText("Save edit").performClick()
        compose.runOnIdle { assertEquals(Triple(original.id, "Before", "After"), edit) }
        compose.onNodeWithContentDescription("Message actions").performClick()
        compose.onNodeWithText("Delete for everyone").performClick()
        compose.runOnIdle { assertNull(deleted) }
        compose.onNodeWithText("Delete").performClick()
        compose.runOnIdle { assertEquals(original.id, deleted) }
    }

    @Test fun replyRequiresExplicitSendAndReactionRequiresExplicitSelection() {
        var reply: Pair<String, String>? = null
        var reaction: Triple<String, String, Boolean>? = null
        val actions = MessengerChatActions(
            reply = { id, body, accepted -> reply = id to body; accepted() },
            react = { id, emoji, active -> reaction = Triple(id, emoji, active) },
        )
        compose.setContent { MaterialTheme { Chat(state, {}, { _, _ -> }, {}, {}, {}, actions = actions) } }
        compose.onNodeWithContentDescription("Message actions").performClick()
        compose.onNodeWithText("Reply").performClick()
        compose.onNodeWithText("Reply to notes.txt").assertIsDisplayed()
        compose.onNodeWithText("Write a message").performTextInput("Thank you")
        compose.runOnIdle { assertNull(reply) }
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.runOnIdle { assertEquals(sample.id to "Thank you", reply) }
        compose.onNodeWithContentDescription("Message actions").performClick()
        compose.onNodeWithText("React").performClick()
        compose.runOnIdle { assertNull(reaction) }
        compose.onNodeWithContentDescription("Add 👍 reaction").performClick()
        compose.runOnIdle { assertEquals(Triple(sample.id, "👍", true), reaction) }
    }
}
