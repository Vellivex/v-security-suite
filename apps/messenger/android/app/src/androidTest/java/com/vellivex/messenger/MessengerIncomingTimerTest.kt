package com.vellivex.messenger

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerIncomingTimerTest {
    private companion object {
        // Each test signs in two different synthetic accounts. All tests in this
        // class share one loopback address with a six-request, 60-second budget.
        private var pairsStarted = 0
        private var firstPairFinishedAt = 0L
    }

    @Before fun respectSignInWindow() {
        // Anchor after the first two sign-ins, before starting the next pair.
        // Never retry a rejected request or change the service's admission rules.
        if (pairsStarted == 1) firstPairFinishedAt = SystemClock.elapsedRealtime()
        if (pairsStarted == 3) {
            val remaining = firstPairFinishedAt + 62_000L - SystemClock.elapsedRealtime()
            if (remaining > 0L) SystemClock.sleep(remaining)
            pairsStarted = 0
        }
        pairsStarted++
    }

    @Test fun localViewConsumesOnlyOneCoveredTextAndItsHideSurvivesRestart() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().take(12)
        val readerKey = "opener-$suffix"
        val senderKey = "contact-$suffix"
        var reader = MatrixRepository(context, readerKey)
        val sender = MatrixRepository(context, senderKey)
        try {
            for ((client, name) in listOf(reader to readerKey, sender to senderKey)) {
                fixture.signIn(client, "$name@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
            }
            val id = directRoom(reader, sender)
            verifyPair(reader, sender, id)
            reader.cancelVerification()
            reader.closeRoom()
            assertTrue(reader.openRoom(id))
            val account = requireNotNull(reader.state.value.userId)
            val cap = ChatExpiry.Hour
            val window = requireNotNull(ChatExpiry.fromMillis(5_000))
            assertTrue(reader.setIncomingTimer(account, id, ChatTimerChoice(cap)))
            delay(50)
            assertFalse(reader.setOpeningTimer(account, id, ChatExpiry.Day, ChatTimerChoice(window)))
            assertTrue(reader.setOpeningTimer(account, id, cap, ChatTimerChoice(window)))
            delay(2_000)
            val text = "Synthetic covered fixture"
            assertTrue(sender.sendMessage(text))
            val screen = withTimeout(45_000) {
                reader.state.first { it.messages.any { m -> m.openWindowMillis > 0L } }
            }
            val room = requireNotNull(screen.selectedRoom)
            val marker = screen.messages.single { it.openWindowMillis > 0L }
            assertEquals(marker.timestampMillis + cap.millis, marker.expiresAt)
            assertEquals(window.millis, marker.openWindowMillis)
            assertEquals("", marker.text)
            assertFalse(reader.setReaction(id, marker.id, MESSENGER_REACTIONS.first(), true))
            assertNull(reader.openIncomingText(account, room, marker) { false })
            assertNull(reader.openIncomingText(account, room, marker.copy(timestampMillis = 1L)) { true })
            val viewer = requireNotNull(reader.openIncomingText(account, room, marker) { true })
            assertEquals(text, viewer.read(System.currentTimeMillis(), SystemClock.elapsedRealtime()))
            assertTrue(reader.state.value.messages.none { it.id == marker.id })
            assertTrue(reader.safetyPolicy(account)?.deleted(id, marker.id, marker.timestampMillis) == true)
            assertNull(reader.openIncomingText(account, room, marker) { true })
            withTimeout(10_000) { viewer.closed.first { it } }
            assertNull(viewer.read(System.currentTimeMillis(), SystemClock.elapsedRealtime()))
            assertTrue(sender.state.value.messages.any { it.text == text && it.expiresAt == null })

            assertTrue(reader.setIncomingTimer(account, id, ChatTimerChoice(null)))
            delay(2_000)
            assertTrue(sender.sendMessage("After the covered fixture"))
            reader.close()
            reader = MatrixRepository(context, readerKey)
            assertTrue(reader.restore())
            withTimeout(45_000) {
                reader.state.first { it.recovery == MessengerRecovery.Ready && it.rooms.any { r -> r.id == id } }
            }
            assertTrue(reader.openRoom(id))
            val restored = withTimeout(45_000) {
                reader.state.first { it.messages.any { m -> m.text == "After the covered fixture" } }
            }
            assertTrue(reader.safetyPolicy(account)?.deleted(id, marker.id, marker.timestampMillis) == true)
            assertTrue(restored.messages.none { it.id == marker.id || it.text == text })
        } finally {
            reader.close()
            sender.close()
            MessengerSessionStore(context, readerKey).clear()
            MessengerSessionStore(context, senderKey).clear()
        }
    }

    @Test fun localExpirySurvivesDisablingAndReopeningAndNeverChangesTheSenderCopy() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().take(12)
        val readerKey = "reader-$suffix"
        val senderKey = "sender-$suffix"
        var reader = MatrixRepository(context, readerKey)
        val sender = MatrixRepository(context, senderKey)
        try {
            for ((client, name) in listOf(reader to readerKey, sender to senderKey)) {
                fixture.signIn(client, "$name@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
            }
            val room = directRoom(reader, sender)
            verifyPair(reader, sender, room)
            val account = requireNotNull(reader.state.value.userId)
            val duration = checkNotNull(ChatExpiry.fromMillis(12_000))
            assertTrue(reader.setIncomingTimer(account, room, ChatTimerChoice(duration)))
            delay(2_000) // Allow small host and emulator clock differences at the transition.
            assertTrue(sender.sendMessage("Temporary fixture"))
            val incoming = withTimeout(45_000) {
                reader.state.first { it.messages.any { m -> m.text == "Temporary fixture" } }
                    .messages.single { it.text == "Temporary fixture" }
            }
            assertEquals(incoming.timestampMillis + duration.millis, incoming.expiresAt)
            assertFalse(incoming.eligibleForHistory())
            assertTrue(reader.setIncomingTimer(account, room, ChatTimerChoice(null)))
            withTimeout(30_000) { reader.state.first { it.messages.none { m -> m.id == incoming.id } } }
            assertTrue(sender.state.value.messages.any { it.text == "Temporary fixture" && it.expiresAt == null })
            assertTrue(sender.sendMessage("Persistent fixture"))
            withTimeout(45_000) { reader.state.first { it.messages.any { m -> m.text == "Persistent fixture" } } }
            reader.close()
            reader = MatrixRepository(context, readerKey)
            assertTrue(reader.restore())
            withTimeout(45_000) { reader.state.first { it.recovery == MessengerRecovery.Ready && it.rooms.any { r -> r.id == room } } }
            assertTrue(reader.openRoom(room))
            val restored = withTimeout(45_000) {
                reader.state.first { it.messages.any { m -> m.text == "Persistent fixture" && m.expiresAt == null } }
            }
            assertTrue(restored.messages.none { it.id == incoming.id })
            assertEquals(incoming.expiresAt, reader.safetyPolicy(account)?.incomingTimers?.deadline(room, incoming.timestampMillis))
        } finally {
            reader.close()
            sender.close()
            MessengerSessionStore(context, readerKey).clear()
            MessengerSessionStore(context, senderKey).clear()
        }
    }

    @Test fun incomingAttachmentCapHidesAnOrdinaryFileEvenAfterDisablingAndRestoring() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().take(12)
        val readerKey = "media-reader-$suffix"
        val senderKey = "media-sender-$suffix"
        var reader = MatrixRepository(context, readerKey)
        val sender = MatrixRepository(context, senderKey)
        try {
            for ((client, name) in listOf(reader to readerKey, sender to senderKey)) {
                fixture.signIn(client, "$name@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
            }
            val room = directRoom(reader, sender)
            verifyPair(reader, sender, room)
            val account = requireNotNull(reader.state.value.userId)
            val cap = requireNotNull(ChatExpiry.fromMillis(15_000L))
            assertTrue(reader.setIncomingMediaTimer(account, room, ChatTimerChoice(cap)))
            delay(2_000)
            val bytes = "Synthetic document".encodeToByteArray()
            assertTrue(sender.sendAttachment(room, "timed-local.txt", "text/plain", bytes, caption = "Limited file"))
            val file = withTimeout(30_000L) {
                reader.state.first { it.messages.any { m -> m.attachment?.name == "timed-local.txt" } }
                    .messages.single { it.attachment?.name == "timed-local.txt" }
            }
            assertEquals(file.timestampMillis + cap.millis, file.expiresAt)
            assertFalse(file.canExportAttachment() || file.canForward() || file.canPinMessage() || file.eligibleForHistory())
            val imported = HistoryLine(room, "Private", file.id, file.sender, file.timestampMillis, file.text, file.attachment)
            assertFalse(reader.historyAllowed(account, imported))
            val opened = requireNotNull(reader.readAttachment(room, file.id))
            try { assertArrayEquals(bytes, opened) } finally { opened.fill(0) }
            assertTrue(reader.setIncomingMediaTimer(account, room, ChatTimerChoice(null)))
            assertFalse(reader.historyAllowed(account, imported))
            withTimeout(25_000L) { reader.state.first { it.messages.none { m -> m.id == file.id } } }
            assertNull(reader.readAttachment(room, file.id))
            assertTrue(sender.state.value.messages.any { it.id == file.id && it.expiresAt == null })
            assertTrue(sender.sendAttachment(room, "after.txt", "text/plain", bytes))
            reader.close()
            reader = MatrixRepository(context, readerKey)
            assertTrue(reader.restore())
            withTimeout(45_000L) {
                reader.state.first { it.recovery == MessengerRecovery.Ready && it.rooms.any { r -> r.id == room } }
            }
            assertTrue(reader.openRoom(room))
            val restored = withTimeout(45_000L) {
                reader.state.first { it.messages.any { m -> m.attachment?.name == "after.txt" && m.expiresAt == null } }
            }
            assertTrue(restored.messages.none { it.id == file.id })
            assertFalse(reader.historyAllowed(account, imported))
            assertNull(reader.readAttachment(room, file.id))
            assertEquals(file.expiresAt, reader.safetyPolicy(account)?.incomingTimers?.mediaDeadline(room, file.timestampMillis))
        } finally {
            reader.close()
            sender.close()
            MessengerSessionStore(context, readerKey).clear()
            MessengerSessionStore(context, senderKey).clear()
        }
    }

    @Test fun visibleBatchStartsLocallyAndUnseenTextStillWaitsAfterRestart() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().take(12)
        val readerKey = "timeread-$suffix"
        val senderKey = "timesend-$suffix"
        var reader = MatrixRepository(context, readerKey)
        val sender = MatrixRepository(context, senderKey)
        try {
            for ((client, name) in listOf(reader to readerKey, sender to senderKey)) {
                fixture.signIn(client, "$name@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
            }
            val id = directRoom(reader, sender)
            verifyPair(reader, sender, id)
            reader.cancelVerification()
            reader.closeRoom()
            assertTrue(reader.openRoom(id))
            val account = requireNotNull(reader.state.value.userId)
            assertTrue(reader.setChatSharing(account, id, ChatSharing()))
            assertTrue(reader.setReadingTimer(account, id, null, ChatTimerChoice(ChatExpiry.Hour)))
            delay(2_000)
            val bodies = listOf("Visible one", "Unseen two", "Visible three")
            for (body in bodies) assertTrue(sender.sendMessage(body))
            val markers = withTimeout(45_000) {
                reader.state.first { it.messages.count { row -> row.waitingForRead } == 3 }
                    .messages.filter { it.waitingForRead }
            }
            assertTrue(markers.all { it.text.isEmpty() })
            val visible = listOf(markers.first(), markers.last())
            val paused = ChatVisit(account, id).apply { this.visible = false }
            reader.startVisibleTextTimers(paused, visible)
            assertTrue(reader.state.value.messages.none { it.text in bodies })
            reader.startVisibleTextTimers(ChatVisit(account, id), visible)
            val started = reader.state.value.messages.filter { it.text in bodies }
            assertEquals(listOf(bodies.first(), bodies.last()), started.map { it.text })
            val deadline = requireNotNull(started.first().expiresAt)
            assertEquals(deadline, started.last().expiresAt)
            assertTrue(reader.setReadingTimer(account, id, null, ChatTimerChoice(null)))
            reader.close()
            reader = MatrixRepository(context, readerKey)
            assertTrue(reader.restore())
            withTimeout(45_000) {
                reader.state.first { it.recovery == MessengerRecovery.Ready && it.rooms.any { r -> r.id == id } }
            }
            assertTrue(reader.openRoom(id))
            val restored = withTimeout(45_000) {
                reader.state.first { it.messages.count { row -> row.id in markers.map { m -> m.id } } == 3 }
            }
            assertEquals(started.map { it.text }, restored.messages.filter { it.expiresAt == deadline }.map { it.text })
            val unread = restored.messages.single { it.waitingForRead }
            assertEquals(markers[1].id, unread.id)
            assertEquals("", unread.text)
            reader.startVisibleTextTimers(ChatVisit(account, id), listOf(unread))
            val later = reader.state.value.messages.single { it.id == unread.id }
            assertEquals(bodies[1], later.text)
            assertTrue(requireNotNull(later.expiresAt) > deadline)
            assertTrue(sender.state.value.messages.filter { it.text in bodies }.all { it.expiresAt == null })
        } finally {
            reader.close()
            sender.close()
            MessengerSessionStore(context, readerKey).clear()
            MessengerSessionStore(context, senderKey).clear()
        }
    }
}
