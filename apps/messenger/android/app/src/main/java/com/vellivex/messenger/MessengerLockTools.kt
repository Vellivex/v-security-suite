// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** No default action in a preview, isolated test or detached window. */
internal val LocalInstantLock = staticCompositionLocalOf<(() -> Unit)?> { null }

@Composable
internal fun MessengerLockButton() {
    val action = LocalInstantLock.current ?: return
    IconButton(onClick = action, modifier = Modifier.testTag("lock_now")) {
        Icon(Icons.Outlined.Lock, "Lock now and silence alerts", tint = VxBlue)
    }
}

private enum class LockChange(val title: String) {
    Cover("Save decoy PIN"), Clear("Remove decoy PIN"), Immediate("Lock on pause"), Background("Lock on leaving")
}

@Composable
internal fun MessengerLockTools(store: MessengerAppLockStore, owner: String, active: Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var choice by remember { mutableStateOf<LockChange?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var normal by remember { mutableStateOf("") }
    var cover by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    fun clear() { normal = ""; cover = ""; confirm = "" }
    fun select(next: LockChange?) { clear(); choice = next; message = "" }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { clear() }
    val configured = remember(revision) { store.enabled }
    val hasCover = remember(revision) { store.decoyEnabled }
    val immediate = remember(revision) { store.lockOnPause }
    val lock = LocalInstantLock.current
    if (!configured) {
        Text("Turn on App Lock in your profile to use the lock shortcut, instant relock and a decoy PIN.")
        return
    }
    Text("Instant lockdown", style = MaterialTheme.typography.titleMedium)
    Text("Use the padlock in Messages or a chat. This closes the screen, ends active media and silences message and call alerts until your regular PIN unlocks Messenger. Sync can continue.")
    if (lock != null) OutlinedButton(onClick = lock, enabled = !busy) { Text("Lock now") }
    Text(if (immediate) "Messenger locks as soon as it pauses, even for some system prompts."
        else "Messenger covers chats when paused and locks when you leave it or turn the screen off.")
    TextButton(onClick = { select(if (immediate) LockChange.Background else LockChange.Immediate) }, enabled = !busy) {
        Text(if (immediate) "Use normal relock" else "Lock immediately on pause")
    }
    HorizontalDivider()
    Text("Decoy PIN", style = MaterialTheme.typography.titleMedium)
    Text("A separate six-digit PIN opens a read-only inbox of sample notes. It has no access to your chats. Leave it to relock. The regular PIN restores alerts and unlocks your account.")
    Text("This cannot hide that a decoy exists. Android may still show a sync indicator. Once set, the decoy keeps working if your subscription ends. Turning off App Lock removes it.",
        style = MaterialTheme.typography.bodySmall, color = VxMuted)
    if (active) OutlinedButton(onClick = { select(LockChange.Cover) }, enabled = !busy) {
        Text(if (hasCover) "Change decoy PIN" else "Set up decoy PIN")
    } else Text("An active Hardened account is required to set a new decoy PIN.")
    if (hasCover) TextButton(onClick = { select(LockChange.Clear) }, enabled = !busy) { Text("Remove decoy PIN") }
    choice?.let { action ->
        val wait = retrySeconds(store, revision)
        AlertDialog(onDismissRequest = { if (!busy) select(null) },
            title = { Text(action.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (action == LockChange.Immediate) Text("Switching apps or opening a permission prompt may require another unlock. Finish recordings and save work before switching.")
                    if (action == LockChange.Cover) Text("Choose a different PIN from your regular and emergency PINs. PINs entered here cannot trigger deletion.")
                    PinField("Regular App Lock PIN", normal, { normal = it }, !busy && wait == 0L)
                    if (action == LockChange.Cover) {
                        PinField("Decoy PIN", cover, { cover = it }, !busy)
                        PinField("Confirm decoy PIN", confirm, { confirm = it }, !busy)
                    }
                    if (wait > 0L) Text("Try again in $wait seconds.")
                    if (message.isNotEmpty()) Text(message, color = VxCoral)
                }
            },
            dismissButton = { TextButton(onClick = { select(null) }, enabled = !busy) { Text("Cancel") } },
            confirmButton = {
                TextButton(enabled = !busy && wait == 0L && normal.length == 6 &&
                    (action != LockChange.Cover || cover.length == 6 && confirm.length == 6 && active),
                    onClick = {
                        val current = normal
                        val pin = cover
                        val check = confirm
                        clear()
                        busy = true
                        scope.launch {
                            try {
                                val ok = withContext(Dispatchers.IO) {
                                    when (action) {
                                        LockChange.Cover -> MessengerHardenedAccess(context).withValidReceipt(owner) {
                                            store.setCoverPin(current, pin, check)
                                        } == true
                                        LockChange.Clear -> store.removeCoverPin(current)
                                        LockChange.Immediate -> store.setLockOnPause(current, true)
                                        LockChange.Background -> store.setLockOnPause(current, false)
                                    }
                                }
                                revision++
                                if (ok) { select(null); message = "Lock settings saved." }
                                else message = "Check your PINs and access. Use different PINs and try again."
                            } finally { busy = false }
                        }
                    }) { Text("Confirm") }
            })
    }
    if (choice == null && message.isNotEmpty()) Text(message, color = VxBlue)
}

/** In-memory UI only. No real account, repository, avatar, address book or persisted draft. */
private val sampleNotes = listOf(
    "Shopping" to listOf("Bread, milk and coffee", "Pasta, tomatoes and basil", "Washing up liquid"),
    "Weekend" to listOf("Return library books", "Walk by the river", "Collect the bike"),
    "Garden" to listOf("Water the herbs", "Pick up some compost"),
)

@Composable
internal fun CoverInbox(relock: () -> Unit) {
    var selected by remember { mutableStateOf<Int?>(null) }
    var search by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    fun back() {
        when {
            selected != null -> selected = null
            search -> { search = false; query = "" }
            else -> relock()
        }
    }
    BackHandler { back() }
    Surface(Modifier.fillMaxSize().testTag("offline_notes"), color = VxInk) {
        Column(Modifier.systemBarsPadding().imePadding().padding(horizontal = 18.dp).verticalScroll(rememberScrollState())) {
            val entry = selected?.let(sampleNotes::get)
            Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                if (entry != null || search) IconButton(onClick = ::back) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") }
                Text(entry?.first ?: "Messages", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall,
                    color = VxWhite, fontWeight = FontWeight.Bold)
                if (entry == null && !search) IconButton(onClick = { search = true }) { Icon(Icons.Outlined.Search, "Search notes") }
                IconButton(onClick = relock) { Icon(Icons.Outlined.Lock, "Lock", tint = VxBlue) }
            }
            if (entry == null) {
                if (search) OutlinedTextField(query, { query = it.take(80) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Search notes") })
                Text("Saved notes", Modifier.padding(vertical = 14.dp), color = VxMuted)
                var count = 0
                sampleNotes.forEachIndexed { index, (title, lines) ->
                    if (title.contains(query, true) || lines.any { it.contains(query, true) }) {
                        count++
                        Row(Modifier.fillMaxWidth().clickable { selected = index }.padding(vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            VxAvatar(title, title)
                            Column(Modifier.weight(1f)) {
                                Text(title, color = VxWhite, fontWeight = FontWeight.SemiBold)
                                Text(lines.last(), color = VxMuted)
                            }
                        }
                        HorizontalDivider(color = VxRaised)
                    }
                }
                if (count == 0) Text("No matching notes", color = VxMuted)
            } else {
                entry.second.forEach { line ->
                    Box(Modifier.padding(vertical = 5.dp).background(VxPanel, RoundedCornerShape(16.dp)).padding(16.dp)) {
                        Text(line, color = VxWhite)
                    }
                }
            }
        }
    }
}
