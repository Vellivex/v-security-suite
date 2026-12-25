package com.vellivex.messenger

import android.app.NotificationManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

internal enum class MutePeriod(val label: String, private val hours: Long) {
    Hour("1 hour", 1), EightHours("8 hours", 8), Day("24 hours", 24), Week("7 days", 168);

    fun deadline(now: Long): Long {
        require(now > 0L)
        return Math.addExact(now, hours * 3_600_000L)
    }
}

internal sealed interface ChatSilence {
    data object Off : ChatSilence
    data object Permanent : ChatSilence
    data class Until(val end: Long) : ChatSilence
    data object Unavailable : ChatSilence

    companion object {
        fun read(inMutedSet: Boolean, end: Long?, now: Long): ChatSilence = when {
            !inMutedSet -> Off
            end == null -> Permanent // Previously saved switches have no expiry.
            end <= 0 || now <= 0 -> Unavailable
            now >= end -> Off
            else -> Until(end)
        }
    }
}

// A conversation can restrict the device's settings, never grant extra access.
internal enum class ChatAlertDetails {
    Inherit, Hidden, Unavailable;

    fun allowPreview(enabled: Boolean, appLocked: Boolean) = this == Inherit && enabled && !appLocked
}

private const val HIDDEN_CHATS = "hidden_message_alerts"
private const val HIDDEN_PROOF = "hidden_message_alerts_proof"

