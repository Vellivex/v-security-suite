// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val maximumDialog = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)

@Composable
internal fun maximumChosen(): Boolean {
    val app = LocalContext.current.applicationContext
    val revision by VGuardMaximum.revision.collectAsState()
    return remember(app, revision) { VGuardMaximum.selected(app) }
}

@Composable
internal fun MaximumUnavailable(action: String, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, properties = maximumDialog,
        title = { Text("Maximum Protection") },
        text = { Text(action + " is paused on this phone. To continue, turn off Maximum Protection with your regular Messenger PIN.") },
        confirmButton = { TextButton(onClick = close) { Text("Close") } })
}

/** The only automatic refresh runs inside the unlocked, foreground Messenger screen. */
@Composable
internal fun VGuardMaximumStrip(userId: String?, foreground: Boolean) {
    val selected = maximumChosen()
    if (userId == null || !foreground || !selected) return
    val app = LocalContext.current.applicationContext
    var status by remember(userId) { mutableStateOf(MaximumStatus.Unchecked) }
    var review by remember(userId) { mutableStateOf(false) }
    var retry by remember(userId) { mutableIntStateOf(0) }
    LaunchedEffect(userId, retry) {
        var force = retry != 0
        while (isActive) {
            status = withContext(Dispatchers.IO) { VGuardMaximum.status(app, userId) }
            val scope = this
            status = withContext(Dispatchers.IO) {
                VGuardMaximum.refresh(app, userId, force) { scope.isActive }
            }
            force = false
            delay(5000)
        }
    }
    val good = status == MaximumStatus.Active
    Row(Modifier.fillMaxWidth().background(VxPanel).statusBarsPadding().padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(if (good) "Maximum Protection · Messenger" else status.label, Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge, color = if (good) VxSky else VxCoral)
        TextButton(onClick = { review = true }) { Text("Review") }
    }
    if (review) MaximumChoice(userId, false, status, { retry++; review = false }) { review = false }
}

@Composable
internal fun VGuardMaximumControl(userId: String, available: Boolean) {
    val active = maximumChosen()
    var edit by remember(userId) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(VxPanel, RoundedCornerShape(20.dp)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Maximum Protection", Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(if (active) "Selected for this sign-in. Check the status above your inbox before relying on it."
             else "Require verified direct contacts, restrict files and check for other linked phones.",
            color = VxMuted)
        Button(enabled = available, onClick = { edit = true }, modifier = Modifier.fillMaxWidth()) {
            Text(if (active) "Review Maximum Protection" else "Set up Maximum Protection")
        }
        Text("Separate controls", fontWeight = FontWeight.SemiBold, color = VxSky)
        VGuardFirewallStatus(userId)
        Text("Choose apps in App firewall below. Scanning, Watch for changes and list downloads stay optional. On GrapheneOS, review each app’s Network permission in Settings.",
            color = VxMuted, style = MaterialTheme.typography.bodyMedium)
    }
    if (edit) MaximumChoice(userId, !active, null, null) { edit = false }
}

@Composable
private fun MaximumChoice(userId: String, turnOn: Boolean, status: MaximumStatus?,
    retry: (() -> Unit)?, close: () -> Unit) {
    val app = LocalContext.current.applicationContext as MessengerApplication
    val lock = remember(app) { MessengerAppLockStore(app) }
    val hasLock = remember(userId) { lock.historyEnrolment != null }
    var pin by remember(userId, turnOn) { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val wait = retrySeconds(lock, revision)
    val scope = rememberCoroutineScope()
    val active = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val generation = remember { java.util.concurrent.atomic.AtomicLong() }
    val inCall = app.calls.current != null || app.calls.groupCallActive
    LifecycleResumeEffect(userId) {
        active.set(true)
        onPauseOrDispose { active.set(false); generation.incrementAndGet(); pin = ""; error = null }
    }
    AlertDialog(onDismissRequest = { if (!working) close() }, properties = maximumDialog,
        title = { Text("Maximum Protection") },
        text = {
            val holder = LocalView.current.parent as? DialogWindowProvider
            DisposableEffect(holder) { holder?.window?.protectVellivexContent(); onDispose {} }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                if (status != null) {
                    Text(status.label, fontWeight = FontWeight.SemiBold)
                    if (status != MaximumStatus.Active) {
                        Text("Protected sending and new calls are paused. Review linked devices, refresh Hardened access or check the App firewall. Existing messages stay on this phone.")
                        if (retry != null && status != MaximumStatus.Access)
                            TextButton(onClick = retry, enabled = !working) { Text("Check again") }
                    }
                }
                Text("Verified one-to-one text, private notes and relay-only direct calls. Group sending, attachments, forwarding, history transfers and scheduled backups are restricted.")
                Text("A reported headset disconnection ends a direct call. Android may switch audio output before it reports the change.")
                Text("Lock when leaving, hold to read, hide alert previews and block quick replies. Regular account deletion and Start fresh require turning this mode off first.")
                Text("While unlocked, Messenger asks its existing server for linked devices about every four minutes. An extra phone or a check older than five minutes pauses sending. No scan data is sent.")
                Text("This protects this sign-in. It does not protect other apps, certify your phone, start a VPN or end other sessions. Check App firewall separately.")
                if (!turnOn) Text("Turning this off restores your usual settings. Review pending messages and scheduled backups before doing so.")
                when {
                    !hasLock -> Text("Set a regular Messenger PIN in Your profile → App Lock first.")
                    inCall -> Text("End your call first.")
                    else -> {
                        PinField("Regular Messenger PIN", pin, { pin = it; error = null }, !working && wait == 0L)
                        if (wait > 0) Text("Try again in " + wait + " seconds.")
                        error?.let { PinMessage(it) }
                    }
                }
            }
        },
        confirmButton = {
            if (hasLock) Button(enabled = !working && !inCall && pin.length == 6 && wait == 0L, onClick = {
                val epoch = generation.get()
                val entered = pin
                pin = ""
                working = true
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        VGuardMaximum.change(app, userId, entered, turnOn) {
                            active.get() && generation.get() == epoch && scope.isActive && app.repository.state.value.userId == userId &&
                                app.calls.current == null && !app.calls.groupCallActive
                        }
                    }
                    working = false
                    revision++
                    if (ok) {
                        if (turnOn) runCatching { MessengerPrivateClipboard.clearOwned(app) }
                        close()
                    } else error = "Could not change protection. Check the regular PIN, access and sign-in."
                }
            }) { Text(if (turnOn) "Turn on" else "Turn off") }
        },
        dismissButton = { TextButton(onClick = close, enabled = !working) { Text("Close") } })
}
