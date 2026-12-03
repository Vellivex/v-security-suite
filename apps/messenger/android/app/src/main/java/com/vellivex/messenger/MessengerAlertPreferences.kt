package com.vellivex.messenger

import android.app.NotificationManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

internal class MessengerAlertPreferences(context: Context, namespace: String = "primary") {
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
    val previews: Boolean get() = store.getBoolean("preview_unlocked", false)
    val callAlerts: Boolean get() = store.getBoolean("incoming_call_alerts", false)
    private val muted: Set<String> get() = store.getStringSet("muted", emptySet()).orEmpty()

    @Synchronized fun setEnabled(value: Boolean) {
        if (requested.value != value && store.edit().putBoolean("enabled", value).commit()) {
            requested.value = value
            if (!value) clearCallAlert()
        }
    }

    @Synchronized fun setCallAlerts(value: Boolean): Boolean {
        if (!store.edit().putBoolean("incoming_call_alerts", value).commit()) return false
        if (!value) clearCallAlert()
        changes.value++
        return true
    }

    // Android gets a one-time ticket. Its target stays private as an account-bound room HMAC.
    @Synchronized fun issueCallTicket(account: String, room: String, expiresAt: Long): String? {
        val now = System.currentTimeMillis()
        if (!requested.value || !callAlerts || isMuted(account, room) ||
            expiresAt !in (now + 1)..(now + CALL_INVITE_LIFETIME + 10_000)) return null
        val tag = try { token(account, room, true) } catch (_: Exception) { null } ?: return null
        val ticket = java.util.UUID.randomUUID().toString()
        return ticket.takeIf { store.edit().putString("call_ticket", ticket).putString("call_room_tag", tag)
            .putLong("call_expires", expiresAt).commit() }
    }

    @Synchronized fun acceptsCallTicket(ticket: String): Boolean {
        val now = System.currentTimeMillis()
        return requested.value && callAlerts && ticket.length == 36 && store.getString("call_ticket", null) == ticket &&
            store.getLong("call_expires", 0L) in (now + 1)..(now + CALL_INVITE_LIFETIME + 10_000)
    }

    @Synchronized fun resolveCallTicket(ticket: String, account: String, rooms: List<MessengerRoom>): String? {
        if (!acceptsCallTicket(ticket)) return null
        val tag = store.getString("call_room_tag", null) ?: return null
        if (tag in muted) return null
        return try {
            val mac = roomMac(false) ?: return null
            rooms.firstOrNull { it.membership == MessengerMembership.Joined && it.encrypted && it.peerVerified &&
                roomTag(account, it.id, mac) == tag }?.id
        } catch (_: Exception) { null }
    }

    @Synchronized fun silenceCall(account: String, room: String, expiresAt: Long) {
        if (expiresAt != store.getLong("call_expires", 0L)) return
        val tag = try { token(account, room, false) } catch (_: Exception) { null } ?: return
        if (tag == store.getString("call_room_tag", null)) clearCallAlert()
    }

    @Synchronized fun clearCallAlert(ticket: String? = null) {
        if (ticket != null && ticket != store.getString("call_ticket", null)) return
        store.edit().remove("call_ticket").remove("call_room_tag").remove("call_expires").apply()
        if (primary) app.getSystemService(NotificationManager::class.java)?.cancel(MessengerBackgroundSyncService.INCOMING_CALL_NOTIFICATION_ID)
    }

    @Synchronized fun setPreviews(value: Boolean): Boolean {
        if (!store.edit().putBoolean("preview_unlocked", value).commit()) return false
        if (!value) hideShownPreviewForAppLock()
        changes.value++
        return true
    }

    fun previewForVerifiedText(text: String, appLocked: Boolean): String? {
        if (!previews || appLocked) return null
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

    @Synchronized fun isMuted(account: String, room: String): Boolean {
        if (account.isBlank() || room.isBlank()) return true
        if (muted.isEmpty()) return false
        // If the device keystore is temporarily unavailable, retain the user's silence preference.
        val key = try { token(account, room, false) } catch (_: Exception) { null } ?: return true
        return key in muted
    }

    @Synchronized fun setMuted(account: String, room: String, value: Boolean): Boolean {
        if (account.isBlank() || room.isBlank()) return false
        return try {
            val current = muted
            if (!value && current.isEmpty()) return true
            val id = token(account, room, current.isEmpty() && value) ?: return false
            val next = if (value) current + id else current - id
            if (!store.edit().putStringSet("muted", next).commit()) return false
            if (value && id == store.getString("call_room_tag", null)) clearCallAlert()
            changes.value++
            true
        } catch (_: Exception) { false }
    }

    // Only account-scoped opaque tags are stored. Neither room IDs nor message text enter preferences.
    private fun token(account: String, room: String, create: Boolean): String? =
        roomMac(create)?.let { roomTag(account, room, it) }

    private fun roomMac(create: Boolean): Mac? {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keys.getKey(alias, null) as? SecretKey
        val key = existing ?: if (create) KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).setDigests(KeyProperties.DIGEST_SHA256).build())
        }.generateKey() else return null
        return Mac.getInstance("HmacSHA256").apply { init(key) }
    }

    private fun roomTag(account: String, room: String, mac: Mac): String {
        mac.update(account.encodeToByteArray())
        mac.update(0.toByte())
        return Base64.encodeToString(mac.doFinal(room.encodeToByteArray()), Base64.NO_WRAP or Base64.URL_SAFE)
    }

    fun clearForEmergency(): Boolean = clear()
    fun clearForSignOut(): Boolean = clear()

    fun hideShownPreviewForAppLock() {
        if (!primary) return
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        val id = MessengerBackgroundSyncService.INCOMING_MESSAGE_NOTIFICATION_ID
        if (manager.activeNotifications.any { it.id == id && it.notification.visibility == android.app.Notification.VISIBILITY_SECRET }) {
            manager.cancel(id)
        }
    }

    private fun clearPosted() {
        if (primary) app.getSystemService(NotificationManager::class.java)?.cancel(
            MessengerBackgroundSyncService.INCOMING_MESSAGE_NOTIFICATION_ID)
    }

    @Synchronized private fun clear(): Boolean {
        clearPosted()
        clearCallAlert()
        requested.value = false
        changes.value++
        if (!store.edit().clear().commit()) return false
        return try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
            true
        } catch (_: Exception) { false }
    }
}
