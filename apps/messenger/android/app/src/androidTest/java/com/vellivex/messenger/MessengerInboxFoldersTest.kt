package com.vellivex.messenger

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

@RunWith(AndroidJUnit4::class)
class MessengerInboxFoldersTest {
    @get:Rule val compose = createComposeRule()
    private val account = "@alice:example.test"
    private val room = MessengerRoom("!private:example.test", "Family", null, MessengerMembership.Joined, true, true,
        isGroup = true)
    private val dm = room.copy(id = "!contact:example.test", title = "Contact", isGroup = false)

    @Test fun pinArchiveUnarchiveAndGroupFiltersAreReachableFromTheInbox() {
        compose.setContent {
            var filter by remember { mutableStateOf(InboxFilter.All) }
            var saved by remember { mutableStateOf(MessengerInboxFolders()) }
            val state = MessengerState(userId = account, rooms = listOf(dm, room), inboxFolders = saved)
            MaterialTheme {
                Inbox(state, filter, { filter = it }, {}, {}, {}, {}, {}, move = { user, id, to ->
                    assertEquals(account, user)
                    saved = saved.move(id, to)
                })
            }
        }
        compose.onNodeWithContentDescription("Manage chat with Family").performClick()
        compose.onNodeWithText("Pin chat").performClick()
        compose.onNodeWithText("Pinned").assertIsDisplayed()
        compose.onNodeWithContentDescription("Manage chat with Family").performClick()
        compose.onNodeWithText("Archive chat").performClick()
        compose.onNodeWithText("Family").assertDoesNotExist()
        compose.onNodeWithText("Archived").performClick()
        compose.onNodeWithText("Family").assertIsDisplayed()
        compose.onNodeWithContentDescription("Manage chat with Family").performClick()
        compose.onNodeWithText("Unarchive chat").performClick()
        compose.onNodeWithText("No archived chats").assertIsDisplayed()
        compose.onNodeWithText("Groups").performClick()
        compose.onNodeWithText("Family").assertIsDisplayed()
        compose.onNodeWithText("Contact").assertDoesNotExist()
    }

    @Test fun localChatOrganisationIsEncryptedAndBoundToThisAccountAndSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sessions = MessengerSessionStore(context, "inbox-" + UUID.randomUUID().toString().take(8))
        val session = sessions.newSession(Session(accessToken = "test", refreshToken = null, userId = account,
            deviceId = "QA", homeserverUrl = "https://example.test", oauthData = null, slidingSyncVersion = SlidingSyncVersion.NATIVE))
        try {
            sessions.write(session)
            val file = sessions.sdkDirectory(session).resolve("inbox-folders.gcm")
            val store = sessions.inboxFolders(session.storeId, account)
            store.move(room.id, InboxDestination.Archived)
            val updated = sessions.inboxFolders(session.storeId, account).move(dm.id, InboxDestination.Pinned)
            // Read transactionally from disk on every update, including writes from independently reopened stores.
            assertEquals(MessengerInboxFolders(setOf(dm.id), setOf(room.id)), updated)
            assertEquals(updated, sessions.inboxFolders(session.storeId, account).read())
            assertFalse(file.readBytes().decodeToString().contains(room.id))
            assertTrue(runCatching { sessions.inboxFolders(session.storeId, "@other:example.test").read() }.isFailure)
            file.writeBytes(file.readBytes().also { bytes -> bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte() })
            assertTrue(runCatching { store.move(room.id, InboxDestination.Inbox) }.isFailure)
            sessions.clear()
            assertFalse(file.exists())
        } finally {
            session.storeKey.fill(0)
            sessions.clear()
        }
    }

}
