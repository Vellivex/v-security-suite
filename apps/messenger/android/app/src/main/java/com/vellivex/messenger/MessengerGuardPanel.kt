package com.vellivex.messenger

import android.content.Context
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.vguard.firewall.GuardService
import app.vguard.firewall.RuleStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Every package sharing a UID is shown and selected together. Android routes by UID. */
internal data class GuardAppIdentity(val uid: Int, val label: String, val packages: Set<String>)

private fun guardApps(context: Context): List<GuardAppIdentity> {
    val manager = context.packageManager
    return manager.getInstalledApplications(0)
        .filter { it.uid != context.applicationInfo.uid }
        .groupBy { it.uid }
        .mapNotNull { (uid, apps) ->
            val packages = apps.map { it.packageName }.toSortedSet()
            // Exclude OS identities that cannot be completely resolved.
            if (manager.getPackagesForUid(uid)?.toSet() != packages) return@mapNotNull null
            val label = apps.map { it.loadLabel(manager).toString() }.distinct().sorted().joinToString(" / ")
            GuardAppIdentity(uid, label, packages)
        }.sortedWith(compareBy({ it.label.lowercase() }, { it.uid }))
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

    LaunchedEffect(userId) {
        apps = withContext(Dispatchers.IO) {
            try { guardApps(context) } catch (_: RuntimeException) { null }
        }
        if (apps == null) notice = "Android couldn’t list installed apps. Close VGuard and try again."
    }
    LaunchedEffect(Unit) {
        while (true) {
            state = GuardService.snapshot()
            delay(1000L)
        }
    }

    val active = state.phase == "ACTIVE" || state.phase == "STARTING"
    val available = remember(apps) { apps.orEmpty().flatMap { it.packages }.toSet() }
    val selected = selection.intersect(available)
    val visible = remember(query, apps) {
        apps.orEmpty().filter { app ->
            app.label.contains(query, ignoreCase = true) || app.packages.any { it.contains(query, ignoreCase = true) }
        }
    }
    // Android's consent may cause App Lock to close this screen. The grant alone never starts a VPN.
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        notice = if (VpnService.prepare(context) == null) "VPN permission granted. Tap Start to apply your selection."
            else "Android did not grant VPN permission."
    }
    fun apply() {
        try {
            val permission = VpnService.prepare(context)
            if (permission != null) {
                MessengerGuardGate.saveSelection(context, userId, mode, selected)
                consent.launch(permission)
            } else {
                MessengerGuardGate.start(context, userId, mode, selected)
                notice = ""
            }
        } catch (_: RuntimeException) {
            notice = "VGuard couldn’t start. Check Hardened access and Android VPN settings, then try again."
        }
    }
    AlertDialog(onDismissRequest = onBack, title = { Text("VGuard") },
        text = {
            // One scroll surface keeps Start and Stop reachable on small displays.
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text("Block network access for selected apps on this phone. Starting VGuard can replace your existing VPN. Stopping it restores network access.")
                }
                item {
                    Text("Messenger uses the internet for chat. VGuard discards the selected traffic locally and keeps only totals.")
                }
                item {
                    Text(when (state.phase) {
                        "ACTIVE" -> "Blocking ${state.blockedCount} selected apps · ${state.droppedPackets} packets dropped"
                        "STARTING" -> "Starting blocking…"
                        else -> state.error.ifBlank { "Blocking is off." }
                    }, style = MaterialTheme.typography.titleSmall)
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((value, label) in listOf(RuleStore.MODE_NORMAL to "Normal", RuleStore.MODE_JOURNEY to "Journey")) {
                            OutlinedButton(enabled = value != mode, onClick = { mode = value }) { Text(label) }
                        }
                    }
                }
                item {
                    OutlinedTextField(query, { query = it }, label = { Text("Find an installed app") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    Text("${selected.size} selected. Apps sharing an Android identity are grouped.")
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
                        }
                    }
                }
                if (visible.isEmpty() && apps != null) item { Text("No matching apps.") }
            }
        },
        confirmButton = {
            Button(enabled = selected.isNotEmpty(), onClick = ::apply) {
                Text(if (active) "Apply" else "Start")
            }
        },
        dismissButton = {
            Column {
                if (notice.isNotEmpty()) Text(notice)
                Row {
                    if (active) TextButton(onClick = { MessengerGuardGate.stop(context) }) { Text("Stop") }
                    TextButton(onClick = onBack) { Text("Back") }
                }
            }
        })
}
