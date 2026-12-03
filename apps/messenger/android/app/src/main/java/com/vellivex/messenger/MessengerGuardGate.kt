package com.vellivex.messenger

import android.content.Context
import android.content.Intent
import android.net.VpnService
import app.vguard.firewall.GuardService
import app.vguard.firewall.RuleStore

/** The VPN has no boot activation. Only a foreground action in an unlocked account can arm it. */
internal object MessengerGuardGate {
    private var owner: String? = null

    @Synchronized
    @JvmStatic
    fun activeUntil(context: Context): Long = owner?.let { validUntil(context, it) } ?: 0L

    private fun validUntil(context: Context, userId: String): Long {
        if (!MessengerErasure(context).permitsSessionAccess()) return 0L
        return MessengerHardenedAccess(context).validUntil(userId) ?: 0L
    }

    @Synchronized
    fun saveSelection(context: Context, userId: String, mode: String, selection: Set<String>) {
        check(validUntil(context, userId) > System.currentTimeMillis() / 1000)
        require(selection.isNotEmpty() && selection == RuleStore.canonicalPackages(selection, context.packageName))
        RuleStore.setBlocked(context, mode, selection)
        RuleStore.setMode(context, mode)
    }

    @Synchronized
    fun start(context: Context, userId: String, mode: String, selection: Set<String>) {
        check(VpnService.prepare(context) == null)
        saveSelection(context, userId, mode, selection)
        owner = userId
        val intent = Intent(context, GuardService::class.java)
            .setAction(GuardService.ACTION_START).putExtra(GuardService.EXTRA_MODE, mode)
        try {
            context.startForegroundService(intent)
        } catch (error: RuntimeException) {
            owner = null
            throw error
        }
    }

    @Synchronized
    fun stop(context: Context) {
        owner = null
        context.stopService(Intent(context, GuardService::class.java))
    }

    @Synchronized
    fun clear(context: Context) {
        stop(context)
        GuardService.forgetAccount()
        // The upstream store holds the two selected-app lists and the last manual profile.
        check(context.getSharedPreferences("vguard_rules_v1", Context.MODE_PRIVATE).edit().clear().commit())
    }
}
