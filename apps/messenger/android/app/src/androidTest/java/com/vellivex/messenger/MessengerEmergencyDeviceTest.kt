package com.vellivex.messenger

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Selected by method on a disposable emulator; the host disconnects loopback between stages. */
@RunWith(AndroidJUnit4::class)
class MessengerEmergencyDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val application get() = context.applicationContext as MessengerApplication

    @Before fun requireDedicatedFixture() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("messengerEmergencyFixture") == "isolated")
        check(BuildConfig.DEBUG && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.packageName == "com.vellivex.messenger.alpha")
    }

    @Test fun seedOwnedFixtureChat() = runBlocking<Unit> {
        val fixture = localFixture()
        check(fixture.matrix == "http://127.0.0.1:8008")
        val sessions = MessengerSessionStore(context, "default")
        val lock = MessengerAppLockStore(context)
        val erasure = MessengerErasure(context)
        check(!sessions.exists() && !lock.enabled && erasure.phase() == ErasurePhase.Off)
        val owner = application.repository
        val id = UUID.randomUUID().toString().take(16)
        val email = OWNER_EMAIL
        val peerNamespace = "peer-$id"
        val peer = MatrixRepository(context, peerNamespace)
        try {
            fixture.signIn(owner, email)
            val nextCodeTime = SystemClock.elapsedRealtime() + 61_000
            fixture.signIn(peer, "peer-$id@example.test")
            for (client in listOf(owner, peer)) {
                fixture.createRecoveryFor(client).fill('\u0000')
                withTimeout(45_000) { client.state.first { it.recovery == MessengerRecovery.Ready } }
            }
            val room = directRoom(owner, peer)
            verifyPair(owner, peer, room)
            val text = "Private synthetic message $id"
            assertTrue(peer.sendMessage(text))
            withTimeout(45_000) { owner.state.first { s -> s.messages.any { it.text == text } } }
            val saved = checkNotNull(sessions.read())
            try { assertTrue(sessions.hasSdkStore(saved)) } finally { saved.storeKey.fill(0) }
            assertTrue(lock.enroll(NORMAL_PIN))
            val user = checkNotNull(owner.state.value.userId)
            assertNull(MessengerHardenedAccess(context).validUntil(user))
            val settings = EmergencyAccountSettings(application, user)
            val failure = runCatching { settings.requestCode(email, NORMAL_PIN, disable = false) }.exceptionOrNull()
            assertTrue(failure is MessengerFailure)
            assertEquals(ErasurePhase.Off, erasure.phase())
            delay((nextCodeTime - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        } finally {
            peer.close()
            MessengerSessionStore(context, peerNamespace).clear()
        }
    }

    @Test fun enrollOwnedFixture() = runBlocking<Unit> {
        val fixture = localFixture()
        check(fixture.matrix == "http://127.0.0.1:8008")
        val owner = application.repository
        if (owner.state.value.recovery != MessengerRecovery.Ready) {
            check(owner.restore())
            withTimeout(45_000) { owner.state.first { it.recovery == MessengerRecovery.Ready } }
        }
        val user = checkNotNull(owner.state.value.userId)
        val status = MessengerHardenedAccess(context).refresh(user)
        assertTrue(status.state == "active" && status.complimentary)
        val earlier = fixture.challengeIds()
        val settings = EmergencyAccountSettings(application, user)
        val challenge = settings.requestCode(OWNER_EMAIL, NORMAL_PIN, disable = false)
        settings.arm(challenge, fixture.nextCode(earlier), NORMAL_PIN, EMERGENCY_PIN, EMERGENCY_PIN)
        assertTrue(MessengerAppLockStore(context).emergencyEnabled)
        assertEquals(ErasurePhase.Armed, MessengerErasure(context).phase())
        MessengerRelayStore(application).apply { enable(); assertTrue(configured()) }
        application.alertPreferences.setEnabled(true)
    }

    @Test fun offlineEmergencyDataCannotBeRestored() {
        check(runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", 8008), 500) } }.isFailure)
        assertEquals(ErasurePhase.PendingServer, MessengerErasure(context).phase())
        val sessions = MessengerSessionStore(context, "default")
        assertFalse(sessions.exists())
        assertFalse(File(context.noBackupFilesDir, "messenger/default").exists())
        assertFalse(MessengerRelayStore(context).configured())
        assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            .containsAlias("com.vellivex.messenger.session.default"))
        val freshLock = MessengerAppLockStore(context)
        assertFalse(freshLock.enabled)
        assertFalse(freshLock.verify(NORMAL_PIN))
        assertFalse(MessengerAlertPreferences(context).enabled.value)
        assertTrue(context.getSystemService(NotificationManager::class.java).activeNotifications.none {
            it.id == MessengerBackgroundSyncService.INCOMING_MESSAGE_NOTIFICATION_ID ||
                it.id == MessengerBackgroundSyncService.SYNC_STATUS_NOTIFICATION_ID
        })
        assertNull(application.repository.state.value.userId)
        assertTrue(application.repository.state.value.messages.isEmpty())
        val fresh = MatrixRepository(context, "default")
        runBlocking { try { assertFalse(fresh.restore()) } finally { fresh.close() } }
        val launcher = Intent.makeMainActivity(ComponentName(context, MainActivity::class.java))
            .putExtra("fixture_private_content", "synthetic")
        ActivityScenario.launch<MainActivity>(launcher).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(Intent.ACTION_MAIN, activity.intent.action)
                assertTrue(activity.intent.hasCategory(Intent.CATEGORY_LAUNCHER))
                assertFalse(activity.intent.hasExtra("fixture_private_content"))
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals(Intent.ACTION_MAIN, activity.intent.action)
                assertEquals(ErasurePhase.PendingServer, MessengerErasure(activity).phase())
            }
        }
    }

    private companion object {
        const val OWNER_EMAIL = "erase-owner@example.test"
        const val NORMAL_PIN = "418652"
        const val EMERGENCY_PIN = "635271"
    }
}
