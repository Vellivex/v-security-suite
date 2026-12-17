package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerPersonalInboxTest {
    @Test fun personalRoomIsPrivateAndSurvivesArchiving() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "notes-" + UUID.randomUUID().toString().take(12)
        val client = MatrixRepository(context, id)
        try {
            fixture.signIn(client, "$id@example.test")
            fixture.createRecoveryFor(client).fill('\u0000')
            withTimeout(60_000) { client.state.first { it.recovery == MessengerRecovery.Ready && it.connection == MessengerConnection.Synced } }
            val room = client.personalNotesRoom() ?: withTimeout(60_000) {
                client.state.first { it.rooms.any { candidate -> candidate.selfNotes } }.rooms.single { it.selfNotes }.id
            }
            assertTrue(client.openRoom(room))
            val state = client.state.value
            val item = checkNotNull(state.selectedRoom)
            assertTrue(state.canSend && item.selfNotes && item.encrypted)
            assertFalse(item.isGroup || item.canInvite)
            assertNull(item.peerId)
            assertTrue(client.sendMessage("Personal note $id"))
            withTimeout(60_000) { client.state.first { s -> s.messages.any { it.text == "Personal note $id" } } }
            client.closeRoom()
            assertTrue(client.changeInboxStatus(room, archived = true))
            withTimeout(30_000) { client.state.first { s -> s.rooms.any { it.id == room && it.archived } } }
            assertEquals(room, client.personalNotesRoom())
            assertTrue(client.changeInboxStatus(room, archived = false, unread = true))
            withTimeout(30_000) { client.state.first { s -> s.rooms.any { it.id == room && !it.archived && it.unread } } }
            assertTrue(client.changeInboxStatus(room, unread = false))
            withTimeout(30_000) { client.state.first { s -> s.rooms.any { it.id == room && !it.unread } } }
            assertTrue(client.openRoom(room))
            withTimeout(60_000) { client.state.first { s -> s.messages.any { it.text == "Personal note $id" } } }
        } finally {
            client.close()
            MessengerSessionStore(context, id).clear()
            MessengerAlertPreferences(context, id).clearForSignOut()
        }
    }
}
