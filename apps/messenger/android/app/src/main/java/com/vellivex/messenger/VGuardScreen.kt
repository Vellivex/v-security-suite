// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** Local-only. The parent also clears the active tool on expiry, sign out and App Lock. */
@Composable
internal fun VGuardScreen(
    userId: String,
    onBack: () -> Unit,
    accessUntil: (() -> Long?)? = null,
    collect: ((VGuardReport?) -> VGuardReport)? = null,
) {
    val app = LocalContext.current.applicationContext
    key(userId) {
        val access = remember { MessengerHardenedAccess(app) }
        val erasure = remember { MessengerErasure(app) }
        val checkGrant by rememberUpdatedState(accessUntil ?: {
            if (erasure.permitsSessionAccess()) access.validUntil(userId) else null
        })
        val read by rememberUpdatedState(collect ?: { old: VGuardReport? ->
            VGuardScanner.scan(app, old) { ids -> VGuardIndicators.check(app, ids) }
        })
        suspend fun expires(): Long? = withContext(Dispatchers.IO) {
            try {
                checkGrant()?.takeIf { it > System.currentTimeMillis() / 1000L }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
        var foreground by remember { mutableStateOf(false) }
        var allowed by remember { mutableStateOf<Boolean?>(null) }
        var generation by remember { mutableIntStateOf(0) }
        var firewall by remember { mutableStateOf(false) }
        LifecycleResumeEffect(userId) {
            foreground = true
            onPauseOrDispose {
                generation++
                foreground = false
                allowed = null
            }
        }
        LaunchedEffect(foreground, generation) {
            while (foreground) {
                val expiry = expires()
                allowed = expiry != null
                if (expiry == null) {
                    firewall = false
                    break
                }
                delay((expiry * 1000L - System.currentTimeMillis()).coerceIn(1L, 5000L))
            }
        }
        if (foreground && allowed == true && firewall) {
            MessengerGuardPanel(userId) { firewall = false }
        } else Dialog(onDismissRequest = onBack, properties = DialogProperties(
            usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn
        )) {
            CompositionLocalProvider(LocalContentColor provides VxWhite) {
                Column(Modifier.fillMaxSize().background(VxInk).safeDrawingPadding(),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.widthIn(max = 660.dp).fillMaxWidth().padding(horizontal = 16.dp)
                        .heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("VGuard", Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = onBack) { Text("Back") }
                    }
                    HorizontalDivider(color = VxRaised)
                    when (allowed) {
                        null -> Text("Checking Hardened access…", Modifier.padding(24.dp))
                        false -> Text("Hardened access required", Modifier.padding(24.dp))
                        true -> if (foreground) key(generation) {
                            VGuardReviewPane(
                                hasAccess = { foreground && allowed == true && expires() != null },
                                revoke = { allowed = false },
                                collect = read, openFirewall = { firewall = true },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VGuardReviewPane(
    hasAccess: suspend () -> Boolean,
    revoke: () -> Unit,
    collect: (VGuardReport?) -> VGuardReport,
    openFirewall: () -> Unit,
) {
    // Never use saveable state, analytics, clipboard, files, notifications or a shared view model for findings.
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    var report by remember { mutableStateOf<VGuardReport?>(null) }
    var scannedAt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var priorityOnly by remember { mutableStateOf(false) }
    val rows = remember(report) { report?.findings.orEmpty().sortedBy { it.status.ordinal } }
    val reviews = rows.count { it.status == VGuardStatus.REVIEW }
    val missing = rows.count { it.status == VGuardStatus.UNKNOWN }
    fun scan() {
        if (!busy) {
            busy = true
            failed = false
            val previous = report
            report = null
            priorityOnly = false
            scope.launch {
                try {
                    if (!hasAccess()) revoke() else {
                        val result = withContext(Dispatchers.IO) { collect(previous) }
                        if (!hasAccess()) revoke() else {
                            check(result.findings.isNotEmpty())
                            report = result
                            scannedAt = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
                            scroll.scrollTo(0)
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed = true }
                finally { busy = false }
            }
        }
    }
    Column(Modifier.widthIn(max = 660.dp).fillMaxWidth().verticalScroll(scroll).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.fillMaxWidth().background(VxPanel, RoundedCornerShape(20.dp)).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(when {
                busy -> "Checking this phone…"
                failed -> "Scan interrupted"
                report == null -> "Phone and network check"
                missing == rows.size -> "No checks completed"
                reviews == 1 -> "1 item to review"
                reviews > 1 -> "$reviews items to review"
                else -> "No warnings in completed checks"
            }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            if (report != null) {
                Text("$scannedAt · $missing not checked · ${rows.size} results", color = VxSky)
            } else if (failed) {
                Text("No result is available. Try again or review your security settings manually.", color = VxCoral)
            } else {
                Text("Compare apps visible in this Android profile with known stalkerware indicators. Review sensitive access, phone protection and the current connection.", color = VxMuted)
            }
            Text("Checks stay on this phone. Leaving the screen clears results. A scan cannot rule out spyware, inspect other profiles or prove a network is safe.",
                style = MaterialTheme.typography.bodyMedium, color = VxMuted)
            Button(onClick = ::scan, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (report == null) "Scan this phone" else "Scan again")
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (report != null) {
            if (reviews + missing > 0 && reviews + missing < rows.size) {
                TextButton(onClick = { priorityOnly = !priorityOnly }) {
                    Text(if (priorityOnly) "Show all results" else "Show warnings and gaps only")
                }
            }
            for (row in rows) {
                if (!priorityOnly || row.status == VGuardStatus.REVIEW || row.status == VGuardStatus.UNKNOWN) {
                    key(row.id) { VGuardRow(row) }
                }
            }
            Text("The reference list comes from Echap’s stalkerware indicators (CC BY 4.0). It is updated with Messenger releases. App identifiers and signing records can be shared or reused.",
                style = MaterialTheme.typography.bodySmall, color = VxMuted)
        }
        HorizontalDivider(color = VxRaised)
        OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy,
            onClick = { scope.launch { if (hasAccess()) openFirewall() else revoke() } }) {
            Text("App firewall")
        }
        Text("Block selected apps locally. Starting the firewall uses Android’s VPN slot and can replace another VPN. It does not hide your IP address. Scanning leaves the firewall unchanged.",
            style = MaterialTheme.typography.bodyMedium, color = VxMuted)
    }
}

@Composable
private fun VGuardRow(row: VGuardFinding) {
    val context = LocalContext.current
    var noShortcut by remember { mutableStateOf(false) }
    val (label, tint) = when (row.status) {
        VGuardStatus.REVIEW -> "Review" to VxCoral
        VGuardStatus.UNKNOWN -> "Not checked" to VxMuted
        VGuardStatus.OK -> "Checked" to VxBlue
        VGuardStatus.INFO -> "Information" to VxSky
    }
    Column(Modifier.fillMaxWidth().background(VxPanel, RoundedCornerShape(16.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = tint)
        Text(row.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text(row.detail, style = MaterialTheme.typography.bodyMedium, color = VxMuted)
        if (row.id == "integrity") {
            var instructions by remember { mutableStateOf(false) }
            TextButton(onClick = { instructions = !instructions }) {
                Text(if (instructions) "Hide steps" else "Check verified boot with Auditor")
            }
            if (instructions) {
                Text("1. On another trusted Android device, open Auditor and choose Auditor.")
                Text("2. On this supported phone, choose Auditee. Scan the challenge shown by the other device.")
                Text("3. Tap the challenge on the other device, scan this phone’s reply and read the result there. Repeat with the same trusted device to check continuity.")
                Text("Messenger receives no results. The first pairing alone cannot establish a clean phone. Opening Auditor clears this scan.", color = VxMuted)
                if (noShortcut) Text("The built-in Auditor shortcut is unavailable. Open the trusted Auditor app manually.", color = VxSky)
                else OutlinedButton(onClick = {
                    try {
                        // Only offer the preinstalled GrapheneOS app. Pass no
                        // extras, account details or scan evidence to another app.
                        val manager = context.packageManager
                        val packageName = "app.attestation.auditor"
                        val launch = requireNotNull(manager.getLaunchIntentForPackage(packageName))
                        val target = requireNotNull(manager.resolveActivity(launch,
                            PackageManager.MATCH_SYSTEM_ONLY)?.activityInfo)
                        check(target.packageName == packageName && target.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
                        context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                            .setClassName(packageName, target.name))
                    } catch (_: Exception) { noShortcut = true }
                }) { Text("Open built-in Auditor") }
            }
        }
        row.settingsAction?.let { action ->
            if (noShortcut) {
                Text("Open Android settings and search for ${row.title}.", color = VxSky)
            } else TextButton(onClick = {
                try {
                    val intent = Intent(action)
                    val target = requireNotNull(context.packageManager.resolveActivity(intent,
                        PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY)?.activityInfo)
                    check(target.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
                    context.startActivity(intent.setClassName(target.packageName, target.name))
                } catch (_: Exception) { noShortcut = true }
            }) { Text("Review in Android") }
        }
    }
}
