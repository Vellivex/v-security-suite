package com.vellivex.messenger

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MessengerRelayPanel(link: MessengerNearbyDirect, setupLock: () -> Unit, lockRevision: Int) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { MessengerRelayStore(context) }
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var eligible by remember { mutableStateOf(false) }
    var configured by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var input by remember { mutableStateOf("") }
    var showImport by remember { mutableStateOf(false) }
    var items by remember { mutableStateOf(emptyList<RelayItem>()) }
    var viewing by remember { mutableStateOf<Pair<String, MessengerCipherRelay.Package>?>(null) }
    var remove by remember { mutableStateOf<RelayItem?>(null) }
    var disable by remember { mutableStateOf(false) }
    var pendingToken by remember { mutableStateOf<UUID?>(null) }
    var status by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    fun close() {
        job?.cancel(); link.setRelayEnabled(false); expanded = false; showImport = false
        input = ""; viewing = null; remove = null; disable = false; pendingToken = null; status = ""; items = emptyList()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { close() }
    DisposableEffect(link) { onDispose { job?.cancel(); link.setRelayEnabled(false) } }
    fun act(action: suspend () -> Unit) {
        if (job?.isActive == true) return
        job = scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { status = "Couldn’t complete this relay action. Check the package, space, expiry and App Lock." }
            finally { revision++ }
        }
    }
    LaunchedEffect(expanded, revision, lockRevision) {
        if (!expanded) return@LaunchedEffect
        while (true) {
            try {
                val state = withContext(Dispatchers.IO) {
                    val allowed = store.eligible()
                    val on = store.configured()
                    Triple(allowed, on, if (allowed && on) store.items() else emptyList())
                }
                eligible = state.first; configured = state.second; items = state.third; loaded = true
                if (!eligible || !configured) link.setRelayEnabled(false)
                if (viewing != null && items.none { it.id == viewing?.first }) viewing = null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                loaded = true; configured = withContext(Dispatchers.IO) { store.configured() }; items = emptyList()
                viewing = null; link.setRelayEnabled(false)
                status = "Relay storage cannot be opened. Check this phone’s clock or turn off relay and clear the local queue."
            }
            val expiry = items.minOfOrNull { it.expiresAt } ?: break
            delay((expiry - System.currentTimeMillis()).coerceIn(250L, 60_000L))
        }
    }
    LaunchedEffect(link.relayReceipt, link.relayReady, link.relaySending) {
        val result = link.relayReceipt
        if (result != null && result.token == pendingToken) {
            status = if (result.accepted) "The next phone confirmed it stored a copy. The destination Vault has not confirmed opening it."
                else "The next phone declined the offer."
            pendingToken = null
        } else if (pendingToken != null && (!link.relayReady || !link.relaySending)) {
            pendingToken = null; status = "Package exchange ended before storage was confirmed. Your copy is still here."
        }
    }
    OutlinedButton(onClick = { if (expanded) close() else { loaded = false; expanded = true } }) {
        Text(if (expanded) "Close package relay" else "Offline package relay")
    }
    if (!expanded) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Carry a V Cipher package to another phone. Create it for the intended recipient in V Cipher first. Their offline Vault checks the signature and opens it.")
        Text("A stored package stays encrypted when you close Nearby. Open Nearby and verify a phone each time you want to forward it. Each copy expires within 24 hours and allows up to three nearby hops. Other people control copies they accept.")
        when {
            !loaded -> Text("Checking relay storage…")
            !eligible -> {
                Text("Set up a Messenger App Lock PIN on this phone to keep sealed packages between meetings.")
                OutlinedButton(onClick = setupLock) { Text("Set up App Lock") }
            }
            !configured -> {
                Text("Enable encrypted storage for up to 12 packages. Turning it off, signing out or removing App Lock clears stored copies.")
                Button(onClick = { act { withContext(Dispatchers.IO) { store.enable() }; status = "Encrypted relay storage enabled." } }) {
                    Text("Enable encrypted relay storage")
                }
            }
            else -> {
                OutlinedButton(onClick = { showImport = !showImport; input = "" }) { Text(if (showImport) "Cancel import" else "Import a sealed package") }
                if (showImport) {
                    OutlinedTextField(input, { if (it.length <= MessengerCipherRelay.LIMIT) input = it }, modifier = Modifier.fillMaxWidth(),
                        label = { Text("VCMESSAGE2 package") }, maxLines = 3)
                    Button(enabled = input.isNotBlank(), onClick = {
                        val text = input
                        act {
                            val fresh = withContext(Dispatchers.IO) { store.keep(RelayParcel.originate(text, System.currentTimeMillis())) }
                            input = ""; showImport = false
                            status = if (fresh) "Stored a sealed package." else "This sealed package is already stored."
                        }
                    }) { Text("Store package") }
                }
                if (link.connected && link.relayCapable) {
                    OutlinedButton(onClick = { link.setRelayEnabled(!link.relayEnabled) }) {
                        Text(if (link.relayEnabled) "Stop exchanging with this phone" else "Allow package exchange with this phone")
                    }
                    if (link.relayEnabled && !link.relayReady) Text("Waiting for the other phone to allow package exchange.")
                } else Text(if (link.connected) "This connection supports nearby text. Package exchange needs compatible Messenger versions and Android 10 or later on both phones."
                    else "Start Nearby, connect and verify both fingerprints to offer a stored package.")
                for (item in items) {
                    HorizontalDivider()
                    Text("Package ${item.id.take(12)}", style = MaterialTheme.typography.titleSmall)
                    Text("Vault address on the package · ${item.recipient}")
                    Text("${item.remaining} hops left · expires ${relayTime(item.expiresAt)}", style = MaterialTheme.typography.bodySmall)
                    if (link.relayReady && item.remaining > 0) Button(enabled = !link.relaySending && pendingToken == null,
                        onClick = { val peerAtTap = link.peer; act {
                            val wire = withContext(Dispatchers.IO) { store.get(item.id).onward(System.currentTimeMillis()) }
                            pendingToken = if (peerAtTap != null && peerAtTap == link.peer) link.offerRelay(wire) else null
                            status = if (pendingToken == null) "The verified link changed. Reconnect and try again."
                                else "Offered to the next phone. Waiting for confirmation that it stored a copy."
                        } }) { Text("Offer to this phone") }
                    Row {
                        TextButton(onClick = { act {
                            viewing = withContext(Dispatchers.IO) { item.id to MessengerCipherRelay.inspect(store.get(item.id).sealed) }
                        } }) { Text("Show Vault QR") }
                        TextButton(onClick = { remove = item }) { Text("Remove copy") }
                    }
                }
                if (items.isEmpty()) Text("No stored packages.")
            }
        }
        if (loaded && configured) TextButton(onClick = { disable = true }) { Text("Turn off relay storage") }
        if (status.isNotEmpty()) Text(status)
    }
    val offer = link.relayOffer
    if (offer != null && configured && eligible) key(offer) {
        val parcel = remember(offer) { runCatching { RelayParcel.parse(offer.envelope, System.currentTimeMillis()) }.getOrNull() }
        AlertDialog(onDismissRequest = { link.answerRelay(offer, false) }, title = { Text("Nearby package offer") },
            text = { Text(if (parcel == null) "This package is invalid or expired."
                else "Store this sealed package for destination Vault ${parcel.recipient}? It expires ${relayTime(parcel.expiresAt)} and has ${parcel.remaining} hops left.") },
            confirmButton = { if (parcel != null) TextButton(onClick = {
                if (link.isCurrentRelayOffer(offer)) act {
                    withContext(Dispatchers.IO) { store.keep(parcel) }
                    status = if (link.answerRelay(offer, true)) "Stored a copy and acknowledged the previous phone."
                        else "Stored a copy. The link closed before the acknowledgment."
                }
            }) { Text("Accept and store") } }, dismissButton = {
                TextButton(onClick = { link.answerRelay(offer, false) }) { Text("Decline") }
            })
    }
    viewing?.let { (_, packet) -> AlertDialog(onDismissRequest = { viewing = null }, title = { Text("Scan with the recipient’s Vault") },
        text = { Column { MessengerCipherQrFrames(packet); Text("The offline Vault verifies and decrypts the message. Messenger cannot confirm that step.") } },
        confirmButton = { TextButton(onClick = { viewing = null }) { Text("Close") } }) }
    if (disable || remove != null) AlertDialog(onDismissRequest = { disable = false; remove = null },
        title = { Text(if (disable) "Turn off relay and clear stored packages?" else "Remove this stored copy?") },
        text = { Text("Copies accepted by other phones remain under their control.") }, confirmButton = { TextButton(onClick = {
            val target = remove
            val clearAll = disable
            disable = false; remove = null
            act {
                if (clearAll) {
                    link.setRelayEnabled(false)
                    withContext(Dispatchers.IO) { check(store.clear()) }
                    input = ""; viewing = null; status = "Relay storage is off. Its key and stored packages were removed."
                } else if (target != null) { withContext(Dispatchers.IO) { store.remove(target.id) }; status = "Stored copy removed." }
            }
        }) { Text(if (disable) "Turn off and clear" else "Remove") } },
        dismissButton = { TextButton(onClick = { disable = false; remove = null }) { Text("Cancel") } })
}

private fun relayTime(time: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time))