internal class MessengerAlertPreferences(context: Context, namespace: String = "primary",
    private val clock: () -> Long = System::currentTimeMillis) {
    init { require(namespace.matches(Regex("[A-Za-z0-9_-]{1,48}"))) }
    private val app = context.applicationContext
    private val store = app.getSharedPreferences(if (namespace == "primary") "message_alert_settings"
        else "message_alert_settings_$namespace", Context.MODE_PRIVATE)
    private val alias = "com.vellivex.messenger.muted.$namespace"
    private val primary = namespace == "primary"
    private val requested = MutableStateFlow(store.getBoolean("enabled", false))
    private val changes = MutableStateFlow(0L)
    val enabled = requested.asStateFlow()
    val revision = changes.asStateFlow()
    // This device preference is cleared on sign-out. A failed commit can still
    // mutate the process copy. Keep requiring verification until explicitly saved.
    @Volatile private var verificationWriteFailed = false
    val verifiedOnly: Boolean get() = maximum || verificationWriteFailed || try {
        store.getBoolean("require_verified_contacts", BuildConfig.APPLICATION_ID == "com.vellivex.messenger")
    } catch (_: Exception) { true }

    @Synchronized fun setVerifiedOnly(value: Boolean): Boolean {
        if (!value && maximum) return false
        verificationWriteFailed = try {
            !store.edit().putBoolean("require_verified_contacts", value).commit()
        } catch (_: Exception) { true }
        changes.value++
        return !verificationWriteFailed
    }

    // A daily check is a separate opt-in, reset with all other preferences on sign-out.
    val checkUpdates: Boolean get() = try { store.getBoolean("daily_updates", false) } catch (_: Exception) { false }
    @Synchronized fun setCheckUpdates(value: Boolean): Boolean {
        val saved = try {
            store.edit().putBoolean("daily_updates", value).apply {
                if (!value) remove("update_attempt")
            }.commit()
        } catch (_: Exception) { false }
        changes.value++
        return saved
    }

    @Synchronized fun reserveUpdateCheck(now: Long): Boolean = try {
        checkUpdates && updateCheckDue(now, store.getLong("update_attempt", 0L)) &&
            store.edit().putLong("update_attempt", now).commit()
    } catch (_: Exception) { false }

    // Device preference only. No caller, room, address or call history is stored.
    val reduceCallVideo: Boolean get() = try {
        store.getBoolean("reduce_call_video", false)
    } catch (_: Exception) { false }

    @Synchronized fun setReduceCallVideo(value: Boolean): Boolean {
        val saved = try { store.edit().putBoolean("reduce_call_video", value).commit() }
            catch (_: Exception) { false }
        changes.value++
        return saved
    }

    @Volatile private var relaySaveFailed = false
    private val maximum get() = primary && VGuardMaximum.selected(app)
    fun protectionChanged() {
        if (maximum) runCatching { clearPosted() }
        changes.value++
    }

    val relayOnly: Boolean get() = maximum || relaySaveFailed || try {
        store.getBoolean("calls_relay_only", false)
    } catch (_: Exception) { true }

    @Synchronized fun setRelayOnly(value: Boolean): Boolean {
        if (!value && maximum) return false
        relaySaveFailed = try { !store.edit().putBoolean("calls_relay_only", value).apply {
            if (value) remove("calls_network_help")
        }.commit() } catch (_: Exception) { true }
        changes.value++
        return !relaySaveFailed
    }

    // This is separate from a one-call choice. Notification answers have no
    // checkbox, so only an explicit, saved opt-in may enable discovery there.
    @Volatile private var discoverySaveFailed = false
    val discoverNetworks: Boolean get() = !relayOnly && !discoverySaveFailed && try {
        store.getBoolean("calls_network_help", false)
    } catch (_: Exception) { false }

    @Synchronized fun setDiscoverNetworks(value: Boolean): Boolean {
        if (value && relayOnly) return false
        discoverySaveFailed = try {
            !store.edit().putBoolean("calls_network_help", value).commit()
        } catch (_: Exception) { true }
        changes.value++
        return !discoverySaveFailed
    }

    @Volatile private var previewFailed = false
    @Volatile private var replyFailed = false
    @Volatile private var scheduleFailed = false
    val previews: Boolean get() = !maximum && !previewFailed && try {
        !store.getBoolean(HOLD_TO_READ, false) && store.getBoolean("preview_unlocked", false)
    } catch (_: Exception) { false }

    val quickReplies: Boolean get() = !replyFailed && previews && try {
        store.getBoolean("quick_replies", false)
    } catch (_: Exception) { false }

    @Synchronized fun setQuickReplies(value: Boolean): Boolean {
        if (value && !previews) return false
        replyFailed = true
        replyFailed = try { !store.edit().putBoolean("quick_replies", value).commit() }
            catch (_: Exception) { true }
        if (!value || replyFailed) hideShownPreviewForAppLock()
        changes.value++
        return !replyFailed
    }

    // No calendar access or wake-up alarms. Check local time at delivery and keep an
    // existing ring or visible settings view in sync while the process is awake.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val alertRevision: Flow<Long> = revision.transformLatest { version ->
        emit(version)
        if (quietHours() != null) {
            while (true) {
                delay(60_000L - Math.floorMod(clock(), 60_000L))
                emit(clock())
            }
        }
    }

    val scheduleUnreadable: Boolean get() = scheduleFailed || (store.contains("quiet_hours") && quietHours() == null)

    fun quietHours(): QuietHours? = try {
        store.getString("quiet_hours", null)?.let { QuietHours.decode(it) }
    } catch (_: Exception) { null }

    @Synchronized private fun permitsAlert(call: Boolean): Boolean {
        if (scheduleFailed) return false
        if (!store.contains("quiet_hours")) return true
        val window = quietHours() ?: return false
        return !window.active(clock()) || (call && window.allowCalls)
    }

    fun messagesAllowedNow(): Boolean = permitsAlert(false)
    fun callsAllowedNow(): Boolean = permitsAlert(true)

    @Synchronized fun setQuietHours(value: QuietHours?): Boolean {
        if (value != null && value.start == value.end) return false
        scheduleFailed = try {
            val editor = store.edit()
            if (value == null) editor.remove("quiet_hours") else editor.putString("quiet_hours", value.encode())
            !editor.commit()
        } catch (_: Exception) { true }
        if (!messagesAllowedNow()) clearPosted()
        changes.value++
        return !scheduleFailed
    }

    private val muted: Set<String> get() = store.getStringSet("muted", emptySet()).orEmpty()

    @Synchronized fun setEnabled(value: Boolean) {
        if (!value) clearPosted()
        if (requested.value != value && store.edit().putBoolean("enabled", value).commit()) requested.value = value
    }

    @Synchronized fun setPreviews(value: Boolean): Boolean {
        if (value && maximum) return false
        previewFailed = true
        previewFailed = try {
            !store.edit().putBoolean("preview_unlocked", value).apply {
                if (!value) remove("quick_replies")
            }.commit()
        } catch (_: Exception) { true }
        if (!value || previewFailed) hideShownPreviewForAppLock()
        changes.value++
        return !previewFailed
    }

    private var hiddenWriteFailed = false

    // The proof binds the complete set of opaque room tags to the existing device
    // key. Losing the key or one of the tags must never make details visible.
    private fun hiddenProof(ids: Set<String>) =
        token("", "notification privacy " + ids.sorted().joinToString(" "), false)

    private fun hiddenChats(): Set<String>? {
        if (hiddenWriteFailed) return null
        if (!store.contains(HIDDEN_CHATS) && !store.contains(HIDDEN_PROOF)) return emptySet()
        val ids = store.getStringSet(HIDDEN_CHATS, null) ?: return null
        if (ids.isEmpty() || ids.any { it.isBlank() }) return null
        val proof = store.getString(HIDDEN_PROOF, null) ?: return null
        return ids.takeIf { proof == hiddenProof(ids) }
    }

    @Synchronized fun alertDetails(account: String, room: String): ChatAlertDetails {
        if (account.isBlank() || room.isBlank()) return ChatAlertDetails.Unavailable
        return try {
            val ids = hiddenChats() ?: return ChatAlertDetails.Unavailable
            if (ids.isEmpty()) return ChatAlertDetails.Inherit
            val id = token(account, room, false) ?: return ChatAlertDetails.Unavailable
            if (id in ids) ChatAlertDetails.Hidden else ChatAlertDetails.Inherit
        } catch (_: Exception) { ChatAlertDetails.Unavailable }
    }

    @Synchronized fun setDetailsHidden(account: String, room: String, hide: Boolean,
        currentScope: () -> Boolean = { true }): Boolean {
        if (account.isBlank() || room.isBlank() || !currentScope()) return false
        return try {
            val ids = hiddenChats() ?: return false
            if (!hide && ids.isEmpty()) return true
            val create = ids.isEmpty() && muted.isEmpty() && !store.contains("timer_key")
            val id = token(account, room, create) ?: return false
            if ((id in ids) == hide) return true
            val updated = if (hide) ids + id else ids - id
            val edit = store.edit()
            if (updated.isEmpty()) edit.remove(HIDDEN_CHATS).remove(HIDDEN_PROOF)
            else edit.putStringSet(HIDDEN_CHATS, updated)
                .putString(HIDDEN_PROOF, hiddenProof(updated) ?: return false)
            if (!currentScope()) return false
            // A failed commit can already have changed the in-memory preferences.
            hiddenWriteFailed = true
            try {
                hiddenWriteFailed = !edit.commit()
                !hiddenWriteFailed
            } finally {
                changes.value++
                if (primary && (hide || hiddenWriteFailed)) {
                    // A running service redacts only the matching room. A previous
                    // process may have left a private card without its in-memory scope.
                    if (hiddenWriteFailed || !MessengerBackgroundSyncService.running.value) hideShownPreviewForAppLock()
                    else MessengerQuickReply.invalidateFor(account, room)
                }
            }
        } catch (_: Exception) { false }
    }

    fun quickRepliesAllowed(account: String, room: String): Boolean =
        quickReplies && alertDetails(account, room) == ChatAlertDetails.Inherit

    fun previewForVerifiedText(account: String, room: String, text: String, appLocked: Boolean): String? {
        if ((app as? MessengerApplication)?.screenGuard?.blocked == true ||
            !alertDetails(account, room).allowPreview(previews, appLocked)) return null
        val clean = StringBuilder()
        for (character in text) {
            if (clean.length >= 140) break
            if (character.isISOControl() || character.isWhitespace() || Character.getType(character) == Character.FORMAT.toInt()) {
                if (clean.isNotEmpty() && clean.last() != ' ') clean.append(' ')
            } else clean.append(character)
        }
        if (clean.isNotEmpty() && clean.last().isHighSurrogate()) clean.setLength(clean.length - 1)
        return clean.toString().trim().takeIf { it.isNotEmpty() }
    }

    fun isMuted(account: String, room: String): Boolean = silence(account, room) != ChatSilence.Off

    @Synchronized fun silence(account: String, room: String): ChatSilence {
        if (account.isBlank() || room.isBlank()) return ChatSilence.Unavailable
        return try {
            val current = muted
            if (current.isEmpty()) return ChatSilence.Off
            val id = token(account, room, false) ?: return ChatSilence.Unavailable
            if (id !in current) return ChatSilence.Off
            val key = "mute_end_$id"
            val end = if (store.contains(key)) store.getLong(key, 0L) else null
            // Read-only here. An alert check must never overwrite a newer choice.
            ChatSilence.read(true, end, clock())
        } catch (_: Exception) { ChatSilence.Unavailable }
    }

    fun setMuted(account: String, room: String, value: Boolean): Boolean =
        updateMute(account, room, value, null)

    @Synchronized fun updateMute(account: String, room: String, value: Boolean, duration: MutePeriod?,
        currentScope: () -> Boolean = { true }): Boolean {
        if (account.isBlank() || room.isBlank() || (!value && duration != null) || !currentScope()) return false
        return try {
            val current = muted
            if (!value && current.isEmpty()) return true
            val until = duration?.deadline(clock())
            val id = token(account, room, current.isEmpty() && value) ?: return false
            val key = "mute_end_$id"
            val edit = store.edit().putStringSet("muted", if (value) current + id else current - id)
            if (until == null) edit.remove(key) else edit.putLong(key, until)
            if (!currentScope() || !edit.commit()) return false
            changes.value++
            true
        } catch (_: Exception) { false }
    }

    private var timerWriteFailed = false

    private fun timerKey(name: String) = name.startsWith("duration_") || name.startsWith("default_duration_")

    private fun readDuration(key: String): ChatTimerChoice {
        val millis = store.getLong(key, -1L)
        return ChatTimerChoice(if (millis == 0L && key.startsWith("duration_")) null
            else requireNotNull(ChatExpiry.fromMillis(millis)))
    }

    fun textTimer(account: String, room: String): ChatTimerChoice? = textTimers(account, room)?.effective

    @Synchronized fun textTimers(account: String, room: String? = null): PersonalTextTimers? {
        if (account.isBlank() || room?.isBlank() == true || timerWriteFailed) return null
        return try {
            val off = ChatTimerChoice(null)
            val hasValues = store.all.keys.any(::timerKey)
            if (!store.contains("timer_key")) return if (hasValues) null else PersonalTextTimers(off, null)
            // Existing per-room keys remain overrides. Loss of the Keystore alias, proof or
            // malformed data must never silently turn a saved default into a permanent text.
            val proof = token("", "text timer preferences", false) ?: return null
            if (!hasValues || store.getString("timer_key", null) != proof) return null
            val owner = token(account, "outgoing text default", false) ?: return null
            val fallback = if (store.contains("default_duration_$owner")) readDuration("default_duration_$owner") else off
            val override = room?.let {
                val id = token(account, it, false) ?: return null
                if (store.contains("duration_$id")) readDuration("duration_$id") else null
            }
            PersonalTextTimers(fallback, override)
        } catch (_: Exception) { null }
    }

    fun setTextTimer(account: String, room: String, choice: ChatTimerChoice?): Boolean =
        updateTimer(account, room, choice)

    fun setDefaultTextTimer(account: String, choice: ChatTimerChoice): Boolean =
        updateTimer(account, null, choice.takeIf { it.duration != null })

    @Synchronized private fun updateTimer(account: String, room: String?, choice: ChatTimerChoice?): Boolean {
        if (textTimers(account, room) == null) return false
        return try {
            if (choice == null && !store.contains("timer_key")) return true
            val setup = choice != null && muted.isEmpty() && store.all.keys.none {
                it == "timer_key" || chatSharingKey(it)
            }
            val id = token(account, room ?: "outgoing text default", setup) ?: return false
            val name = if (room == null) "default_duration_$id" else "duration_$id"
            val edit = store.edit()
            if (choice == null) {
                edit.remove(name)
                if (store.all.keys.none { timerKey(it) && it != name }) edit.remove("timer_key")
            } else {
                val proof = token("", "text timer preferences", false) ?: return false
                // Zero is explicit Off for this room, distinct from inheriting the account timer.
                edit.putString("timer_key", proof).putLong(name, choice.duration?.millis ?: 0L)
            }
            // SharedPreferences can change the process copy even when commit fails.
            timerWriteFailed = true
            clearPosted()
            timerWriteFailed = !edit.commit()
            changes.value++
            !timerWriteFailed
        } catch (_: Exception) { false }
    }

    // Only account-scoped opaque tags are stored. Neither room IDs nor message text enter preferences.
    private fun token(account: String, room: String, create: Boolean): String? {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keys.getKey(alias, null) as? SecretKey
        val key = existing ?: if (create && !store.contains(HIDDEN_CHATS) && !store.contains(HIDDEN_PROOF)) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).setDigests(KeyProperties.DIGEST_SHA256).build())
            }.generateKey()
        } else return null
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        mac.update(account.encodeToByteArray())
        mac.update(0.toByte())
        return Base64.encodeToString(mac.doFinal(room.encodeToByteArray()), Base64.NO_WRAP or Base64.URL_SAFE)
    }

    // Reuse the account/room-scoped Keystore tag and the existing sign-out/emergency cleanup.
    private var sharingWriteFailed = false
    private var sharingResetPending = false

    private fun chatSharingKey(name: String) =
        name.startsWith("read_") || name.startsWith("typing_") || name.startsWith("delivery_")

    // The store belongs to one sign-in. Remove grants for all chats, even if they're no longer
    // in the room list or the Keystore is unavailable. Keep timers, mutes and their key intact.
    @Synchronized fun resetChatSharing(currentScope: () -> Boolean): Boolean {
        if (!currentScope()) return false
        val saved = try {
            val edit = store.edit()
            for (key in store.all.keys) if (chatSharingKey(key)) edit.remove(key)
            if (!currentScope()) return false
            edit.commit()
        } catch (_: Exception) { false }
        // A failed commit may change only the in-memory copy. Another room's save must
        // never lift this block. Require a successful retry or a full sign-out cleanup.
        sharingResetPending = !saved
        if (saved) sharingWriteFailed = false
        changes.value++
        return saved
    }

    private fun groupConsentMatches(account: String, id: String, room: String, group: GroupDeliveryAudience?): Boolean {
        if (group == null || group.room != room || !group.contains(account)) return false
        val saved = store.getString("delivery_roster_$id", null) ?: return false
        return saved == token(account, group.preferenceScope(), false)
    }

    @Synchronized fun chatSharing(account: String, room: String, group: GroupDeliveryAudience? = null): ChatSharing = try {
        val id = token(account, room, false)
        if (id == null || sharingWriteFailed || sharingResetPending) ChatSharing() else {
            val agreed = groupConsentMatches(account, id, room, group)
            ChatSharing(store.getBoolean("read_$id", false), store.getBoolean("typing_$id", false),
                group == null && store.getLong("delivery_$id", 0L) > 0L, group == null && store.getLong("delivery_file_$id", 0L) > 0L,
                agreed && store.getLong("delivery_group_$id", 0L) > 0L, agreed && store.getLong("delivery_group_file_$id", 0L) > 0L)
        }
    } catch (_: Exception) { ChatSharing() }

    @Synchronized fun deliverySince(account: String, room: String, attachment: Boolean = false,
        group: GroupDeliveryAudience? = null): Long = try {
        val id = token(account, room, false)
        when {
            id == null || sharingWriteFailed || sharingResetPending -> 0L
            group == null -> store.getLong(if (attachment) "delivery_file_$id" else "delivery_$id", 0L)
            !groupConsentMatches(account, id, room, group) -> 0L
            else -> store.getLong(if (attachment) "delivery_group_file_$id" else "delivery_group_$id", 0L)
        }
    } catch (_: Exception) { 0L }

    @Synchronized fun setChatSharing(account: String, room: String, setting: ChatSharing,
        group: GroupDeliveryAudience? = null, newestSeen: Long = 0L): Boolean {
        if (account.isBlank() || room.isBlank() || sharingResetPending) return false
        if (setting.sharesGroupDelivery && (group == null || group.room != room || !group.contains(account) ||
            setting.delivery || setting.attachmentDelivery)) return false
        return try {
            val any = setting.read || setting.typing || setting.delivery || setting.attachmentDelivery || setting.sharesGroupDelivery
            val id = token(account, room, any) ?: return !any
            val edit = store.edit()
            if (setting.read) edit.putBoolean("read_$id", true) else edit.remove("read_$id")
            if (setting.typing) edit.putBoolean("typing_$id", true) else edit.remove("typing_$id")
            // One boundary for newly granted options only. A failed commit may have
            // changed the in-memory preferences, so never reuse those untrusted dates.
            val since by lazy(LazyThreadSafetyMode.NONE) { prospectiveDeliveryStart(clock(), newestSeen) }
            fun delivery(key: String, enabled: Boolean, renew: Boolean = false) {
                if (!enabled) edit.remove(key)
                else if (renew || sharingWriteFailed || !store.contains(key)) edit.putLong(key, since)
            }
            delivery("delivery_$id", setting.delivery)
            delivery("delivery_file_$id", setting.attachmentDelivery)
            val audience = if (setting.sharesGroupDelivery)
                token(account, requireNotNull(group).preferenceScope(), false) ?: return false else null
            val changed = audience != store.getString("delivery_roster_$id", null)
            if (audience == null) edit.remove("delivery_roster_$id") else edit.putString("delivery_roster_$id", audience)
            delivery("delivery_group_$id", setting.groupDelivery, changed)
            delivery("delivery_group_file_$id", setting.groupAttachmentDelivery, changed)
            // SharedPreferences can change its in-memory copy even if the disk write fails.
            sharingWriteFailed = true
            sharingWriteFailed = !edit.commit()
            !sharingWriteFailed
        } catch (_: Exception) { false }
    }

    fun clearForEmergency(): Boolean = clear()
    fun clearForSignOut(): Boolean = clear()

    fun hideShownPreviewForAppLock() {
        if (!primary) return
        MessengerQuickReply.invalidate()
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        val id = MessengerBackgroundSyncService.INCOMING_MESSAGE_NOTIFICATION_ID
        // notify() may be accepted before Android includes the card in activeNotifications.
        if (MessengerBackgroundSyncService.previewRoom != null || manager.activeNotifications.any {
                it.id == id && it.notification.visibility == android.app.Notification.VISIBILITY_SECRET }) {
            manager.cancel(id)
        }
    }

    private fun clearPosted() {
        if (primary) MessengerQuickReply.invalidate()
        if (primary) app.getSystemService(NotificationManager::class.java)?.cancel(
            MessengerBackgroundSyncService.INCOMING_MESSAGE_NOTIFICATION_ID)
    }

    @Synchronized private fun clear(): Boolean {
        clearPosted()
        if (primary) {
            MessengerCallNotifications.invalidate()
            app.getSystemService(NotificationManager::class.java)?.cancel(MessengerCallNotifications.ID)
        }
        requested.value = false
        changes.value++
        timerWriteFailed = true
        hiddenWriteFailed = true
        sharingResetPending = true
        if (!store.edit().clear().commit()) return false
        sharingResetPending = false
        sharingWriteFailed = false
        verificationWriteFailed = false
        scheduleFailed = false
        previewFailed = false
        replyFailed = false
        return try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
            timerWriteFailed = false
            hiddenWriteFailed = false
            true
        } catch (_: Exception) { false }
    }
}
