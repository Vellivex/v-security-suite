package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerIncomingTimerTest {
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
}
