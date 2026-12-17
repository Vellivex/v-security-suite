package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerSafetyTest {
    @Test fun restrictionsAreEncryptedAndFailClosedForAnotherOwnerOrModifiedBytes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, UUID.randomUUID().toString()).apply { check(mkdirs()) }
        val key = ByteArray(32) { it.toByte() }
        val actor = "@test:example.test"
        val blocked = "@blocked:example.test"
        val policy = MessengerSafetyPolicy(setOf(blocked)).hide("!chat:example.test", "\$secret")
        try {
            MessengerSafetyStore(directory, actor, key).apply { save(policy); close() }
            val file = directory.listFiles()!!.single()
            assertFalse(file.readBytes().decodeToString().contains(blocked))
            assertFalse(file.readBytes().decodeToString().contains("\$secret"))
            MessengerSafetyStore(directory, actor, key).apply { assertEquals(policy, this.policy); close() }
            assertTrue(runCatching { MessengerSafetyStore(directory, "@other:example.test", key) }.isFailure)
            val altered = file.readBytes()
            altered[altered.lastIndex] = (altered.last().toInt() xor 1).toByte()
            file.writeBytes(altered)
            assertTrue(runCatching { MessengerSafetyStore(directory, actor, key) }.isFailure)
        } finally {
            key.fill(0)
            directory.deleteRecursively()
        }
    }

    @Test fun verifiedPairHonoursDeletesAndBlocksAcrossRestart() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = localFixture()
        val id = UUID.randomUUID().toString().take(12)
        val ownerId = "owner-$id"
        val peerId = "peer-$id"
        var owner = MatrixRepository(context, ownerId)
        val peer = MatrixRepository(context, peerId)
        try {
            for ((client, name) in listOf(owner to ownerId, peer to peerId)) {
                fixture.signIn(client, "$name@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
            }
            val room = directRoom(owner, peer)
            verifyPair(owner, peer, room)
            val self = requireNotNull(owner.state.value.userId)
            val other = requireNotNull(peer.state.value.userId)
            assertTrue(peer.sendMessage("First example"))
            val incoming = withTimeout(45_000) {
                owner.state.first { it.messages.any { m -> m.text == "First example" } }
            }.messages.first { it.text == "First example" }
            assertFalse(owner.removeMessage(self, room, incoming.id, true))
            assertTrue(owner.reportSafety(self, room, incoming.id, SafetyReport.Spam))
            assertTrue(owner.removeMessage(self, room, incoming.id, false))
            assertTrue(owner.state.value.messages.none { it.id == incoming.id })
            assertTrue(owner.sendMessage("Second example"))
            val sent = withTimeout(45_000) {
                peer.state.first { it.messages.any { m -> m.text == "Second example" } }
            }.messages.first { it.text == "Second example" }
            // Server confirmation can arrive before the SDK replaces the local echo.
            // Mirror the UI guard, including the server timestamp and sent state.
            val confirmed = withTimeout(45_000) {
                owner.state.first { state -> state.messages.any { it.id == sent.id && it.delivery == MessengerDelivery.Sent } }
            }.messages.single { it.id == sent.id }
            assertTrue("Only an authenticated own event may be retracted", confirmed.own && confirmed.sender == self)
            assertTrue("Wait for a server event ID before retracting", confirmed.id.startsWith('$'))
            val clockGap = confirmed.timestampMillis - System.currentTimeMillis()
            assertTrue("Clock difference too large for a new message", clockGap <= 30_000)
            // The test homeserver replenishes its room-event budget at one event per five seconds.
            kotlinx.coroutines.delay(maxOf(5_200L, clockGap + 100L))
            val item = owner.state.value.messages.single { it.id == sent.id }
            assertTrue("The original message must pass the same age and ownership checks as the app",
                item.canRetract(System.currentTimeMillis()))
            val removed = owner.removeMessage(self, room, sent.id, true)
            assertTrue("Server retraction must succeed. " + owner.state.value.error.orEmpty(), removed)
            withTimeout(45_000) { peer.state.first { it.messages.none { m -> m.id == sent.id } } }
            assertTrue(owner.changeBlock(self, other, false, true))
            assertFalse(owner.checkCallPeer(room, other))
            assertFalse(owner.openRoom(room))
            assertNull(owner.createDirectMessage(other))
            owner.close()
            owner = MatrixRepository(context, ownerId)
            assertTrue(owner.restore())
            withTimeout(45_000) { owner.state.first { it.recovery == MessengerRecovery.Ready } }
            assertTrue(owner.state.value.rooms.none { it.id == room })
            assertTrue(owner.changeBlock(self, other, false, false))
            withTimeout(45_000) { owner.state.first { it.rooms.any { r -> r.id == room } } }
            assertTrue(owner.openRoom(room))
            assertTrue(peer.sendMessage("New example"))
            withTimeout(45_000) { owner.state.first { it.messages.any { m -> m.text == "New example" } } }
            assertFalse(owner.state.value.messages.any { it.id == incoming.id || it.id == sent.id })
        } finally {
            owner.close()
            peer.close()
            MessengerSessionStore(context, ownerId).clear()
            MessengerSessionStore(context, peerId).clear()
        }
    }
}
