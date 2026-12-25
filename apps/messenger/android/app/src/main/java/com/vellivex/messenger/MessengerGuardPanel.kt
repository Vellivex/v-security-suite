// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.TrafficStats
import android.net.VpnService
import android.os.Process
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import app.vguard.firewall.GuardService
import app.vguard.firewall.RuleStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Never include recognised defaults, active accessibility tools, administrators or keyboards in a proposal. */
@Suppress("DEPRECATION")
private fun guardManualOnly(context: Context): Set<String>? = try {
    val manager = context.packageManager
    buildSet {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        manager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName?.let(::add)
        context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage?.let(::add)
        Telephony.Sms.getDefaultSmsPackage(context)?.let(::add)
        val keyboard = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        keyboard?.let { ComponentName.unflattenFromString(it) }?.packageName?.let(::add)
        context.getSystemService(DevicePolicyManager::class.java)?.activeAdmins.orEmpty().forEach { add(it.packageName) }
        val access = context.getSystemService(AccessibilityManager::class.java)
        access?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).orEmpty()
            .forEach { add(it.resolveInfo.serviceInfo.packageName) }
    }
} catch (_: RuntimeException) { null }

/** Every package sharing a UID is shown and selected together. Android routes by UID. */
@Suppress("DEPRECATION")
private fun guardApps(context: Context, active: () -> Unit): List<GuardAppIdentity> {
    val manager = context.packageManager
    val manual = guardManualOnly(context)
    val flags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
    return manager.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        .filter { it.applicationInfo?.uid != null && it.applicationInfo?.uid != context.applicationInfo.uid }
        .groupBy { checkNotNull(it.applicationInfo).uid }
        .mapNotNull { (uid, group) ->
            active()
            val packages = group.map { it.packageName }.toSortedSet()
            if (manager.getPackagesForUid(uid)?.toSet() != packages) return@mapNotNull null
            val apps = group.map { requireNotNull(it.applicationInfo) }
            val label = apps.map { VGuardFirewall.label(it.loadLabel(manager).toString()) }
                .filter { it.isNotBlank() }.distinct().sorted().joinToString(" / ").take(120)
            val downloaded = apps.all { (it.flags and flags) == 0 && it.enabled } && uid % 100000 >= 10000
            val internet = group.any { it.requestedPermissions?.contains(Manifest.permission.INTERNET) == true }
            GuardAppIdentity(uid, label, packages, internet, downloaded,
                manual == null || packages.any { it in manual } || packages.size > 1,
                group.maxOf { it.firstInstallTime })
        }.sortedWith(compareBy({ !it.downloaded }, { !it.internet }, { it.label.lowercase() }, { it.uid }))
}

@Composable
private fun protectedGuardWindow() {
    val holder = LocalView.current.parent as? DialogWindowProvider
    DisposableEffect(holder) { holder?.window?.protectVellivexContent(); onDispose { } }
}

@Composable
internal fun VGuardFirewallStatus(userId: String) {
    val context = LocalContext.current.applicationContext
    var summary by remember(userId) { mutableStateOf("Checking app firewall…") }
    var warning by remember(userId) { mutableStateOf(false) }
    LaunchedEffect(userId) {
        while (true) {
            val expected = withContext(Dispatchers.IO) { MessengerGuardGate.expected(context, userId) }
            val current = GuardService.snapshot()
            summary = VGuardFirewall.alertText(current.phase, expected, current.blockedCount,
                current.droppedPackets, current.droppedBytes)
            warning = VGuardFirewall.interrupted(expected, current.phase)
            delay(1500L)
        }
    }
    Text(summary, style = MaterialTheme.typography.bodySmall,
        color = if (warning) MaterialTheme.colorScheme.error else LocalContentColor.current,
        modifier = if (warning) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier)
}

private fun guardTraffic() = GuardTraffic(
    runCatching { TrafficStats.getTotalTxBytes() }.getOrDefault(-1L),
    runCatching { TrafficStats.getUidTxBytes(Process.myUid()) }.getOrDefault(-1L),
)

