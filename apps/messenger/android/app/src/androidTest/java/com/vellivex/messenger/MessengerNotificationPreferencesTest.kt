package com.vellivex.messenger

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test fun androidRestartReceiverHandlesBootAndAppReplacementPrivately() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            val receiver = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
                .map { it.activityInfo }.single { it.name == MessengerAlertsRestartReceiver::class.java.name }
            assertFalse(receiver.exported)
            assertTrue(receiver.enabled)
        }
    }

    @SdkSuppress(minSdkVersion = 33)
    @Test fun lockedCallActionsArePrivateAndAnExternalIntentCannotAnswer() {
        val invite = newMessengerCallInvite(room, "@bob:example.test", account, video = true)
        try {
            val notification = MessengerCallNotifications.notification(context, invite)
            assertEquals(Notification.CATEGORY_CALL, notification.category)
            assertEquals(MessengerCallNotifications.CHANNEL, notification.channelId)
            assertTrue(notification.flags and Notification.FLAG_LOCAL_ONLY != 0)
            assertTrue(notification.flags and Notification.FLAG_INSISTENT != 0)
            assertNotNull(notification.contentIntent)
            assertTrue(notification.contentIntent.isImmutable)
            assertEquals(MessengerCallNotifications.canPresentFullScreen(context), notification.fullScreenIntent != null)
            if (notification.fullScreenIntent != null) assertEquals(notification.contentIntent, notification.fullScreenIntent)
            assertFalse(context.packageManager.getActivityInfo(ComponentName(context, MessengerRingingActivity::class.java), 0).exported)
            assertEquals("Vellivex caller", notification.extras.getParcelable(Notification.EXTRA_CALL_PERSON, Person::class.java)?.name)
            for (key in listOf(Notification.EXTRA_ANSWER_INTENT, Notification.EXTRA_DECLINE_INTENT)) {
                val action = notification.extras.getParcelable(key, PendingIntent::class.java)
                assertNotNull(action)
                assertTrue(requireNotNull(action).isImmutable)
            }
            val forged = Intent(context, MainActivity::class.java).setAction("com.vellivex.messenger.action.ANSWER_CALL")
                .putExtra("vellivex_call_action_ticket", invite.callId)
            assertNull(MessengerCallNotifications.answerRequest(forged))
            assertNull(MessengerCallNotifications.answerRequest(Intent(Intent.ACTION_VIEW)))
        } finally { MessengerCallNotifications.invalidate() }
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
