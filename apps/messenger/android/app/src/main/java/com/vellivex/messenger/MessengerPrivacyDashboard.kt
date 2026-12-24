// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.LocalActivity
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.util.function.Consumer

internal enum class RecordingVisibility(val report: String) {
    Unsupported("Android 15 or newer is needed for recording visibility checks."),
    Unknown("Android did not return a recording status."),
    Visible("Android reports Messenger visible in a recording. Stop sharing before opening private content."),
    NotVisible("Android does not currently report Messenger visible in a recording.")
}

@RequiresApi(35)
@Composable
private fun recordingVisibility(): RecordingVisibility {
    val context = LocalContext.current
    var status by remember(context) { mutableStateOf(RecordingVisibility.Unknown) }
    DisposableEffect(context) {
        var attached = true
        val manager = context.getSystemService(WindowManager::class.java)
        val update = Consumer<Int> { state ->
            if (attached) status = when (state) {
                WindowManager.SCREEN_RECORDING_STATE_VISIBLE -> RecordingVisibility.Visible
                WindowManager.SCREEN_RECORDING_STATE_NOT_VISIBLE -> RecordingVisibility.NotVisible
                else -> RecordingVisibility.Unknown
            }
        }
        val registered = runCatching {
            update.accept(requireNotNull(manager).addScreenRecordingCallback(context.mainExecutor, update))
        }.isSuccess
        onDispose {
            attached = false
            if (registered) runCatching { manager?.removeScreenRecordingCallback(update) }
        }
    }
    return status
}

private fun accessibilityReport(context: Context): String = runCatching {
    val manager = requireNotNull(context.getSystemService(AccessibilityManager::class.java))
    val services = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
    val count = services.size
    val readers = services.count { it.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0 }
    val controls = services.count { it.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0 }
    val screenshots = if (Build.VERSION.SDK_INT >= 30) {
        val capture = services.count { it.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0 }
        " · $capture can request screenshots"
    } else ""
    "$count enabled · $readers can request window content · $controls can perform gestures$screenshots"
}.getOrDefault("Android did not return the list of enabled services.")

@Composable
private fun PrivacyCheck(label: String, detail: String, action: String) {
    val context = LocalContext.current
    var error by remember(action) { mutableStateOf(false) }
    HorizontalDivider(color = VxRaised)
    Column {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Text(detail, color = VxMuted, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = {
            error = runCatching { context.startActivity(Intent(action)) }.isFailure
        }) { Text("Review in Android") }
        if (error) Text("This shortcut is unavailable. Open Android settings and search for $label.")
    }
}

@Composable
internal fun MessengerPrivacyDashboard(owner: String, access: Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext as? MessengerApplication
    val activity = LocalActivity.current
    val hold = LocalHoldToRead.current
    var failed by remember(owner) { mutableStateOf(false) }
    var expanded by remember(owner) { mutableStateOf(false) }
    val allowed = access || hold
    Row(Modifier.fillMaxWidth().toggleable(value = hold, enabled = allowed, role = Role.Switch,
        onValueChange = { enabled ->
            val saved = MessengerKeyboardSettings(context).write(owner, HOLD_TO_READ, enabled)
            val cleared = !enabled || runCatching { app?.alertPreferences?.hideShownPreviewForAppLock() }.isSuccess
            failed = !saved || !cleared
        }), verticalAlignment = Alignment.CenterVertically) {
        Text("Hold to read", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Switch(checked = hold, enabled = allowed, onCheckedChange = null)
    }
    Text("Hold a message to see its text. Inbox and notification previews stay hidden. Names, drafts and anything you open can still be seen. Read receipts and timers work as usual.",
        style = MaterialTheme.typography.bodySmall, color = VxMuted)
    if (!access) Text(if (hold) "This protection stays on until you switch it off."
        else "Hardened access is needed to turn this on.", style = MaterialTheme.typography.bodySmall)
    if (failed) Text("Couldn’t apply every change. Check your settings and dismiss old notifications.")
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "Hide phone checks" else "Check screen and phone access")
    }
    if (!expanded) return
    var revision by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(context) {
        revision++
        onPauseOrDispose {}
    }
    val secure = remember(activity, revision) {
        activity?.window?.attributes?.flags?.let { it and WindowManager.LayoutParams.FLAG_SECURE != 0 }
    }
    val visibility = if (Build.VERSION.SDK_INT >= 35) recordingVisibility() else RecordingVisibility.Unsupported
    Text("Screen capture", style = MaterialTheme.typography.titleSmall)
    Text(when (secure) {
        true -> "Messenger has asked Android to block capture of this window."
        false -> "Capture protection is missing from this window."
        null -> "Couldn’t check capture protection."
    }, style = MaterialTheme.typography.bodySmall)
    Text(visibility.report, color = if (visibility == RecordingVisibility.Visible) MaterialTheme.colorScheme.error else VxWhite)
    Text("These checks run on this phone while this panel is open. They can miss screen sharing, spyware and external cameras. Review services you don’t recognise. Many accessibility tools have legitimate uses.",
        color = VxMuted, style = MaterialTheme.typography.bodySmall)
    val locked = remember(context, revision) {
        runCatching { context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure }.getOrNull()
    }
    PrivacyCheck("Screen lock", when (locked) {
        true -> "A device PIN, password or pattern is set."
        false -> "Set a device PIN or password to protect a lost phone."
        null -> "Couldn’t check this phone’s screen lock."
    }, Settings.ACTION_SECURITY_SETTINGS)
    val services = remember(context, revision) { accessibilityReport(context) }
    PrivacyCheck("Accessibility", services, Settings.ACTION_ACCESSIBILITY_SETTINGS)
    val listeners = remember(context, revision) {
        runCatching { NotificationManagerCompat.getEnabledListenerPackages(context).size }.getOrNull()
    }
    PrivacyCheck("Notification access", if (listeners == null) "Review apps that can read your alerts."
        else "Apps with notification access · $listeners", Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    PrivacyCheck("Keyboards", "Android keyboards may see what you type. Keep only keyboards you trust.",
        Settings.ACTION_INPUT_METHOD_SETTINGS)
    HorizontalDivider(color = VxRaised)
    Text("Clipboard", style = MaterialTheme.typography.titleSmall)
    Text("Messenger marks in-app copies as sensitive and tries to clear its last copy after 30 seconds. If Android blocks access, it retries when you return while the app is still running. Keyboard histories and copies elsewhere may remain.",
        color = VxMuted, style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { revision++ }) { Text("Refresh checks") }
}
