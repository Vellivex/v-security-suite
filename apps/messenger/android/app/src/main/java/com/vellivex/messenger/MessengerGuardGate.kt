// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import app.vguard.firewall.GuardService
import app.vguard.firewall.RuleStore

/** The VPN has no boot activation. Only a foreground action in an unlocked account can arm it. */
internal object MessengerGuardGate {
    private const val PREFERENCES = "vguard_rules_v1"
    private const val EXPECTED = "expected_store"
    private const val REVIEW = "reviewed_at"
    private const val CHANNEL = "vguard_changes"
    private const val ALERT = 56058
    private var owner: String? = null

    private fun preferences(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    // The marker contains this sign-in's random local store ID only. It grants no authority.
    private fun session(context: Context, userId: String?): String? {
        val saved = MessengerSessionStore(context, "default").read() ?: return null
        return try {
            saved.storeId.takeIf { userId == null || saved.session.userId == userId }
        } finally { saved.storeKey.fill(0) }
    }

    @Synchronized
    fun expected(context: Context, userId: String): Boolean = try {
        val stored = preferences(context).getString(EXPECTED, null)
        stored != null && if (owner == null) session(context, userId) == stored else owner == userId
    } catch (_: Exception) { false }

    fun interrupted(context: Context, userId: String): Boolean =
        VGuardFirewall.interrupted(expected(context, userId), GuardService.snapshot().phase)

    fun reviewedAt(context: Context): Long = preferences(context).getLong(REVIEW, 0L)

    @Synchronized
    @JvmStatic
    fun activeUntil(context: Context): Long = owner?.let { validUntil(context, it) } ?: 0L

    private fun validUntil(context: Context, userId: String): Long = try {
        if (MessengerErasure(context).permitsSessionAccess())
            MessengerHardenedAccess(context).validUntil(userId) ?: 0L
        else 0L
    } catch (_: Exception) { 0L }

    @Synchronized
    fun saveSelection(context: Context, userId: String, mode: String, selection: Set<String>) {
        check(validUntil(context, userId) > System.currentTimeMillis() / 1000)
        require(selection.isNotEmpty() && selection == RuleStore.canonicalPackages(selection, context.packageName))
        RuleStore.setBlocked(context, mode, selection)
        RuleStore.setMode(context, mode)
    }

    @Synchronized
    fun start(context: Context, userId: String, mode: String, selection: Set<String>, reviewedAt: Long) {
        check(VpnService.prepare(context) == null)
        val store = requireNotNull(session(context, userId))
        saveSelection(context, userId, mode, selection)
        // Persist before starting. An unexpected death or reboot must never look like an intentional stop.
        check(preferences(context).edit().putString(EXPECTED, store).putLong(REVIEW, reviewedAt).commit())
        dismiss(context)
        owner = userId
        val intent = Intent(context, GuardService::class.java)
            .setAction(GuardService.ACTION_START).putExtra(GuardService.EXTRA_MODE, mode)
        try {
            context.startForegroundService(intent)
        } catch (error: RuntimeException) {
            // A previous worker may still be running. Never let a failed request disable its grant.
            if (GuardService.snapshot().phase != "ACTIVE") serviceEnded(context)
            throw error
        }
    }

    /** Loss warnings are best effort. The durable marker is checked again in Messenger. */
    private fun notify(context: Context, reason: String) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (!manager.areNotificationsEnabled()) return
            val channel = NotificationChannel(CHANNEL, "App firewall changes", NotificationManager.IMPORTANCE_DEFAULT)
            channel.setShowBadge(false)
            manager.createNotificationChannel(channel)
            val open = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pending = PendingIntent.getActivity(context, ALERT, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            manager.notify(ALERT, Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_messenger_notification)
                .setContentTitle("Messenger")
                .setContentText(VGuardFirewall.genericAlert(reason))
                .setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_SECRET)
                .setContentIntent(pending).setAutoCancel(true).build())
        } catch (_: RuntimeException) { /* Notification access is optional. */ }
    }

    private fun dismiss(context: Context) {
        try { context.getSystemService(NotificationManager::class.java)?.cancel(ALERT) }
        catch (_: RuntimeException) { }
    }

    @Synchronized
    fun restored(context: Context) {
        try {
            val store = preferences(context).getString(EXPECTED, null) ?: return
            if (VGuardFirewall.interrupted(true, GuardService.snapshot().phase) &&
                session(context, null) == store) notify(context, "off")
        } catch (_: Exception) { /* No boot activation or retry. */ }
    }

    @Synchronized @JvmStatic
    fun serviceEnded(context: Context) {
        if (owner == null || GuardService.snapshot().phase in setOf("ACTIVE", "STARTING")) return
        owner = null
        if (preferences(context).contains(EXPECTED)) notify(context, "off")
    }

    @Synchronized @JvmStatic
    fun newApp(context: Context) {
        if (owner != null && GuardService.snapshot().phase == "ACTIVE" &&
            activeUntil(context) > System.currentTimeMillis() / 1000L) notify(context, "new")
    }

    /** Only an unlocked in-app decision may dismiss interruption protection.
     * Stopping the VPN from a notification never acknowledges a change. */
    @Synchronized
    fun reviewedStop(context: Context, userId: String) {
        check(validUntil(context, userId) > System.currentTimeMillis() / 1000L)
        check(expected(context, userId))
        stop(context)
    }

    private fun disarm(context: Context) {
        owner = null
        preferences(context).edit().remove(EXPECTED).apply()
        dismiss(context)
    }

    @Synchronized
    private fun stop(context: Context) {
        disarm(context)
        context.stopService(Intent(context, GuardService::class.java))
    }

    @Synchronized
    fun clear(context: Context) {
        stop(context)
        GuardService.forgetAccount()
        check(preferences(context).edit().clear().commit())
    }
}
