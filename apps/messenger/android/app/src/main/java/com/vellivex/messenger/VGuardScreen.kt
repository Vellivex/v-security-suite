// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.activity.compose.LocalActivity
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** Check the IO job AND the live UI generation before each system query and batch step. */
internal suspend fun <T> vGuardRead(
    current: () -> Boolean,
    block: (active: () -> Unit) -> T,
): T = withContext(Dispatchers.IO) {
    val checkpoint = {
        ensureActive()
        if (!current()) throw CancellationException("VGuard is no longer active")
    }
    checkpoint()
    block(checkpoint).also { checkpoint() }
}

/** Local-only. The parent also clears the active tool on expiry, sign out and App Lock. */
@Composable
internal fun VGuardScreen(
    userId: String,
    onBack: () -> Unit,
    accessUntil: (() -> Long?)? = null,
    collect: ((VGuardReport?) -> VGuardReport)? = null,
    observe: ((VGuardSnapshot, Boolean) -> VGuardProbe)? = null,
) {
    val app = LocalContext.current.applicationContext
    key(userId) {
        val access = remember { MessengerHardenedAccess(app) }
        val erasure = remember { MessengerErasure(app) }
        val checkGrant by rememberUpdatedState(accessUntil ?: {
            if (erasure.permitsSessionAccess()) access.validUntil(userId) else null
        })
        val read by rememberUpdatedState(collect)
        val followUp by rememberUpdatedState(observe)
        suspend fun expires(): Long? = withContext(Dispatchers.IO) {
            try {
                checkGrant()?.takeIf { it > System.currentTimeMillis() / 1000L }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
        var foreground by remember { mutableStateOf(false) }
        var allowed by remember { mutableStateOf<Boolean?>(null) }
        var validUntil by remember { mutableLongStateOf(0L) }
        var generation by remember { mutableIntStateOf(0) }
        var firewall by remember { mutableStateOf(false) }
        LifecycleResumeEffect(userId) {
            foreground = true
            onPauseOrDispose {
                generation++
                foreground = false
                allowed = null
                validUntil = 0L
            }
        }
        LaunchedEffect(foreground, generation) {
            while (foreground) {
                val expiry = expires()
                validUntil = expiry ?: 0L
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
            val holder = LocalView.current.parent as? DialogWindowProvider
            DisposableEffect(holder) { holder?.window?.protectVellivexContent(); onDispose {} }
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
                            val opening = generation
                            VGuardReviewPane(
                                userId = userId,
                                current = {
                                    foreground && generation == opening && allowed == true && !firewall &&
                                        validUntil > System.currentTimeMillis() / 1000L
                                },
                                hasAccess = {
                                    foreground && allowed == true && generation == opening &&
                                        expires() != null && foreground && generation == opening && allowed == true
                                },
                                revoke = { if (foreground && generation == opening) allowed = false },
                                observe = followUp,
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
    userId: String,
    current: () -> Boolean,
    hasAccess: suspend () -> Boolean,
    revoke: () -> Unit,
    collect: ((VGuardReport?) -> VGuardReport)?,
    observe: ((VGuardSnapshot, Boolean) -> VGuardProbe)?,
    openFirewall: () -> Unit,
) {
    // Never use saveable state, analytics, clipboard, files, notifications or a shared view model for findings.
    val scope = rememberCoroutineScope()
    val app = LocalContext.current.applicationContext
    val scroll = rememberScrollState()
    var report by remember { mutableStateOf<VGuardReport?>(null) }
    var scannedAt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var checkingList by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var priorityOnly by remember { mutableStateOf(false) }
    val oneRead = remember { Mutex() }
    var watching by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(VGuardHistory()) }
    var lastRead by remember { mutableStateOf("") }
    var gaps by remember { mutableStateOf(emptySet<String>()) }
    var watchFailed by remember { mutableStateOf(false) }
    var watchStart by remember { mutableStateOf<VGuardSnapshot?>(null) }
    val clock = remember { DateTimeFormatter.ofPattern("HH:mm:ss") }
    val rows = remember(report) { report?.findings.orEmpty().sortedBy { it.status.ordinal } }
    val reviews = rows.count { it.status == VGuardStatus.REVIEW }
    val missing = rows.count { it.status == VGuardStatus.UNKNOWN }
    // One worker at a time. The timer lives only in the unlocked, resumed review pane.
    // It never starts a service, persists state or re-runs certificate and hardware checks.
    LaunchedEffect(watching) {
        if (!watching) return@LaunchedEffect
        var baseline = watchStart ?: return@LaunchedEffect
        var iteration = 0
        try {
            while (watching) {
                val probe = oneRead.withLock {
                    if (!hasAccess()) return@LaunchedEffect revoke()
                    vGuardRead({ watching && current() }) { active ->
                        val full = iteration % 3 == 0
                        observe?.invoke(baseline, full) ?: VGuardScanner.followUp(app, baseline, full, active)
                    }
                }
                if (!hasAccess()) return@LaunchedEffect revoke()
                ensureActive()
                if (!watching) break
                baseline = probe.state
                watchStart = probe.state
                lastRead = LocalTime.now().format(clock)
                gaps = probe.state.gaps
                history = history.append(lastRead, probe.changes)
                iteration++
                delay(VGuardWatch.INTERVAL)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            watchFailed = true
            watching = false
        }
    }
    fun scan() {
        if (busy || watching || checkingList) return
        busy = true
        failed = false
        val previous = report
        report = null
        watchStart = null
        watchFailed = false
        lastRead = ""
        gaps = emptySet()
        priorityOnly = false
        scope.launch {
            try {
                val result = oneRead.withLock {
                    if (!hasAccess()) return@launch revoke()
                    vGuardRead(current) { active ->
                        collect?.invoke(previous) ?: VGuardScanner.scan(app, previous, active) { ids ->
                            VGuardIndicators.check(app, ids, active)
                        }
                    }
                }
                if (!hasAccess()) return@launch revoke()
                check(result.findings.isNotEmpty())
                report = result
                watchStart = result.snapshot
                scannedAt = LocalTime.now().format(clock)
                scroll.scrollTo(0)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
    // Keep new alerts visible even when the full scan is scrolled to its last checks.
    // Announce only the count, never package IDs or details in a live region.
    if (history.events.isNotEmpty()) {
        val warnings = history.events.count { it.finding.status == VGuardStatus.REVIEW }
        TextButton(onClick = { scope.launch { scroll.scrollTo(0) } },
            modifier = Modifier.widthIn(max = 660.dp).fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Watch activity · ${history.events.size} changes · $warnings to review",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = if (warnings > 0) VxCoral else VxSky)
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
                history.events.any { it.finding.status == VGuardStatus.REVIEW } -> "Review changes since the scan"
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
            if (checkingList) Text("Checking the signed list. You can scan when the check finishes.",
                color = VxSky, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = ::scan, enabled = !busy && !watching && !checkingList, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (report == null) "Scan this phone" else "Scan again")
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        VGuardMaximumControl(userId, !busy && !checkingList && !watching)
        if (watchStart != null || history.events.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().background(VxPanel, RoundedCornerShape(18.dp)).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Changes while VGuard is open", Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium)
                Text("Optional checks sample screen lock, special access and the active connection about every 5 seconds, and app permissions and updates about every 15 seconds. Short changes can be missed. Leaving VGuard stops checks and clears alerts.",
                    color = VxMuted, style = MaterialTheme.typography.bodyMedium)
                if (watchStart != null) OutlinedButton(onClick = {
                    if (!watching && (checkingList || busy)) return@OutlinedButton
                    watchFailed = false
                    watching = !watching
                }, enabled = watching || (!checkingList && !busy), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (watching) "Stop watching" else "Watch for changes")
                }
                if (watchFailed) Text("Watch interrupted. Check your settings and try again.", color = VxCoral)
                if (lastRead.isNotEmpty()) Text("Last reading · $lastRead", color = VxSky)
                if (gaps.isNotEmpty()) Text("Unavailable · ${gaps.joinToString(", ")}", color = VxMuted)
                if (history.events.isNotEmpty()) {
                    Text("Earlier changes stay here even if a setting changes back. Run a full scan to refresh the results below.",
                        style = MaterialTheme.typography.bodySmall, color = VxMuted)
                    for (event in history.events) {
                        HorizontalDivider(color = VxRaised)
                        Text("${event.time} · ${event.finding.title}", color =
                            if (event.finding.status == VGuardStatus.REVIEW) VxCoral else VxSky,
                            style = MaterialTheme.typography.labelLarge)
                        Text(event.finding.detail, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (history.omitted > 0) Text("Additional events omitted · ${history.omitted}", color = VxMuted)
                    TextButton(onClick = { history = VGuardHistory() }) { Text("Clear changes") }
                }
            }
        }
        if (report != null) {
            if (report?.snapshot != null) Text("Full scan · $scannedAt", style = MaterialTheme.typography.titleMedium)
            if (reviews + missing > 0 && reviews + missing < rows.size) {
                TextButton(onClick = { priorityOnly = !priorityOnly }) {
                    Text(if (priorityOnly) "Show all results" else "Show warnings and gaps only")
                }
            }
            if (rows.any { it.settingsAction != null }) {
                Text("Review several settings with one unlock", fontWeight = FontWeight.SemiBold)
                Text("Use Review in Android, then press Back for the next category. The checklist shows shortcuts only. Private results clear when you leave. Unlock once at the end to scan again. The checklist closes after 10 minutes or when the phone locks.",
                    style = MaterialTheme.typography.bodyMedium, color = VxMuted)
            }
            for (row in rows) {
                if (!priorityOnly || row.status == VGuardStatus.REVIEW || row.status == VGuardStatus.UNKNOWN) {
                    key(row.id) { VGuardRow(row, rows, userId, current) }
                }
            }
            Text("The bundled list comes from Echap’s stalkerware indicators (CC BY 4.0). App identifiers and signing records can be shared or reused.",
                style = MaterialTheme.typography.bodySmall, color = VxMuted)
        }
        HorizontalDivider(color = VxRaised)
        OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy && !watching,
            onClick = { scope.launch { if (hasAccess()) openFirewall() else revoke() } }) {
            Text("App firewall")
        }
        Text("Block selected apps locally. Starting the firewall uses Android’s VPN slot and can replace another VPN. It does not hide your IP address. Scanning leaves the firewall unchanged.",
            style = MaterialTheme.typography.bodyMedium, color = VxMuted)
        VGuardUpdatesPanel(userId = userId, hasAccess = hasAccess, busy = busy || watching,
            onUpdating = { checkingList = it })
    }
}

@Composable
private fun VGuardRow(row: VGuardFinding, rows: List<VGuardFinding>, owner: String, current: () -> Boolean) {
    val context = LocalContext.current
    val host = LocalActivity.current as? MainActivity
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
        val detail = if (row.id == "integrity" && row.detail == VGuardIntegrity.auditorGuide)
            "Use Auditor with a second trusted phone to check verified boot on supported devices, including GrapheneOS Pixels."
        else row.detail
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = VxMuted)
        if (row.id == "integrity") {
            var instructions by remember { mutableStateOf(false) }
            TextButton(onClick = { instructions = !instructions }) {
                Text(if (instructions) "Hide steps" else "Check verified boot with Auditor")
            }
            if (instructions) {
                Text(VGuardIntegrity.auditorGuide)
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
                if (current()) {
                    val steps = VGuardSettingsSteps.start(rows, action)
                    noShortcut = steps == null || host?.vGuardSettings?.start(owner, steps) != true
                }
            }) { Text("Review in Android") }
        }
    }
}
