// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// This is the complete vocabulary allowed on the locked side of the app.
private class SettingsPage(val title: String, val hint: String)

private val pages = mapOf(
    Settings.ACTION_SECURITY_SETTINGS to SettingsPage("Security", "Check the screen lock, security updates and device administrators."),
    Settings.ACTION_ACCESSIBILITY_SETTINGS to SettingsPage("Accessibility", "Review which accessibility services can read or control the screen."),
    Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS to SettingsPage("Notification access", "Review which apps can read notifications."),
    Settings.ACTION_INPUT_METHOD_SETTINGS to SettingsPage("Keyboards", "Check the default keyboard and any other enabled keyboards."),
    Settings.ACTION_MANAGE_OVERLAY_PERMISSION to SettingsPage("Display over other apps", "Review which apps can appear on top of other screens."),
    Settings.ACTION_PRIVACY_SETTINGS to SettingsPage("Privacy", "Check access to the camera, microphone and location."),
    Settings.ACTION_APPLICATION_SETTINGS to SettingsPage("App settings", "Review app permissions and special access."),
    Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS to SettingsPage("All apps", "Look through the installed apps and review any you do not recognise."),
    Settings.ACTION_WIRELESS_SETTINGS to SettingsPage("Network and internet", "Check network preferences, including Private DNS and proxy settings."),
    Settings.ACTION_WIFI_SETTINGS to SettingsPage("Wi-Fi", "Check the current network and saved connections."),
    Settings.ACTION_VPN_SETTINGS to SettingsPage("VPN", "Review configured VPNs and always-on settings."),
    Settings.ACTION_SETTINGS to SettingsPage("Android settings", "Use the search box in Settings to find a control."),
)

/** Opening a page confirms neither a change nor a successful security check. */
internal data class VGuardSettingsSteps(val actions: List<String>, val visited: Set<String>, val last: String) {
    companion object {
        fun start(rows: List<VGuardFinding>, tapped: String): VGuardSettingsSteps? {
            if (tapped !in pages) return null
            val allowed = rows.mapNotNull { it.settingsAction?.takeIf(pages::containsKey) }
            val index = allowed.indexOf(tapped)
            if (index < 0) return null
            val order = (allowed.drop(index) + allowed.take(index)).distinct()
            return VGuardSettingsSteps(order, setOf(tapped), tapped)
        }
    }

    fun opened(action: String): VGuardSettingsSteps? {
        if (!validSteps() || action !in actions) return null
        return copy(visited = visited + action, last = action)
    }
}

private fun VGuardSettingsSteps.validSteps() =
    actions.size in 1..pages.size && actions.all(pages::containsKey) && actions.distinct().size == actions.size &&
        last in visited && actions.containsAll(visited)

/** No app navigation, scan state, saved state or Settings intent is held by this screen. */
@Composable
internal fun VGuardSettingsChecklist(
    steps: VGuardSettingsSteps,
    locked: Boolean,
    open: (String) -> Boolean,
    finish: () -> Unit,
    cancel: () -> Unit,
) {
    BackHandler(onBack = cancel)
    val valid = steps.validSteps()
    val next = if (valid) steps.actions.firstOrNull { it !in steps.visited } else null
    var failed by remember(steps) { mutableStateOf<String?>(null) }
    fun launch(action: String) {
        if (steps.opened(action) == null) return
        failed = if (open(action)) null else action
    }
    Box(Modifier.fillMaxSize().background(VxInk).safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(remember(steps) { ScrollState(0) })
            .padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("VGuard", Modifier.weight(1f), color = VxBlue, style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = cancel) { Text("Cancel") }
            }
            Text("Settings checklist", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            if (!valid) {
                Text("This checklist is unavailable. Tap Cancel to leave.", color = VxMuted)
                return@Column
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (locked) Icons.Outlined.Lock else Icons.Outlined.Settings, null, tint = VxSky)
                Text(if (locked) "Messenger stays locked. No scan details are shown."
                    else "Only Android settings are shown here.", color = VxMuted, style = MaterialTheme.typography.bodyMedium)
            }
            Column(Modifier.fillMaxWidth().background(VxPanel, MaterialTheme.shapes.large).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${steps.visited.size} of ${steps.actions.size} opened", color = VxBlue,
                    style = MaterialTheme.typography.labelLarge)
                LinearProgressIndicator(progress = { steps.visited.size.toFloat() / steps.actions.size },
                    modifier = Modifier.fillMaxWidth(), color = VxBlue, trackColor = VxRaised)
                if (next != null) {
                    val page = pages.getValue(next)
                    Text(page.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    Text(page.hint, color = VxMuted)
                    Button(onClick = { launch(next) }, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
                        Text("Open ${page.title}")
                    }
                    if (failed == next) SettingsFailure(page)
                    Text("Use Back in Android settings to continue here.", color = VxMuted,
                        style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text("All pages opened", style = MaterialTheme.typography.titleLarge)
                }
                Text("Opening a page does not confirm a change. Scan again in VGuard to check.",
                    style = MaterialTheme.typography.bodySmall, color = VxMuted)
            }
            OutlinedButton(onClick = finish, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
                Text(if (locked) "Unlock & return to VGuard" else "Return to VGuard")
            }
            val pending = steps.actions.filter { it !in steps.visited && it != next }
            val opened = listOf(steps.last) + steps.actions.filter { it in steps.visited && it != steps.last }
            for (group in listOf(pending, opened)) {
                if (group.isEmpty()) continue
                val reopen = group.first() in steps.visited
                Text(if (reopen) "Opened" else "Other pages", Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium)
                Column(Modifier.fillMaxWidth().background(VxPanel, MaterialTheme.shapes.medium)) {
                    for ((index, action) in group.withIndex()) {
                        val page = pages.getValue(action)
                        if (index > 0) HorizontalDivider(color = VxRaised)
                        TextButton(onClick = { launch(action) }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Icon(if (reopen) Icons.Outlined.Refresh else Icons.Outlined.Settings, null, tint = VxSky)
                            Spacer(Modifier.width(12.dp))
                            Text(if (reopen) "Reopen ${page.title}" else "Open ${page.title}", Modifier.weight(1f), color = VxWhite)
                        }
                        if (failed == action) Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            SettingsFailure(page)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsFailure(page: SettingsPage) {
    Text("Couldn’t open this page. Search Android settings for “${page.title}” or choose another page.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = VxCoral,
        style = MaterialTheme.typography.bodyMedium)
}
