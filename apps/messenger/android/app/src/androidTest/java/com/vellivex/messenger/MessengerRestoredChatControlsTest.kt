package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerRestoredChatControlsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun filteringIsLocalAndJumpDisappearsWhenAccessOrTheLiveEventChanges() {
        val owner = "@owner:example.test"
        val peer = "@peer:example.test"
        val room = MessengerRoom("!chat:example.test", "Chat", peer, MessengerMembership.Joined,
            encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("verified"))
        val message = HistoryLine(room.id, "Former name", "\$event", peer, 10, "Private")
        val initial = MessengerState(owner, connection = MessengerConnection.Synced,
            recovery = MessengerRecovery.Ready, rooms = listOf(room))
        var state by mutableStateOf(initial)
        var allRooms by mutableStateOf(true)
        var opens = 0
        compose.setContent {
            VxTheme {
                Column {
                    RestoredChatControls(state, room, message, allRooms, true,
                        limit = { allRooms = false }, open = { opens++ })
                }
            }
        }
        compose.onNodeWithText("Search only this chat").performClick()
        compose.onNodeWithText("Search only this chat").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, opens) }
        compose.onNodeWithText("Open in verified chat").performClick()
        compose.runOnIdle {
            assertEquals(1, opens)
            state = initial.copy(selectedRoomId = room.id, busy = true)
        }
        compose.onNodeWithText("Jump to restored copy").assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(busy = false) }
        compose.onNodeWithText("Jump to restored copy").performClick()
        compose.runOnIdle {
            assertEquals(2, opens)
            state = state.copy(messages = listOf(MessengerMessage(message.id, peer, "Current", 10,
                false, MessengerDelivery.Received)))
        }
        compose.onNodeWithText("A live message takes priority here.").assertExists()
        compose.onNodeWithText("Jump to restored copy").assertDoesNotExist()
        compose.runOnIdle { state = initial.copy(verification = MessengerVerification(peer, MessengerVerificationStage.Compare)) }
        compose.onNodeWithText("Open in verified chat").assertDoesNotExist()
        compose.runOnIdle { state = initial.copy(selectedRoomId = "!other:example.test") }
        compose.onNodeWithText("Jump to restored copy").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, opens) }
    }
}