/** Local and opt-in. No package traffic estimates, addresses, connection contents or stored history. */
@Composable
private fun GuardMeter(userId: String) {
    var measuring by remember(userId) { mutableStateOf(false) }
    var status by remember(userId) { mutableStateOf("") }
    LaunchedEffect(userId, measuring) {
        if (!measuring) return@LaunchedEffect
        val start = withContext(Dispatchers.IO) { guardTraffic() }
        fun format(n: Long?) = if (n == null) "unavailable" else "$n bytes"
        while (true) {
            val (all, own) = withContext(Dispatchers.IO) { guardTraffic() }.since(start)
            status = "Device · " + format(all) + "\nMessenger · " + format(own)
            delay(2000L)
        }
    }
    OutlinedButton(onClick = { status = ""; measuring = !measuring }) {
        Text(if (measuring) "Stop and clear totals" else "Measure outgoing traffic")
    }
    if (measuring) {
        Text(status)
        Text("Android counters since you tapped Measure. Includes normal activity and can count tunnels twice. These totals cannot identify spyware, destinations or successful delivery. Cleared when this view closes.",
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun MessengerGuardPanel(userId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    var mode by remember(userId) { mutableStateOf(RuleStore.getMode(context)) }
    var selection by remember(userId, mode) { mutableStateOf(RuleStore.getBlocked(context, mode).toSet()) }
    var apps by remember(userId) { mutableStateOf<List<GuardAppIdentity>?>(null) }
    var query by remember(userId) { mutableStateOf("") }
    var notice by remember(userId) { mutableStateOf("") }
    var state by remember { mutableStateOf(GuardService.snapshot()) }
    var filter by remember(userId, mode) { mutableStateOf(GuardFilter.All) }
    var stopping by remember(userId, mode) { mutableStateOf(false) }
    var expected by remember(userId) { mutableStateOf(false) }
    var confirming by remember(userId, mode) { mutableStateOf(false) }
    var generation by remember(userId) { mutableIntStateOf(0) }
    val now = remember(userId, generation) { System.currentTimeMillis() }
    val since = remember(userId, generation) {
        VGuardFirewall.reviewSince(MessengerGuardGate.reviewedAt(context), now)
    }
    val notifications = remember(userId, generation) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true }
            .getOrDefault(false)
    }
    LaunchedEffect(userId, generation) {
        apps = null
        try {
            val found = vGuardRead({ true }) { active ->
                val grant = MessengerHardenedAccess(context)
                val erase = MessengerErasure(context)
                fun allowed() = erase.permitsSessionAccess() && grant.validUntil(userId) != null
                check(allowed())
                guardApps(context, active).also { check(allowed()) }
            }
            apps = found
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { notice = "Unable to list apps. Check Hardened access and try again." }
    }
    LaunchedEffect(userId) {
        while (true) {
            expected = withContext(Dispatchers.IO) { MessengerGuardGate.expected(context, userId) }
            state = GuardService.snapshot()
            delay(1000L)
        }
    }
    val active = state.phase == "ACTIVE" || state.phase == "STARTING"
    val rows = apps.orEmpty()
    val selected = remember(selection, apps) { VGuardFirewall.complete(rows, selection) }
    val suggestion = remember(apps) { VGuardFirewall.proposal(rows) }
    val recent = remember(apps) { rows.count { it.isNew(since, now) } }
    val visible = remember(query, apps, filter, selected) {
        rows.filter { VGuardFirewall.visible(it, filter, selected, since, now) && it.matches(query) }
    }
    // Android consent can close this view. Consent alone never starts or restarts a VPN.
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        notice = if (VpnService.prepare(context) == null) "VPN permission granted. Review and start the rules."
            else "Android did not grant VPN permission."
    }
    fun apply() {
        confirming = false
        try {
            val permission = VpnService.prepare(context)
            if (permission != null) {
                MessengerGuardGate.saveSelection(context, userId, mode, selected)
                consent.launch(permission)
            } else {
                MessengerGuardGate.start(context, userId, mode, selected, now)
                notice = ""
            }
        } catch (_: Exception) {
            notice = "VGuard couldn’t start. Check Hardened access and Android VPN settings, then try again."
        }
    }
    val secure = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    if (stopping) {
        AlertDialog(onDismissRequest = { stopping = false }, properties = secure,
            title = { Text("Leave app blocking off?") },
            text = {
                protectedGuardWindow()
                Text("Selected apps may send queued data and make new connections. This clears the interruption warning and allows Messenger to resume if other Maximum Protection checks pass.")
            },
            confirmButton = {
                Button(onClick = {
                    stopping = false
                    try {
                        MessengerGuardGate.reviewedStop(context, userId)
                        expected = false
                        state = GuardService.snapshot()
                        notice = ""
                    } catch (_: Exception) { notice = "Check Hardened access and try again." }
                }) { Text("Leave off") }
            },
            dismissButton = { TextButton(onClick = { stopping = false }) { Text("Cancel") } })
        return
    }
    if (confirming) {
        AlertDialog(onDismissRequest = { confirming = false }, properties = secure,
            title = { Text("Confirm app blocking") },
            text = {
                protectedGuardWindow()
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Text("This can replace your existing VPN. It can interrupt calls, alerts and essential apps. Never block a service you depend on.")
                        Text("Only these ${selected.size} packages will be blocked. Unselected and newly installed apps can still connect. Existing rules will be replaced.")
                        Text("Access resumes on stop, reboot, VPN loss, service interruption or Hardened expiry. Apps may send queued data then.")
                    }
                    items(selected.sorted()) { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                Button(enabled = selected.isNotEmpty(), onClick = ::apply) { Text("Confirm and continue") }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Back") } })
        return
    }
    AlertDialog(onDismissRequest = onBack, properties = secure, title = { Text("App firewall") },
        text = {
            protectedGuardWindow()
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    VGuardFirewallStatus(userId)
                    if (state.error.isNotBlank()) Text(state.error)
                    if (state.phase == "ACTIVE") {
                        Text("Discarded packets · IPv4 ${state.droppedIPv4} · IPv6 ${state.droppedIPv6}")
                    }
                    Text("Only selected apps in this profile are blocked. This uses Android’s VPN slot. Stopping it restores network access.")
                    if (!notifications) Text("Notifications are off. Check here for interruptions and new apps.")
                    Text("Review the list after a restart or new installation. Open GrapheneOS app settings to change its separate Network permission.",
                        style = MaterialTheme.typography.bodySmall)
                    GuardMeter(userId)
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((value, label) in listOf(RuleStore.MODE_NORMAL to "Normal", RuleStore.MODE_JOURNEY to "Journey")) {
                            OutlinedButton(enabled = value != mode, onClick = { mode = value }) { Text(label) }
                        }
                    }
                    OutlinedTextField(query, { query = it }, label = { Text("Find an installed app") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        GuardFilter.entries.forEach { value ->
                            TextButton(onClick = { filter = value }, enabled = filter != value) { Text(value.title) }
                        }
                    }
                    if (apps != null) {
                        Text("${selected.size} selected · $recent new internet identities")
                        Text("Internet means requested access. New means installed since review, or within seven days on the first check. Apps sharing an Android identity move together.",
                            style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(enabled = suggestion.isNotEmpty(), onClick = {
                            selection = selected + suggestion
                            filter = GuardFilter.Selected
                            query = ""
                            notice = "Draft only. Untick any apps to keep online."
                        }) { Text("Select downloaded internet apps") }
                        Text("Selection skips system apps, shared identities and recognised essential services. Check the list before applying.",
                            style = MaterialTheme.typography.bodySmall)
                        Row {
                            TextButton(onClick = { query = ""; notice = ""; generation++ }) { Text("Refresh") }
                            TextButton(onClick = { selection = emptySet(); filter = GuardFilter.All; notice = "" }) {
                                Text("Clear draft")
                            }
                        }
                    }
                }
                if (apps == null && notice.isEmpty()) item { Text("Loading installed apps…") }
                items(visible, key = { it.uid }) { app ->
                    val checked = selected.containsAll(app.packages)
                    Row(Modifier.fillMaxWidth().clickable {
                        selection = if (checked) selection - app.packages else selection + app.packages
                    }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = checked, onCheckedChange = null)
                        Column {
                            Text(app.label)
                            Text(app.packages.joinToString(", "), style = MaterialTheme.typography.bodySmall)
                            if (app.internet) Text(if (app.isNew(since, now)) "New · internet requested" else "Internet requested",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (visible.isEmpty() && apps != null) item { Text("No matching apps.") }
            }
        },
        confirmButton = {
            Button(enabled = selected.isNotEmpty() && state.phase != "STARTING", onClick = { confirming = true }) {
                Text(if (active) "Review changes" else "Review and start")
            }
        },
        dismissButton = {
            Column {
                if (notice.isNotEmpty()) Text(notice)
                Row {
                    if (expected && state.phase != "STARTING") TextButton(onClick = { stopping = true }) {
                        Text(if (active) "Stop" else "Leave off")
                    }
                    TextButton(onClick = onBack) { Text("Back") }
                }
            }
        })
}
