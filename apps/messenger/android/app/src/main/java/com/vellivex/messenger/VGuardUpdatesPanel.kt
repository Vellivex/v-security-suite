// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The parent destroys this whole panel, including text input, on pause, lock or loss of access. */
@Composable
internal fun VGuardUpdatesPanel(userId: String, hasAccess: suspend () -> Boolean, busy: Boolean, onUpdating: (Boolean) -> Unit) {
    val app = LocalContext.current.applicationContext
    val access by rememberUpdatedState(hasAccess)
    val scope = rememberCoroutineScope()
    val occupied by rememberUpdatedState(busy)
    var checked by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(false) }
    var updating by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var list by remember { mutableStateOf<VGuardReference?>(null) }
    var domain by remember { mutableStateOf("") }
    var match by remember { mutableStateOf<String?>(null) }
    var typing by remember { mutableStateOf(false) }

    suspend fun update(automatic: Boolean, toggle: Boolean = false) {
        if (updating || occupied) return
        updating = true
        onUpdating(true)
        try {
            if (!access() || occupied) return
            if (toggle) {
                val turnOn = !enabled
                withContext(Dispatchers.IO) { VGuardUpdates.set(app, userId, if (turnOn) 0L else null) }
                if (!access()) return
                enabled = turnOn
                if (!turnOn) {
                    notice = "Automatic updates are off."
                    return
                }
            }
            notice = "Checking the signed list…"
            val was = list?.serial
            val result = VGuardUpdates.gated(access = { access() }, fetch = {
                if (automatic) withContext(Dispatchers.IO) {
                    check(VGuardUpdates.read(app, userId) != null)
                    VGuardUpdates.set(app, userId, System.currentTimeMillis())
                }
                check(access())
                VGuardUpdates.download()
            }, commit = { data ->
                withContext(Dispatchers.IO) {
                    val ctx = currentCoroutineContext()
                    VGuardFeed.install(app, data) { ctx.ensureActive() }
                }
            })
            list = result
            match = null
            notice = if (was == result.serial) "Signed list verified. No newer revision was returned."
                else "Signed list updated. Scan again to use it in your report."
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            if (toggle && access()) enabled = withContext(Dispatchers.IO) { VGuardUpdates.read(app, userId) != null }
            notice = "Could not complete the request. Check the update setting and list date."
        }
        finally { updating = false; onUpdating(false) }
    }

    LaunchedEffect(userId) {
        if (!access()) return@LaunchedEffect
        val (source, previous) = withContext(Dispatchers.IO) {
            val data = try { VGuardFeed.local(app) } catch (_: Exception) { null }
            data to VGuardUpdates.read(app, userId)
        }
        if (!access()) return@LaunchedEffect
        list = source
        enabled = previous != null
        checked = true
        if (VGuardUpdates.due(previous, System.currentTimeMillis())) update(true)
    }

    HorizontalDivider(color = VxRaised)
    Text("Check a domain offline", style = MaterialTheme.typography.titleMedium)
    Text("Enter a hostname only. VGuard checks an exact match against known websites and service domains without visiting them. Never enter a private link or a password.",
        style = MaterialTheme.typography.bodyMedium, color = VxMuted)
    OutlinedTextField(value = domain, onValueChange = {
        if (it.length <= 254) domain = it else domain = ""
        match = null
    }, label = { Text("Hostname") }, placeholder = { Text("example.org") },
        singleLine = true, enabled = !typing, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !typing && !updating && domain.isNotEmpty() && list != null, onClick = {
            typing = true
            scope.launch {
                try {
                    if (!access()) return@launch
                    val value = list?.domain(domain)
                    if (!access()) return@launch
                    match = when (value) {
                        true -> "Review this name. It appears in the historical reference list. Shared sites and reassigned names can match. This alone does not establish monitoring."
                        false -> "No exact match. This does not establish that the site or device is safe."
                        null -> "Enter an ASCII hostname such as example.org, without a scheme, port or path."
                    }
                } finally { typing = false }
            }
        }) { Text("Check offline") }
        TextButton(enabled = !typing && domain.isNotEmpty(), onClick = { domain = ""; match = null }) { Text("Clear") }
    }
    match?.let { Text(it, color = VxWhite) }

    HorizontalDivider(color = VxRaised)
    Text("Signed reference list", style = MaterialTheme.typography.titleMedium)
    val ref = list
    if (ref != null) {
        Text(ref.label + "\n" + ref.rules.packages.size + " app IDs · " + ref.rules.fingerprints.size +
            " signing fingerprints · " + ref.domains.size + " domain hashes", color = VxSky)
        if (!ref.current(VGuardFeed.today())) {
            Text("Historical copy only. Check the date and try an update.", color = VxCoral)
        }
    } else if (checked) Text("No verified reference list available. Update Messenger.", color = VxCoral)
    Text("Updates are optional. GitHub sees your IP address and the request for a public list. No account, search, app list or findings are sent. Automatic checks run when VGuard opens, at most daily for this sign-in.",
        color = VxMuted, style = MaterialTheme.typography.bodyMedium)
    val ready = checked && !busy && !updating && !typing
    OutlinedButton(enabled = ready, onClick = { scope.launch { update(false) } }, modifier = Modifier.fillMaxWidth()) {
        Text("Check for updates now")
    }
    TextButton(enabled = ready, onClick = {
        scope.launch { update(true, toggle = true) }
    }) { Text(if (enabled) "Turn off automatic updates" else "Enable automatic updates") }
    if (notice.isNotEmpty()) Text(notice, color = VxSky)
}
