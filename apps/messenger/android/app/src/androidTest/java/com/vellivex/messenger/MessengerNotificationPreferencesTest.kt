package com.vellivex.messenger

import android.app.Notification
import android.content.Context
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MessengerNotificationPreferencesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val namespace = "alerts-${UUID.randomUUID()}"
    private val raw = context.getSharedPreferences("message_alert_settings_$namespace", Context.MODE_PRIVATE)
    private val account = "@alice:example.test"
    private val room = "!fictional:example.test"
    private fun reopenPrefs() = MessengerAlertPreferences(context, namespace)

    @After fun removeTestSettings() {
        assertTrue(reopenPrefs().clearForEmergency())
    }

    @Test fun upgradeKeepsOptInAndPreviewsRequireSeparateConsentAndAnUnlockedApp() {
        assertTrue(raw.edit().putBoolean("enabled", true).commit())
        val prefs = reopenPrefs()
        assertTrue(prefs.enabled.value)
        assertNull(prefs.previewForVerifiedText("fictional details", false))
        assertTrue(prefs.setPreviews(true))
        val reopened = reopenPrefs()
        assertNull(reopened.previewForVerifiedText("fictional details", true))
        assertEquals("one two three", reopened.previewForVerifiedText("  one\r\ntwo\u202Ethree ", false))
        assertNull(reopened.previewForVerifiedText("\r\n  \u202E", false))
        assertEquals("a".repeat(140), reopened.previewForVerifiedText("a".repeat(170), false))
        assertEquals("a".repeat(139), reopened.previewForVerifiedText("a".repeat(139) + "\uD83D\uDE0A", false))
        assertTrue(reopened.setPreviews(false))
        assertNull(reopenPrefs().previewForVerifiedText("fictional details", false))
    }

    @Test fun mutesArePrivateScopedAndClearedWhenSessionEnds() {
        assertTrue(reopenPrefs().setMuted(account, room, true))
        val reopened = reopenPrefs()
        assertTrue(reopened.isMuted(account, room))
        assertFalse(reopened.isMuted("@other:example.test", room))
        assertFalse(reopened.isMuted(account, "!other:example.test"))
        assertFalse(raw.all.toString().contains(account))
        assertFalse(raw.all.toString().contains(room))
        assertTrue(reopened.setMuted(account, room, false))
        assertFalse(reopenPrefs().isMuted(account, room))
        assertTrue(reopened.setMuted(account, room, true))
        reopened.setEnabled(true)
        assertTrue(reopened.setPreviews(true))
        assertTrue(reopened.clearForSignOut())
        assertTrue(raw.all.isEmpty())
        assertFalse(reopenPrefs().isMuted(account, room))
        assertFalse(reopenPrefs().enabled.value)
        assertFalse(reopenPrefs().previews)
    }

    @Test fun missingMuteKeyFailsQuietlyUntilEmergencyCleanup() {
        val prefs = reopenPrefs()
        assertTrue(prefs.setMuted(account, room, true))
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry("com.vellivex.messenger.muted.$namespace")
        }
        assertTrue(prefs.isMuted(account, room))
        assertTrue(prefs.isMuted(account, "!other:example.test"))
        assertFalse(prefs.setMuted(account, room, false))
        assertTrue(prefs.clearForEmergency())
        assertTrue(raw.all.isEmpty())
        assertFalse(prefs.isMuted(account, room))
    }

    @Test fun incomingCallTicketsAreSingleUseAndBoundToTheVerifiedAccountAndRoom() {
        val prefs = reopenPrefs()
        val expiresAt = System.currentTimeMillis() + CALL_INVITE_LIFETIME
        val target = MessengerRoom(room, "Fixture", "@bob:example.test", MessengerMembership.Joined, true, true)
        prefs.setEnabled(true)
        assertNull(prefs.issueCallTicket(account, room, expiresAt))
        assertTrue(prefs.setCallAlerts(true))
        assertNull(prefs.issueCallTicket(account, room, 1L))
        val first = requireNotNull(prefs.issueCallTicket(account, room, expiresAt))
        val second = requireNotNull(prefs.issueCallTicket(account, room, expiresAt))
        assertNull(prefs.resolveCallTicket(first, account, listOf(target)))
        assertNull(prefs.resolveCallTicket(second, "@other:example.test", listOf(target)))
        assertNull(prefs.resolveCallTicket(second, account, listOf(target.copy(peerVerified = false))))
        assertNull(prefs.resolveCallTicket(second, account, listOf(target.copy(encrypted = false))))
        assertNull(prefs.resolveCallTicket(second, account, listOf(target.copy(membership = MessengerMembership.Invited))))
        assertEquals(room, reopenPrefs().resolveCallTicket(second, account, listOf(target)))
        assertFalse(raw.all.toString().contains(account))
        assertFalse(raw.all.toString().contains(room))
        prefs.clearCallAlert(first)
        assertTrue(prefs.acceptsCallTicket(second))
        assertTrue(prefs.setMuted(account, room, true))
        assertFalse(prefs.acceptsCallTicket(second))
        assertNull(prefs.issueCallTicket(account, room, expiresAt))
        assertTrue(prefs.setMuted(account, room, false))
        val third = requireNotNull(prefs.issueCallTicket(account, room, expiresAt))
        prefs.silenceCall(account, "!other:example.test", expiresAt)
        assertTrue(prefs.acceptsCallTicket(third))
        prefs.silenceCall(account, room, expiresAt)
        assertFalse(prefs.acceptsCallTicket(third))
        val expired = requireNotNull(prefs.issueCallTicket(account, room, expiresAt))
        assertTrue(raw.edit().putLong("call_expires", System.currentTimeMillis() - 1).commit())
        assertFalse(prefs.acceptsCallTicket(expired))
        val stopped = requireNotNull(prefs.issueCallTicket(account, room, expiresAt))
        prefs.setEnabled(false)
        assertFalse(prefs.acceptsCallTicket(stopped))
    }

    @Test fun androidCallAlertsContainOnlyGenericTextAndExpireWithTheInvitation() {
        val call = MessengerBackgroundSyncService.incomingCallNotification(context, UUID.randomUUID().toString(),
            System.currentTimeMillis() + 30_000L)
        assertEquals(Notification.CATEGORY_CALL, call.category)
        assertEquals(Notification.VISIBILITY_PRIVATE, call.visibility)
        assertTrue(call.flags and Notification.FLAG_LOCAL_ONLY != 0)
        assertTrue(call.timeoutAfter in 1L..30_000L)
        for (variant in listOf(call, requireNotNull(call.publicVersion))) {
            assertEquals("Incoming Vellivex call", variant.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertFalse(variant.extras.containsKey(Notification.EXTRA_PEOPLE_LIST))
        }
        assertNull(call.fullScreenIntent)
        assertTrue(call.actions.isNullOrEmpty())
    }

    @Test fun androidRestartReceiverHandlesBootAndAppReplacementPrivately() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            val receiver = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
                .map { it.activityInfo }.single { it.name == MessengerAlertsRestartReceiver::class.java.name }
            assertFalse(receiver.exported)
            assertTrue(receiver.enabled)
        }
    }

    @Test fun androidReceivesOnlyGenericLockScreenContentForOptedInAndDefaultAlerts() {
        val snippet = "Fictional preview"
        val optedIn = MessengerBackgroundSyncService.incomingNotification(context, snippet)
        assertEquals(Notification.VISIBILITY_SECRET, optedIn.visibility)
        assertTrue(optedIn.flags and Notification.FLAG_LOCAL_ONLY != 0)
        assertEquals(snippet, optedIn.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        val generic = MessengerBackgroundSyncService.incomingNotification(context, null, quietUpdate = true)
        assertEquals(Notification.VISIBILITY_PRIVATE, generic.visibility)
        assertTrue(generic.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        for (notification in listOf(optedIn.publicVersion, generic, generic.publicVersion)) {
            assertEquals("New Vellivex message", notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertEquals("Open Vellivex to view it.", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertFalse(notification.extras.containsKey(Notification.EXTRA_MESSAGES))
        }
    }
}
