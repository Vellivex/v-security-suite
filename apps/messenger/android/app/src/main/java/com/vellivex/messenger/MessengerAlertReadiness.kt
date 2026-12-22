package com.vellivex.messenger

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect

internal enum class AlertDestination { Notifications, Messages, Calls, Data, Battery, FullScreen }

internal data class AlertCheck(val label: String, val status: String, val settings: AlertDestination? = null)

// Unknown readings are distinct from permission denial. Optimised battery use and
// a disabled full-screen presentation do not by themselves block notifications.
internal data class AlertReadiness(
    val sdk: Int, val permission: Boolean?, val allowed: Boolean?, val messages: Boolean?, val calls: Boolean?,
    val dataSaver: Int?, val restricted: Boolean?, val batteryExempt: Boolean?, val fullScreen: Boolean?,
) {
    fun checks(requested: Boolean, running: Boolean): List<AlertCheck> = buildList {
        add(AlertCheck("Background alerts", when {
            !requested -> "Off in Messenger"
            !running -> "Paused"
            else -> "Running"
        }))
        val appAllowed = when {
            sdk >= 33 && permission == false -> "Permission denied"
            allowed == false -> "Off"
            allowed == null || sdk >= 33 && permission == null -> "Unknown"
            else -> "Allowed"
        }
        add(AlertCheck("Android notifications", appAllowed, AlertDestination.Notifications))
        // The profile already shows both channels. Highlight just the exceptions
        // here, and only once Android permits notifications for the app.
        if (allowed == true && (sdk < 33 || permission == true)) {
            if (messages != true) add(AlertCheck("Message alerts", if (messages == false) "Off" else "Unknown", AlertDestination.Messages))
            if (calls != true) add(AlertCheck("Call alerts", if (calls == false) "Off" else "Unknown", AlertDestination.Calls))
            if (sdk >= 34 && calls == true) add(AlertCheck("Full-screen calls", when (fullScreen) {
                true -> "Allowed"
                false -> "Notification only"
                null -> "Unknown"
            }, AlertDestination.FullScreen))
        }
        add(AlertCheck("Metered data", when (dataSaver) {
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> "Limited by Data Saver"
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> "Data Saver exception"
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED -> "Data Saver off"
            else -> "Unknown"
        }, AlertDestination.Data))
        add(AlertCheck("Battery use", when {
            sdk >= 28 && restricted == true -> "Background restricted"
            (sdk >= 28 && restricted == null) || batteryExempt == null -> "Unknown"
            batteryExempt == true -> "Optimisation off"
            else -> "Optimised"
        }, AlertDestination.Battery))
    }
}

private inline fun <T> probe(read: () -> T): T? = try { read() } catch (_: RuntimeException) { null }

private fun readAlerts(context: Context): AlertReadiness {
    val manager = probe { context.getSystemService(NotificationManager::class.java) }
    fun channel(id: String) = probe {
        manager?.getNotificationChannel(id)?.importance?.let { it > NotificationManager.IMPORTANCE_NONE }
    }
    return AlertReadiness(
        sdk = Build.VERSION.SDK_INT,
        permission = if (Build.VERSION.SDK_INT >= 33) probe {
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else null,
        allowed = probe { manager?.areNotificationsEnabled() },
        messages = channel(MessengerBackgroundSyncService.INCOMING_MESSAGES_CHANNEL),
        calls = channel(MessengerCallNotifications.CHANNEL),
        dataSaver = probe { context.getSystemService(ConnectivityManager::class.java)?.restrictBackgroundStatus },
        restricted = if (Build.VERSION.SDK_INT >= 28) probe {
            context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
        } else null,
        batteryExempt = probe { context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) },
        fullScreen = if (Build.VERSION.SDK_INT >= 34) probe { manager?.canUseFullScreenIntent() } else null,
    )
}

private fun openAlertSettings(context: Context, destination: AlertDestination): Boolean {
    val app = Uri.fromParts("package", context.packageName, null)
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
    val target = probe {
        when (destination) {
            AlertDestination.Notifications -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            AlertDestination.Messages -> MessengerBackgroundSyncService.settingsIntent(context)
            AlertDestination.Calls -> MessengerBackgroundSyncService.settingsIntent(context, MessengerCallNotifications.CHANNEL)
            AlertDestination.Data -> Intent(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS, app)
            AlertDestination.FullScreen -> if (Build.VERSION.SDK_INT >= 34)
                Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app) else details
            AlertDestination.Battery -> details
        }
    } ?: details
    return probe { context.startActivity(target) } != null ||
        (target !== details && probe { context.startActivity(details) } != null)
}

@Composable
internal fun MessengerAlertReadiness(requested: Boolean, running: Boolean) {
    var visible by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { visible = true }) { Text("Check background delivery") }
    if (!visible) return
    val context = LocalContext.current
    var snapshot by remember { mutableStateOf<AlertReadiness?>(null) }
    var failed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(context) {
        snapshot = readAlerts(context)
        onPauseOrDispose { snapshot = null }
    }
    AlertDialog(onDismissRequest = { visible = false }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Background delivery") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                snapshot?.checks(requested, running)?.forEach { check ->
                    val settings = check.settings
                    val link = if (settings == null) Modifier else Modifier.clickable(role = Role.Button,
                        onClickLabel = "Open Android settings") { failed = !openAlertSettings(context, settings) }
                    Row(Modifier.fillMaxWidth().then(link).heightIn(min = 48.dp).padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(check.label, color = VxWhite)
                            Text(check.status, color = VxMuted, style = MaterialTheme.typography.bodySmall)
                        }
                        if (settings != null) Icon(Icons.Outlined.Settings, null, tint = VxBlue, modifier = Modifier.size(20.dp))
                    }
                }
                if (failed) Text("Open App info for Messenger in Android settings.", color = VxCoral)
                Text("This checks phone settings only. Quiet hours and chat mutes still apply.",
                    Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = VxMuted)
            }
        },
        confirmButton = { TextButton(onClick = { visible = false }) { Text("Done") } })
}
