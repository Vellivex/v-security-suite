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
            val owner = requireNotNull(state.userId)
            val inbox = requireNotNull(client.readPersonalInbox(owner))
            assertFalse(inbox.separateRequests)
            assertFalse(inbox.hideInboxPreviews)
            val separate = inbox.copy(separateRequests = true, hideInboxPreviews = true).editFolder(null, "Private", setOf(room))
            assertTrue(client.savePersonalInbox(owner, separate))
            assertEquals(separate, client.readPersonalInbox(owner))
            assertNull(client.readPersonalInbox("@other:example.test"))
            assertFalse(client.savePersonalInbox("@other:example.test", inbox))
            assertEquals(separate, client.readPersonalInbox(owner))
            assertTrue(client.savePersonalInbox(owner, separate.copy(separateRequests = false)))
            assertEquals(separate.copy(separateRequests = false), client.readPersonalInbox(owner))
            val mine = Sticker(MY_STICKERS, "Take care", 0)
            val initial = requireNotNull(client.readStickers(owner))
            val saved = initial.save(null, mine).toggle(mine)
            assertTrue(client.saveStickers(owner, initial, saved))
            assertEquals(saved, client.readStickers(owner))
            assertFalse(client.saveStickers(owner, initial, StickerBook()))
            assertEquals(saved, client.readStickers(owner))
            val text = "A link https://news.example/reading"
            val preview = SitePreview("https://news.example/reading", "Read today", "A note for later")
            assertTrue(client.sendWithPreview(owner, item, text, preview))
            withTimeout(60_000) {
                client.state.first { s -> s.messages.any { it.text == text && it.sitePreview == preview } }
            }
            assertTrue(client.sendMessage("Personal note $id"))
            withTimeout(60_000) { client.state.first { s -> s.messages.any { it.text == "Personal note $id" } } }
            client.closeRoom()
            // Only the latest authenticated remote event can become the inbox
            // subtitle. Reading it must leave the current activity in Messages.
            withTimeout(30_000L) {
                while (true) {
                    val current = client.state.value.rooms.single { it.id == room }
                    val latest = client.localInboxMessages(owner, current, preview = true)?.singleOrNull()
                    if (latest?.text == "Personal note $id") {
                        val policy = checkNotNull(client.safetyPolicy(owner))
                        val shown = checkNotNull(InboxRecent.from(owner, current, latest, policy, showText = true))
                        assertEquals("Personal note $id", shown.line)
                        val hidden = checkNotNull(InboxRecent.from(owner, current, latest, policy, showText = false))
                        assertNull(hidden.line)
                        assertEquals(shown.time, hidden.time)
                        assertNull(client.localInboxMessages("@other:example.test", current, preview = true))
                        // Exercise full search as well as the single-line preview on ART.
                        val found = client.localInboxMessages(owner, current)
                        if (found?.any { it.id == latest.id && it.text == latest.text } != true) {
                            kotlinx.coroutines.delay(250)
                            continue
                        }
                        assertNull(client.localInboxMessages("@other:example.test", current))
                        break
                    }
                    kotlinx.coroutines.delay(250)
                }
            }
            assertNull(client.state.value.selectedRoomId)
            assertTrue(client.state.value.messages.isEmpty())
            assertTrue(client.changeInboxStatus(room, archived = true))
            withTimeout(30_000) { client.state.first { s -> s.rooms.any { it.id == room && it.archived } } }
            assertEquals(room, client.personalNotesRoom())
            assertTrue(client.changeInboxStatus(room, archived = false, unread = true))
            withTimeout(30_000) { client.state.first { s -> s.rooms.any { it.id == room && !it.archived && it.unread } } }
            assertTrue(client.changeInboxStatus(room, unread = false))
            withTimeout(30_000) { client.state.first { s -> s.rooms.any { it.id == room && !it.unread } } }
            assertTrue(client.setConversationPinned(room, true))
            assertEquals(false, client.inboxSync(owner))
            val store = MessengerSessionStore(context, id)
            val session = checkNotNull(store.read())
            val storeId = session.storeId
            session.storeKey.fill(0)
            val labels = store.loadInboxMarks(storeId)
            assertFalse(labels.sync)
            assertEquals(true, labels[room].pinned)
            assertEquals(false, labels[room].archived)
            assertEquals(false, labels[room].unread)
            assertFalse(client.setInboxSync("@other:example.test", false, true))
            assertTrue(client.setInboxSync(owner, false, true))
            assertFalse(client.setInboxSync(owner, false, false))
            assertEquals(true, client.inboxSync(owner))
            assertEquals(labels[room], store.loadInboxMarks(storeId)[room])
            // Only a future explicit edit releases the matching override.
            assertTrue(client.changeInboxStatus(room, archived = true))
            withTimeout(30_000) { client.state.first { s -> s.rooms.any { it.id == room && it.archived } } }
            assertEquals(labels[room].copy(archived = null), store.loadInboxMarks(storeId)[room])
            assertTrue(client.setInboxSync(owner, true, false))
            assertTrue(client.changeInboxStatus(room, archived = false))
            client.refreshRooms()
            val local = client.state.value.rooms.single { it.id == room }
            assertTrue(local.pinned && !local.archived && !local.unread)
            assertEquals(labels[room], store.loadInboxMarks(storeId)[room])
            assertTrue(client.openRoom(room))
            withTimeout(60_000) { client.state.first { s -> s.messages.any { it.text == "Personal note $id" } } }
        } finally {
            client.close()
            MessengerSessionStore(context, id).clear()
            MessengerAlertPreferences(context, id).clearForSignOut()
        }
    }
}
