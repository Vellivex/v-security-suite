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
import org.junit.Assert.assertNotEquals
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

    @Test fun strictVerificationSurvivesRestartFailsClosedAndEndsOnSignOut() {
        assertFalse(reopenPrefs().verifiedOnly)
        assertTrue(reopenPrefs().setVerifiedOnly(true))
        assertTrue(reopenPrefs().verifiedOnly)
        assertTrue(raw.edit().putString("require_verified_contacts", "invalid").commit())
        assertTrue(reopenPrefs().verifiedOnly)
        assertTrue(reopenPrefs().setVerifiedOnly(false))
        assertFalse(reopenPrefs().verifiedOnly)
        assertTrue(reopenPrefs().setVerifiedOnly(true))
        assertTrue(reopenPrefs().clearForSignOut())
        assertFalse(reopenPrefs().verifiedOnly)
    }

    @Test fun timedMuteSurvivesRestartAndStaysLocalUntilItsDeadline() {
        var now = 1_800_000_000_000L
        fun fresh() = MessengerAlertPreferences(context, namespace) { now }
        assertTrue(fresh().updateMute(account, room, true, MutePeriod.Hour))
        now += 3_599_999L
        assertTrue(fresh().isMuted(account, room))
        assertFalse(fresh().isMuted("@other:example.test", room))
        assertFalse(fresh().isMuted(account, "!other:example.test"))
        assertFalse(raw.all.toString().contains(account) || raw.all.toString().contains(room))
        now++
        assertFalse(fresh().isMuted(account, room))
        assertTrue(fresh().updateMute(account, room, true, MutePeriod.Week))
        assertTrue(fresh().setMuted(account, room, true))
        now += 605_000_000L
        assertEquals(ChatSilence.Permanent, fresh().silence(account, room))
        assertTrue(fresh().updateMute(account, room, true, MutePeriod.Day))
        assertFalse(fresh().updateMute(account, room, false, null) { false })
        assertTrue(fresh().isMuted(account, room))
        assertTrue(fresh().setMuted(account, room, false))
        assertFalse(fresh().isMuted(account, room))
        assertFalse(raw.all.keys.any { it.startsWith("mute_end_") })
        assertTrue(fresh().updateMute(account, room, true, MutePeriod.Day))
        assertTrue(fresh().clearForSignOut())
        assertTrue(raw.all.isEmpty())
        assertTrue(fresh().updateMute(account, room, true, MutePeriod.Day))
        assertTrue(fresh().clearForEmergency())
        assertTrue(raw.all.isEmpty())
    }

    @After fun removeTestSettings() {
        assertTrue(reopenPrefs().clearForEmergency())
    }

    @Test fun chatPrivacyDefaultsOffAndSurvivesOnlyForThisAccountAndRoomUntilCleanup() {
        val preferences = reopenPrefs()
        assertEquals(ChatSharing(), preferences.chatSharing(account, room))
        assertTrue(preferences.setChatSharing(account, room, ChatSharing(read = true)))
        assertEquals(ChatSharing(read = true), reopenPrefs().chatSharing(account, room))
        assertEquals(ChatSharing(), preferences.chatSharing("@other:example.test", room))
        assertEquals(ChatSharing(), preferences.chatSharing(account, "!other:example.test"))
        assertFalse(raw.all.keys.any { it.contains(account) || it.contains(room) })
        assertTrue(preferences.setChatSharing(account, room, ChatSharing(typing = true)))
        assertEquals(ChatSharing(typing = true), preferences.chatSharing(account, room))
        assertTrue(preferences.clearForSignOut())
        assertEquals(ChatSharing(), preferences.chatSharing(account, room))
        assertTrue(preferences.setChatSharing(account, room, ChatSharing(true, true)))
        assertTrue(preferences.clearForEmergency())
        assertEquals(ChatSharing(), preferences.chatSharing(account, room))
    }

    @Test fun deliveryOptInIsRoomScopedAndDoesNotEnableReadReceipts() {
        val prefs = reopenPrefs()
        assertEquals(0L, prefs.deliverySince(account, room))
        val sharing = ChatSharing(delivery = true)
        assertTrue(prefs.setChatSharing(account, room, sharing))
        val since = prefs.deliverySince(account, room)
        assertTrue(since > 0)
        assertEquals(sharing, reopenPrefs().chatSharing(account, room))
        assertEquals(0L, prefs.deliverySince("@other:example.test", room))
        assertEquals(0L, prefs.deliverySince(account, "!other:example.test"))
        assertFalse(raw.all.keys.any { it.contains(account) || it.contains(room) })
        assertTrue(prefs.setChatSharing(account, room, sharing.copy(typing = true)))
        assertEquals(since, prefs.deliverySince(account, room))
        assertTrue(prefs.setChatSharing(account, room, ChatSharing()))
        assertEquals(0L, prefs.deliverySince(account, room))
        assertTrue(prefs.setChatSharing(account, room, sharing))
        assertTrue(prefs.clearForSignOut())
        assertEquals(0L, prefs.deliverySince(account, room))
        assertTrue(prefs.setChatSharing(account, room, sharing))
        assertTrue(prefs.clearForEmergency())
        assertEquals(0L, prefs.deliverySince(account, room))
    }

    @Test fun onlyNewDeliveryConsentAdvancesPastTheNewestVisibleEvent() {
        var now = 12_000L
        val prefs = MessengerAlertPreferences(context, namespace) { now }
        val direct = ChatSharing(delivery = true)
        assertTrue(prefs.setChatSharing(account, room, direct, newestSeen = 12_500L))
        assertEquals(12_501L, prefs.deliverySince(account, room))
        assertEquals(0L, prefs.deliverySince(account, room, attachment = true))
        now = 13_000L
        val both = direct.copy(attachmentDelivery = true, typing = true)
        assertTrue(prefs.setChatSharing(account, room, both, newestSeen = 13_500L))
        assertEquals(12_501L, prefs.deliverySince(account, room))
        assertEquals(13_501L, prefs.deliverySince(account, room, attachment = true))
        val first = GroupDeliveryAudience(room, listOf(account to "\$join", "@bob:example.test" to "\$bob"))
        val next = GroupDeliveryAudience(room, listOf(account to "\$join", "@bob:example.test" to "\$again"))
        val group = ChatSharing(groupDelivery = true, groupAttachmentDelivery = true)
        assertTrue(prefs.setChatSharing(account, room, group, first, newestSeen = 14_000L))
        assertTrue(prefs.setChatSharing(account, room, group.copy(read = true), first, newestSeen = 14_500L))
        for (file in listOf(false, true)) assertEquals(14_001L, prefs.deliverySince(account, room, file, first))
        assertFalse(prefs.setChatSharing(account, room, group, next, newestSeen = Long.MAX_VALUE))
        for (file in listOf(false, true)) assertEquals(0L, prefs.deliverySince(account, room, file, next))
        assertTrue(prefs.setChatSharing(account, room, group, next, newestSeen = 15_000L))
        for (file in listOf(false, true)) {
            assertEquals(0L, prefs.deliverySince(account, room, file, first))
            assertEquals(15_001L, reopenPrefs().deliverySince(account, room, file, next))
        }
        now = 0L
        assertTrue(prefs.setChatSharing(account, room, ChatSharing(), newestSeen = Long.MAX_VALUE))
        assertFalse(prefs.setChatSharing(account, room, direct))
        assertEquals(ChatSharing(), reopenPrefs().chatSharing(account, room, next))
    }

    @Test fun groupDeliveryDoesNotInheritOldSettingsOrConsentForAnotherRoster() {
        val prefs = reopenPrefs()
        val peer = "@bob:example.test"
        val first = GroupDeliveryAudience(room, listOf(account to "\$alice-joined", peer to "\$bob-joined"))
        val changed = GroupDeliveryAudience(room, listOf(account to "\$alice-joined", peer to "\$rejoined"))
        assertTrue(prefs.setChatSharing(account, room, ChatSharing(delivery = true, attachmentDelivery = true)))
        assertEquals(ChatSharing(), prefs.chatSharing(account, room, first))
        assertEquals(0L, prefs.deliverySince(account, room, group = first))
        val group = ChatSharing(groupDelivery = true)
        assertFalse(prefs.setChatSharing(account, room, group))
        assertFalse(prefs.setChatSharing(peer, "!wrong:example.test", group, first))
        assertTrue(prefs.setChatSharing(account, room, group, first))
        assertEquals(group, reopenPrefs().chatSharing(account, room, first))
        val since = prefs.deliverySince(account, room, group = first)
        assertTrue(since > 0L)
        assertEquals(0L, prefs.deliverySince(account, room))
        assertEquals(0L, prefs.deliverySince(account, room, attachment = true, group = first))
        assertEquals(0L, prefs.deliverySince(peer, room, group = first))
        assertEquals(0L, prefs.deliverySince(account, room, group = changed))
        assertEquals(ChatSharing(), prefs.chatSharing(account, room, changed))
        assertTrue(prefs.setChatSharing(account, room, group.copy(groupAttachmentDelivery = true), first))
        assertEquals(since, prefs.deliverySince(account, room, group = first))
        assertTrue(prefs.deliverySince(account, room, attachment = true, group = first) > 0L)
        assertTrue(prefs.setChatSharing(account, room, ChatSharing(groupAttachmentDelivery = true), changed))
        assertEquals(0L, prefs.deliverySince(account, room, attachment = true, group = first))
        assertEquals(0L, prefs.deliverySince(account, room, group = changed))
        for (id in listOf(account, peer, room, "\$rejoined", "\$bob-joined")) assertFalse(raw.all.toString().contains(id))
        assertTrue(prefs.setChatSharing(account, room, ChatSharing()))
        assertEquals(0L, prefs.deliverySince(account, room, attachment = true, group = changed))
        assertTrue(prefs.setChatSharing(account, room, group, changed))
        assertTrue(prefs.clearForEmergency())
        assertEquals(ChatSharing(), reopenPrefs().chatSharing(account, room, changed))
    }

    @Test fun upgradeKeepsOptInAndPreviewsRequireSeparateConsentAndAnUnlockedApp() {
        assertTrue(raw.edit().putBoolean("enabled", true).commit())
        val prefs = reopenPrefs()
        assertTrue(prefs.enabled.value)
        assertNull(prefs.previewForVerifiedText(account, room, "fictional details", false))
        assertTrue(prefs.setPreviews(true))
        val reopened = reopenPrefs()
        assertNull(reopened.previewForVerifiedText(account, room, "fictional details", true))
        assertEquals("one two three", reopened.previewForVerifiedText(account, room, "  one\r\ntwo\u202Ethree ", false))
        assertNull(reopened.previewForVerifiedText(account, room, "\r\n  \u202E", false))
        assertEquals("a".repeat(140), reopened.previewForVerifiedText(account, room, "a".repeat(170), false))
        assertEquals("a".repeat(139), reopened.previewForVerifiedText(account, room, "a".repeat(139) + "\uD83D\uDE0A", false))
        assertTrue(reopened.setPreviews(false))
        assertNull(reopenPrefs().previewForVerifiedText(account, room, "fictional details", false))
    }

    @Test fun privateMessageAlertsAreScopedIndependentOfMutesAndSurviveRestart() {
        val prefs = reopenPrefs()
        val other = "!another:example.test"
        val different = "@other:example.test"
        val text = "Sensitive sample"
        assertEquals(ChatAlertDetails.Inherit, prefs.alertDetails(account, room))
        assertFalse(prefs.setDetailsHidden("", room, true))
        assertFalse(prefs.setDetailsHidden(account, "", true))
        var checks = 0
        assertFalse(prefs.setDetailsHidden(account, room, true) { ++checks == 1 })
        assertEquals(ChatAlertDetails.Inherit, prefs.alertDetails(account, room))
        assertTrue(prefs.setDetailsHidden(account, room, true))
        assertTrue(prefs.setPreviews(true))
        assertTrue(prefs.setQuickReplies(true))
        val reopened = reopenPrefs()
        assertFalse(reopened.isMuted(account, room))
        assertEquals(ChatAlertDetails.Hidden, reopened.alertDetails(account, room))
        assertNull(reopened.previewForVerifiedText(account, room, text, false))
        assertFalse(reopened.quickRepliesAllowed(account, room))
        assertEquals(text, reopened.previewForVerifiedText(account, other, text, false))
        assertTrue(reopened.quickRepliesAllowed(account, other))
        assertEquals(ChatAlertDetails.Inherit, reopened.alertDetails(different, room))
        assertTrue(reopened.setDetailsHidden(account, other, true))
        assertTrue(reopened.setMuted(account, room, true))
        assertTrue(reopened.setMuted(account, room, false))
        assertEquals(ChatAlertDetails.Hidden, reopenPrefs().alertDetails(account, room))
        assertFalse(reopened.setDetailsHidden(account, room, false) { false })
        assertFalse(reopened.quickRepliesAllowed(account, room))
        assertTrue(reopened.setDetailsHidden(account, room, false))
        assertEquals(text, reopened.previewForVerifiedText(account, room, text, false))
        assertNull(reopened.previewForVerifiedText(account, room, text, true))
        assertTrue(reopened.quickRepliesAllowed(account, room))
        assertNull(reopened.previewForVerifiedText(account, other, text, false))
        assertTrue(reopened.setPreviews(false))
        assertTrue(reopened.setDetailsHidden(account, other, false))
        assertNull(reopened.previewForVerifiedText(account, other, text, false))
        assertFalse(reopened.quickRepliesAllowed(account, other))
        assertTrue(reopened.setDetailsHidden(account, room, true))
        for (sensitive in listOf(account, room, other, text)) assertFalse(raw.all.toString().contains(sensitive))
        assertTrue(reopened.clearForSignOut())
        assertTrue(raw.all.isEmpty())
        assertEquals(ChatAlertDetails.Inherit, reopenPrefs().alertDetails(account, room))
        assertTrue(reopened.setDetailsHidden(account, room, true))
        assertTrue(reopened.clearForEmergency())
        assertTrue(raw.all.isEmpty())
    }

    @Test fun missingOrChangedPrivacyRecordsStayGenericIncludingAfterKeyLoss() {
        val prefs = reopenPrefs()
        assertTrue(prefs.setPreviews(true))
        assertTrue(prefs.setQuickReplies(true))
        assertTrue(prefs.setDetailsHidden(account, room, true))
        val key = "hidden_message_alerts"
        val proof = "hidden_message_alerts_proof"
        val old = requireNotNull(raw.getStringSet(key, null)).toSet()
        val originalProof = requireNotNull(raw.getString(proof, null))
        fun assertPrivate() {
            val state = reopenPrefs()
            assertEquals(ChatAlertDetails.Unavailable, state.alertDetails(account, room))
            assertNull(state.previewForVerifiedText(account, room, "Sample", false))
            assertFalse(state.quickRepliesAllowed(account, room))
            assertFalse(state.setDetailsHidden(account, room, false))
        }
        assertTrue(raw.edit().remove(proof).commit())
        assertPrivate()
        assertTrue(raw.edit().putString(proof, originalProof).remove(key).commit())
        assertPrivate()
        assertTrue(raw.edit().putStringSet(key, setOf("x".repeat(44))).commit())
        assertPrivate()
        assertTrue(raw.edit().putStringSet(key, old).commit())
        assertEquals(ChatAlertDetails.Hidden, reopenPrefs().alertDetails(account, room))
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry("com.vellivex.messenger.muted.$namespace")
        }
        assertPrivate()
        assertFalse(prefs.setMuted(account, room, true))
        assertPrivate()
        assertTrue(prefs.clearForEmergency())
        assertTrue(raw.all.isEmpty())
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

    @Test fun outgoingTextTimersSurviveReopenAndStayWithTheirAccountAndRoom() {
        val prefs = reopenPrefs()
        val off = ChatTimerChoice(null)
        assertEquals(off, prefs.textTimer(account, room))
        assertNull(prefs.textTimer("", room))
        assertFalse(prefs.setTextTimer(account, "", ChatTimerChoice(ChatExpiry.Hour)))
        for (duration in ChatExpiry.entries) {
            val choice = ChatTimerChoice(duration)
            assertTrue(prefs.setTextTimer(account, room, choice))
            assertEquals(choice, reopenPrefs().textTimer(account, room))
            assertEquals(off, reopenPrefs().textTimer("@other:example.test", room))
            assertEquals(off, reopenPrefs().textTimer(account, "!other:example.test"))
        }
        val other = "!other:example.test"
        assertTrue(prefs.setTextTimer(account, other, ChatTimerChoice(ChatExpiry.Day)))
        assertTrue(prefs.setTextTimer(account, room, off))
        assertEquals(off, reopenPrefs().textTimer(account, room))
        assertEquals(ChatTimerChoice(ChatExpiry.Day), reopenPrefs().textTimer(account, other))
        assertFalse(raw.all.toString().contains(account))
        assertFalse(raw.all.toString().contains(other))
        assertTrue(prefs.clearForSignOut())
        assertEquals(off, reopenPrefs().textTimer(account, other))
    }

    @Test fun accountTimerFollowsTheOwnerAndChatOverridesSurviveAccountChanges() {
        val prefs = reopenPrefs()
        val off = ChatTimerChoice(null)
        val hour = ChatTimerChoice(ChatExpiry.Hour)
        val custom = ChatTimerChoice(requireNotNull(ChatExpiry.fromMillis(93_000L)))
        val other = "!other:example.test"
        assertFalse(prefs.setDefaultTextTimer("", hour))
        assertEquals(PersonalTextTimers(off, null), prefs.textTimers(account, room))
        assertTrue(prefs.setTextTimer(account, other, custom))
        assertTrue(prefs.setDefaultTextTimer(account, hour))
        assertEquals(PersonalTextTimers(hour, custom), reopenPrefs().textTimers(account, other))
        assertEquals(PersonalTextTimers(hour, null), reopenPrefs().textTimers(account, room))
        assertEquals(hour, reopenPrefs().textTimer(account, room))
        assertEquals(off, reopenPrefs().textTimer("@different:example.test", room))
        assertTrue(prefs.setTextTimer(account, room, off))
        assertTrue(prefs.setDefaultTextTimer(account, off))
        assertTrue(prefs.setDefaultTextTimer(account, custom))
        assertEquals(PersonalTextTimers(custom, off), reopenPrefs().textTimers(account, room))
        assertEquals(off, reopenPrefs().textTimer(account, room))
        assertTrue(prefs.setTextTimer(account, room, null))
        assertEquals(custom, reopenPrefs().textTimer(account, room))
        assertFalse(raw.all.toString().contains(account) || raw.all.toString().contains(room))
        assertTrue(prefs.clearForSignOut())
        assertEquals(PersonalTextTimers(off, null), reopenPrefs().textTimers(account, other))
        assertEquals(off, reopenPrefs().textTimer(account, room))
    }

    @Test fun accountTimerDoesNotFallBackToOffOnMalformedDurationOrMissingProof() {
        val prefs = reopenPrefs()
        val hour = ChatTimerChoice(ChatExpiry.Hour)
        assertTrue(prefs.setDefaultTextTimer(account, hour))
        val key = raw.all.keys.single { it.startsWith("default_duration_") }
        for (broken in listOf(1001L, 0L, -1L)) {
            assertTrue(raw.edit().putLong(key, broken).commit())
            assertNull(prefs.textTimer(account, room))
            assertFalse(prefs.setTextTimer(account, room, ChatTimerChoice(null)))
        }
        assertTrue(raw.edit().putLong(key, ChatExpiry.Hour.millis).remove("timer_key").commit())
        assertNull(reopenPrefs().textTimer(account, room))
        assertFalse(prefs.setDefaultTextTimer(account, ChatTimerChoice(null)))
        assertTrue(prefs.clearForEmergency())
        assertEquals(ChatTimerChoice(null), reopenPrefs().textTimer(account, room))
    }

    @Test fun lostTimerKeyNeverSilentlySelectsUntimedText() {
        val prefs = reopenPrefs()
        assertTrue(prefs.setTextTimer(account, room, ChatTimerChoice(ChatExpiry.Hour)))
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry("com.vellivex.messenger.muted.$namespace")
        }
        assertNull(prefs.textTimer(account, room))
        assertFalse(prefs.setTextTimer(account, room, ChatTimerChoice(null)))
        assertTrue(prefs.clearForEmergency())
        assertEquals(ChatTimerChoice(null), prefs.textTimer(account, room))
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
            // This is the raw notification before Android checks the full-screen permission.
            assertEquals(notification.contentIntent, notification.fullScreenIntent)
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

    @SdkSuppress(minSdkVersion = 33)
    @Test fun groupCallRefreshPreservesHandlesOnlyForTheSameCurrentInvitationAndRecipient() {
        val caller = "@bob:example.test"
        val other = "@carol:example.test"
        val members = listOf(account, caller, other).mapIndexed { index, user ->
            MessengerGroupCallMember(user, "\$membership-$index")
        }
        val binding = MessengerGroupCallBinding(room, "epoch-1", members)
        val call = MessengerGroupCall.new(MessengerGroupCall.newId(), binding, caller, video = false)
        fun handles(invite: MessengerGroupCall, self: String = account): List<PendingIntent> {
            val notification = MessengerGroupCallNotifications.notification(context, invite, self)
            val actions = listOf(Notification.EXTRA_ANSWER_INTENT, Notification.EXTRA_DECLINE_INTENT).map {
                requireNotNull(notification.extras.getParcelable(it, PendingIntent::class.java))
            }
            assertTrue(notification.flags and Notification.FLAG_LOCAL_ONLY != 0)
            return (listOf(requireNotNull(notification.contentIntent)) + actions).onEach { assertTrue(it.isImmutable) }
        }
        fun replaced(old: List<PendingIntent>, next: List<PendingIntent>) {
            for (index in old.indices) assertNotEquals("An earlier group call action remained live", old[index], next[index])
        }
        try {
            val first = handles(call)
            MessengerGroupCallNotifications.retainOnly(call, account)
            assertEquals(first, handles(call.copy(binding = binding.copy(members = members.toList()))))
            val swapped = handles(call, other)
            replaced(first, swapped)
            val returned = handles(call)
            replaced(swapped, returned)
            val rejoined = members.toMutableList().apply { this[2] = this[2].copy(membershipEvent = "\$rejoined") }
            for (changed in listOf(
                call.copy(id = MessengerGroupCall.newId()),
                call.copy(binding = binding.copy(epoch = "epoch-2")),
                call.copy(binding = binding.copy(members = rejoined)),
                call.copy(caller = other), call.copy(video = true), call.copy(expiresAt = call.expiresAt - 1L),
            )) {
                val original = handles(call)
                replaced(original, handles(changed))
            }
            val previous = handles(call)
            MessengerGroupCallNotifications.retainOnly(call, other)
            val renewed = handles(call)
            replaced(previous, renewed)
            MessengerGroupCallNotifications.retainOnly(call.copy(binding = binding.copy(members = rejoined)), account)
            val afterRejoin = handles(call)
            replaced(renewed, afterRejoin)
            MessengerGroupCallNotifications.invalidate()
            replaced(afterRejoin, handles(call))
            val expired = call.copy(expiresAt = System.currentTimeMillis() - 1L)
            replaced(handles(expired), handles(expired))
            replaced(handles(call, caller), handles(call, caller))
            val outsider = "@outsider:example.test"
            replaced(handles(call, outsider), handles(call, outsider))
        } finally {
            MessengerGroupCallNotifications.invalidate()
        }
    }

    @Test fun quickRepliesRequireSeparatePreviewConsentAndClearAtSignOut() {
        val prefs = reopenPrefs()
        assertFalse(prefs.quickReplies)
        assertFalse(prefs.setQuickReplies(true))
        assertTrue(prefs.setPreviews(true))
        assertFalse(prefs.quickReplies)
        assertTrue(prefs.setQuickReplies(true))
        assertTrue(reopenPrefs().quickReplies)
        assertTrue(prefs.setPreviews(false))
        assertFalse(reopenPrefs().quickReplies)
        assertTrue(prefs.setPreviews(true))
        assertFalse(reopenPrefs().quickReplies)
        assertTrue(prefs.setQuickReplies(true))
        assertTrue(prefs.clearForSignOut())
        assertFalse(reopenPrefs().quickReplies)
    }

    @Test @SdkSuppress(minSdkVersion = 31)
    fun androidQuickReplyIsAOneOffLocalActionOnThePrivatePreviewOnly() {
        val peer = "@bob:example.test"
        val contact = MessengerRoom(room, "Bob", peer, MessengerMembership.Joined, true, true,
            contactKeyRevision = ContactKeyRevision("identity"))
        val target = requireNotNull(QuickReplyTarget.from(account, contact, peer, "\$event", System.currentTimeMillis()))
        val text = "Synthetic message"
        fun card() = MessengerBackgroundSyncService.incomingNotification(context, text, reply = target)
        try {
            val preview = card()
            assertEquals(Notification.VISIBILITY_SECRET, preview.visibility)
            assertTrue(preview.flags and Notification.FLAG_LOCAL_ONLY != 0)
            assertTrue(preview.timeoutAfter in 1L..QUICK_REPLY_LIFETIME)
            assertEquals("Bob", preview.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            val action = requireNotNull(preview.actions.single())
            val result = action.remoteInputs.single()
            assertTrue(action.isAuthenticationRequired)
            assertFalse(action.allowGeneratedReplies)
            assertTrue(action.actionIntent.isBroadcast)
            assertFalse(action.actionIntent.isImmutable)
            assertEquals(context.packageName, action.actionIntent.creatorPackage)
            assertTrue(result.allowFreeFormInput)
            assertFalse(result.resultKey.contains(room) || result.resultKey.contains(peer))
            val next = card().actions.single()
            assertNotEquals(action.actionIntent, next.actionIntent)
            assertNotEquals(result.resultKey, next.remoteInputs.single().resultKey)
            for (safe in listOf(preview.publicVersion,
                MessengerBackgroundSyncService.incomingNotification(context, null, reply = target),
                MessengerBackgroundSyncService.incomingNotification(context, null, quietUpdate = true))) {
                assertTrue(safe.actions.isNullOrEmpty())
                assertFalse(safe.extras.toString().contains(text))
                assertFalse(safe.extras.toString().contains("Bob"))
            }
            assertFalse(context.packageManager.getReceiverInfo(ComponentName(context,
                MessengerQuickReplyReceiver::class.java), 0).exported)
        } finally {
            MessengerQuickReply.invalidate()
        }
    }

    @Test @SdkSuppress(minSdkVersion = 26)
    fun timedNotificationsAreGenericLocalOnlyAndRespectTheirDeadline() {
        val snippet = "File name and caption"
        for (timeout in listOf(5_000L, 0L)) {
            val card = MessengerBackgroundSyncService.incomingNotification(context, snippet, timedFor = timeout)
            assertEquals(timeout, card.timeoutAfter)
            assertEquals(Notification.VISIBILITY_PRIVATE, card.visibility)
            assertTrue(card.flags and Notification.FLAG_LOCAL_ONLY != 0)
            assertTrue(card.actions.isNullOrEmpty())
            assertFalse(card.extras.toString().contains(snippet))
            assertFalse(card.publicVersion.extras.toString().contains(snippet))
        }
    }

    @Test fun androidReceivesOnlyGenericLockScreenContentForOptedInAndDefaultAlerts() {
        val snippet = "Fictional preview"
        val optedIn = MessengerBackgroundSyncService.incomingNotification(context, snippet)
        assertEquals(Notification.VISIBILITY_SECRET, optedIn.visibility)
        assertEquals(QUICK_REPLY_LIFETIME, optedIn.timeoutAfter)
        assertTrue(optedIn.flags and Notification.FLAG_LOCAL_ONLY != 0)
        assertEquals(snippet, optedIn.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        val generic = MessengerBackgroundSyncService.incomingNotification(context, null, quietUpdate = true)
        assertEquals(Notification.VISIBILITY_PRIVATE, generic.visibility)
        assertTrue(generic.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        for (notification in listOf(optedIn.publicVersion, generic, generic.publicVersion)) {
            assertTrue(notification.flags and Notification.FLAG_LOCAL_ONLY != 0)
            assertEquals("New Vellivex message", notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertEquals("Open Vellivex to view it.", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertFalse(notification.extras.containsKey(Notification.EXTRA_MESSAGES))
        }
    }

    @Test fun anOlderEventCannotGetAFreshPreviewOrReplyWindow() {
        val stale = MessengerBackgroundSyncService.incomingNotification(context, "Stale synthetic text",
            sentAt = System.currentTimeMillis() - QUICK_REPLY_LIFETIME)
        assertEquals(Notification.VISIBILITY_PRIVATE, stale.visibility)
        assertTrue(stale.actions.isNullOrEmpty())
        assertEquals("Open Vellivex to view it.", stale.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(0L, stale.timeoutAfter)
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun lifeRemindersDoNotInviteAndroidActionsOrDeviceBridging() {
        val notice = Notification.Builder(context, "test").privateLifeAlert().build()
        assertEquals(Notification.VISIBILITY_SECRET, notice.visibility)
        assertTrue(notice.flags and Notification.FLAG_LOCAL_ONLY != 0)
        assertFalse(notice.allowSystemGeneratedContextualActions)
        assertTrue(notice.actions.isNullOrEmpty())
    }

    @Test fun olderTextConsentNeverOptsInAttachmentsAndSignOutClearsBoth() {
        val prefs = reopenPrefs()
        val other = "!elsewhere:example.test"
        assertTrue(prefs.setChatSharing(account, room, ChatSharing(delivery = true)))
        assertEquals(0L, prefs.deliverySince(account, room, attachment = true))
        val filesOnly = ChatSharing(attachmentDelivery = true)
        assertTrue(prefs.setChatSharing(account, other, filesOnly))
        val since = prefs.deliverySince(account, other, attachment = true)
        assertTrue(since > 0L)
        assertEquals(filesOnly, reopenPrefs().chatSharing(account, other))
        assertEquals(0L, prefs.deliverySince(account, other))
        assertEquals(0L, prefs.deliverySince("@someone:example.test", other, attachment = true))
        assertFalse(raw.all.keys.any { it.contains(account) || it.contains(other) })
        assertTrue(prefs.setChatSharing(account, other, filesOnly.copy(read = true)))
        assertEquals(since, prefs.deliverySince(account, other, attachment = true))
        assertTrue(prefs.setChatSharing(account, other, ChatSharing()))
        assertEquals(0L, prefs.deliverySince(account, other, attachment = true))
        assertTrue(prefs.setChatSharing(account, other, filesOnly))
        assertTrue(prefs.clearForSignOut())
        assertEquals(0L, prefs.deliverySince(account, other, attachment = true))
        assertTrue(prefs.setChatSharing(account, other, filesOnly))
        assertTrue(prefs.clearForEmergency())
        assertEquals(0L, prefs.deliverySince(account, other, attachment = true))
    }
}
