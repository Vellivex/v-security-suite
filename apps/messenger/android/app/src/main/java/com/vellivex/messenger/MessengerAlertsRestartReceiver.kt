package com.vellivex.messenger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Reattach the user-enabled foreground connection after a reboot or in-place app upgrade. */
class MessengerAlertsRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                MessengerGuardGate.restored(context)
                MessengerBackgroundSyncService.resumeIfEnabled(context)
            } catch (_: RuntimeException) {
                // A user's opt-in remains available on the next visible launch.
            } finally { pending.finish() }
        }
    }
}
