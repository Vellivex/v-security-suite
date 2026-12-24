// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import android.os.SystemClock
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private val productionUser = Regex("@vx_[0-9a-f]{32}:messenger[.]vellivex[.]com")

// This is only a display filter. MatrixRepository checks the live session origin,
// key comparison, peer, current room and block policy again under the account gate.
internal fun MessengerState.canOpenSealedTexts(origin: String, pinned: Boolean): Boolean {
    val account = userId ?: return false
    val room = selectedRoom ?: return false
    val peer = room.peerId ?: return false
    return pinned && origin == SEALED_ORIGIN && account != peer && productionUser.matches(account) &&
        productionUser.matches(peer) && connection == MessengerConnection.Synced &&
        recovery == MessengerRecovery.Ready && verification == null && !room.isGroup && !room.selfNotes &&
        room.membership == MessengerMembership.Joined && room.encrypted && room.peerVerified &&
        !room.firstContact && !room.contactKeyChanged && !room.contactComparison.requiresCheck
}

internal val PrivateView.canExchange: Boolean
    get() = root.isNotEmpty() && ready && mine == TransparencyStatus.Match &&
        other == TransparencyStatus.Match && status?.ready == true && !status.checkpoint.isNullOrBlank()

internal fun PrivateView.liveOnly(now: Long): PrivateView {
    if (lines.none { it.until <= now }) return this
    return PrivateView(mine, other, size, root, witnessed, ready, status,
        lines.filter { it.until > now }, result)
}

internal fun PrivateView.replaceCovered(expected: PrivateText, next: PrivateText?, now: Long): PrivateView {
    require(expected.coveredId != null && (next == null ||
        !next.own && next.coveredId == null && expected.waitingForRead && next.until <= expected.until))
    val fresh = lines.mapNotNull { if (it === expected) next else it }.filter { it.until > now }
    return PrivateView(mine, other, size, root, witnessed, ready, status, fresh, result)
}

private fun TransparencyStatus.label(): String = when (this) {
    TransparencyStatus.Missing -> "unpublished"
    TransparencyStatus.Revoked -> "revoked"
    TransparencyStatus.Mismatch -> "different key"
    TransparencyStatus.Match -> "key matches"
}

@Composable
internal fun SealedTextsDialog(account: String, room: MessengerRoom, repository: MatrixRepository,
    timer: ChatTimerChoice?, overrideSelected: Boolean, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var active by remember { mutableStateOf(true) }
    var view by remember { mutableStateOf<PrivateView?>(null) }
    var draft by remember { mutableStateOf("") }
    var working by remember { mutableStateOf<PrivateAction?>(null) }
    var confirmation by remember { mutableStateOf<PrivateAction?>(null) }
    var settings by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var checked by remember { mutableStateOf(false) }
    var viewer by remember { mutableStateOf<OpenedLocalText?>(null) }
    var opening by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose {
            active = false
            viewer?.close()
            view = null
            draft = ""
        }
    }

    fun leave() {
        if (!active) return
        active = false
        viewer?.close()
        scope.cancel()
        draft = ""
        view = null
        confirmation = null
        close()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { leave() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { leave() }
    if (!active) return

    suspend fun reveal(expected: PrivateText, onScreen: () -> Boolean) {
        fun permitted() = active && viewer == null && working == null && !settings && confirmation == null &&
            view?.lines?.contains(expected) == true && onScreen()
        if (!permitted() || opening || expected.coveredId == null) return
        val manual = !expected.waitingForRead
        if (manual) opening = true
        var opened: OpenedLocalText? = null
        try {
            val result = repository.openSealedText(account, room, expected, ::permitted)
            opened = result?.viewer
            currentCoroutineContext().ensureActive()
            if (!permitted()) return
            if (result == null) {
                failure = repository.state.value.error ?: "The text may have expired. Check the inbox again."
                draft = ""
                view = null
                return
            }
            view = view?.replaceCovered(expected, result.line, System.currentTimeMillis())
            viewer = opened
            opened = null
        } finally {
            opened?.close()
            if (manual) opening = false
        }
    }

    fun perform(action: PrivateAction) {
        if (!active || working != null || opening || viewer != null) return
        val sending = action == PrivateAction.Send || action == PrivateAction.Retry
        if (sending && (timer == null || overrideSelected || !room.canPost || view?.canExchange != true)) return
        val text = if (action == PrivateAction.Send) draft else ""
        if (action == PrivateAction.Send && (text.isBlank() || text.encodeToByteArray().size > 4096 ||
                messengerTransferName(text) != null)) return
        working = action
        confirmation = null
        failure = null
        if (sending || action == PrivateAction.CloseBox || action == PrivateAction.Withdraw) draft = ""
        scope.launch {
            try {
                val reply = repository.privateAction(account, room, action, text)
                currentCoroutineContext().ensureActive()
                if (!active) return@launch
                view = reply?.liveOnly(System.currentTimeMillis())
                checked = reply != null && (action == PrivateAction.Check || sending || action == PrivateAction.Discard)
                if (reply == null) {
                    draft = ""
                    failure = repository.state.value.error ?: "Could not verify this conversation. Check the key log again."
                } else if (!reply.canExchange) draft = ""
                if (action == PrivateAction.Check || action == PrivateAction.Invite) settings = false
            } finally {
                working = null
            }
        }
    }
    // Opening only reads the public log. Every mutation requires a separate tap.
    LaunchedEffect(Unit) { perform(PrivateAction.Inspect) }
    val expiry = view?.lines?.minOfOrNull { it.until }
    LaunchedEffect(expiry) {
        if (expiry == null || expiry == Long.MAX_VALUE) return@LaunchedEffect
        val start = System.currentTimeMillis()
        val tick = SystemClock.elapsedRealtime()
        var previous = start
        while (true) {
            val now = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime() - tick
            val remaining = expiry - now
            if (remaining <= 0L) break
            if (now < previous || elapsed < 0L || elapsed >= expiry - start) {
                leave()
                return@LaunchedEffect
            }
            previous = now
            delay(minOf(remaining, 250L))
        }
        view = view?.liveOnly(System.currentTimeMillis())
    }
    Dialog(onDismissRequest = { leave() }, properties = DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false,
        dismissOnClickOutside = false, decorFitsSystemWindows = false)) {
        // Do not put a composer value or its text selection into Android saved state.
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            val focus = LocalFocusManager.current
            Surface(Modifier.fillMaxSize().semantics { paneTitle = "Sealed texts" }, color = VxInk) {
                Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Sealed texts", style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.semantics { heading() })
                            Text(room.title, color = VxBlue, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        TextButton(onClick = { leave() }) { Text("Done") }
                    }
                    val pending = confirmation
                    val current = view
                    val reader = viewer
                    fun choose(action: PrivateAction) {
                        if (working != null || !active || opening || viewer != null) return
                        focus.clearFocus()
                        when (action) {
                            PrivateAction.Publish, PrivateAction.Withdraw, PrivateAction.Invite,
                            PrivateAction.Discard, PrivateAction.CloseBox -> confirmation = action
                            else -> perform(action)
                        }
                    }
                    when {
                        reader != null -> SealedReader(reader) { reader.close(); viewer = null }
                        pending != null -> key(pending) {
                            SealedConfirmation(pending, account, room.title, { confirmation = null }) { perform(pending) }
                        }
                        working != null -> {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("Checking securely…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                        current == null || current.root.isEmpty() -> {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                Text(failure ?: current?.result ?: "Opening the signed key log…",
                                    color = if (failure != null) VxCoral else VxMuted,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                if (failure != null || current != null) {
                                    Button(onClick = { choose(PrivateAction.Inspect) }) { Text("Check key log") }
                                    if (failure != null) TextButton(onClick = { choose(PrivateAction.CloseBox) }) {
                                        Text("Close mailbox")
                                    }
                                }
                            }
                        }
                        settings || !current.canExchange -> SealedSetup(current, ::choose) { settings = false }
                        else -> SealedThread(current, room.title, checked, timer, overrideSelected, room.canPost,
                            draft, { draft = it }, ::choose, ::reveal) {
                                if (!opening) { focus.clearFocus(); settings = true }
                            }
                    }
                }
            }
        }
    }
}

@Composable
private fun SealedConfirmation(action: PrivateAction, account: String, name: String,
    cancel: () -> Unit, accept: () -> Unit) {
    val (title, body, button) = when (action) {
        PrivateAction.Publish -> Triple("Publish your key?",
            "Vellivex will permanently publish hashes of your account ID and current public identity key. " +
                "Anyone can download this history. Someone who knows your ID can link entries and see key changes. " +
                "Revoking later adds a record. It cannot erase these hashes. This is optional.",
            "Publish hashes publicly")
        PrivateAction.Withdraw -> Triple("Revoke your published key?",
            "This adds a permanent public revocation record to your account history. All previous hashes stay public. " +
                "Sealed texts with every contact pause until you publish again. Mailboxes stay open.",
            "Publish revocation")
        PrivateAction.Invite -> Triple("Share your mailbox?",
            "An encrypted setup message goes to $name in your usual chat. The server sees the accounts, room and time. " +
                "Your contact can send sealed texts to this mailbox. Both phones must share once.",
            "Share mailbox")
        PrivateAction.Discard -> Triple("Discard the pending text?",
            "The mailbox might already have received it. Discarding removes your pending copy and cannot recall a delivery.",
            "Discard pending text")
        PrivateAction.CloseBox -> Triple("Close your mailbox?",
            "This stops deliveries to this mailbox and removes waiting messages and your pending copy. " +
                "Earlier messages on either phone and your published key history remain. Automatic delivery can set up a new mailbox.",
            "Close mailbox")
        else -> error("Unexpected confirmation")
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        if (action == PrivateAction.Publish || action == PrivateAction.Withdraw) {
            Text("Your account", color = VxMuted)
            Text(account, fontFamily = FontFamily.Monospace)
        }
        Text(body)
        if (action == PrivateAction.Publish) Text("The log has no independent witness.", color = VxMuted)
        Button(onClick = accept) { Text(button) }
        TextButton(onClick = cancel) { Text("Cancel") }
    }
}

@Composable
private fun SealedSetup(view: PrivateView, choose: (PrivateAction) -> Unit, back: () -> Unit) {
    val box = view.status
    val mine = view.mine
    val other = view.other
    val matched = mine == TransparencyStatus.Match && other == TransparencyStatus.Match
    val canInvite = view.ready && mine == TransparencyStatus.Match &&
        (matched || other == TransparencyStatus.Missing) && box?.revoking != true
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        view.result?.let { SealedNotice(it) }
        if (view.canExchange) Button(onClick = back) { Text("Back to sealed texts") }
        Text("Key transparency", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
        Text("You · " + mine.label() + "\nContact · " + other.label(),
            color = if (mine == TransparencyStatus.Mismatch || other == TransparencyStatus.Mismatch) VxCoral else VxBlue)
        if (mine == TransparencyStatus.Mismatch || other == TransparencyStatus.Mismatch) {
            Text("A key differs from the public log. Check both phones in person before making any changes.")
        }
        if (!view.ready) Text("Open Contact security code, compare both phones in person and save the result.")
        Text("Each phone checks the signed history and compares it with the other phone when exchanging sealed texts." +
            if (view.witnessed) "" else " There is no independent witness.", color = VxMuted)
        if (mine != TransparencyStatus.Match) {
            Text("Both of you must opt in. Publishing puts account and key hashes in permanent public history.")
            Button(onClick = { choose(PrivateAction.Publish) }) { Text("Review publication") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { choose(PrivateAction.Inspect) }) { Text("Check key log") }
            if (mine == TransparencyStatus.Match || mine == TransparencyStatus.Mismatch) {
                TextButton(onClick = { choose(PrivateAction.Withdraw) }) { Text("Revoke my key") }
            }
        }
        HorizontalDivider()
        Text("Private mailbox", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
        Text(when {
            box?.revoking == true -> "Closing was interrupted. Close your mailbox again to finish."
            box?.ready == true -> "Both mailboxes shared."
            box?.local == true -> "Yours is shared. Ask your contact to share, then check the inbox."
            box?.remote == true -> "Your contact has shared. Share your mailbox next."
            else -> "Share once from each phone, then check the inbox on both."
        })
        Text("Setup identifies both accounts. Sealed texts go without an account login on the send request. " +
            "The service can still see IP addresses, timing, size and the destination mailbox. " +
            "Pickup is manual. Uncollected texts expire after 7 days.", color = VxMuted)
        if (canInvite && box?.local != true) {
            Button(onClick = { choose(PrivateAction.Invite) }) { Text("Share mailbox") }
        }
        if (view.ready && matched && box?.revoking != true) {
            Button(onClick = { choose(PrivateAction.Check) }) { Text("Check inbox") }
        }
        if (canInvite && box?.local == true) {
            TextButton(onClick = { choose(PrivateAction.Invite) }) { Text("Share mailbox again") }
        }
        if (box != null) {
            TextButton(onClick = { choose(PrivateAction.CloseBox) }) { Text("Close mailbox") }
        }
        HorizontalDivider()
        Text("Signed log · " + view.size + " entries", color = VxMuted)
        Text(view.root, color = VxMuted, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SealedNotice(value: String) {
    Text(value, color = VxBlue, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun SealedThread(view: PrivateView, name: String, checked: Boolean, timer: ChatTimerChoice?,
    overrideSelected: Boolean, canPost: Boolean, draft: String, edit: (String) -> Unit,
    choose: (PrivateAction) -> Unit, reveal: suspend (PrivateText, () -> Boolean) -> Unit,
    settings: () -> Unit) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val allowed = timer != null && !overrideSelected && canPost
    val bytes = draft.encodeToByteArray().size
    val packageText = messengerTransferName(draft) != null
    val invalid = bytes > 4096 || packageText
    // Keep controls reachable on small screens and with large accessibility fonts.
    // A new view reads from the top, with the most recent messages first.
    LazyColumn(Modifier.fillMaxWidth(), state = list, contentPadding = PaddingValues(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { choose(PrivateAction.Check) }) { Text("Check inbox") }
                OutlinedButton(onClick = settings) { Text("Keys and mailbox") }
            }
        }
        item {
            view.result?.let { SealedNotice(it) }
            Text("Manual pickup only. The service sees the mailbox, IP addresses, size and timing." +
                if (view.witnessed) "" else " The key log has no independent witness.",
                style = MaterialTheme.typography.bodySmall, color = VxMuted)
        }
        item {
            Text(when {
                overrideSelected -> "A one-off timer is set for your next regular text. Clear it before sending here."
                !canPost -> "Sending is unavailable in this chat."
                timer == null -> "Waiting for the disappearing message timer."
                timer.duration != null -> "Disappearing texts · " + timer.duration.label
                else -> "Disappearing texts off"
            }, color = VxMuted)
            if (view.status?.pending == true) {
                Text("A pending text may have reached the mailbox. Retry sends the same sealed copy.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(enabled = allowed, onClick = { choose(PrivateAction.Retry) }) { Text("Retry") }
                    TextButton(onClick = { choose(PrivateAction.Discard) }) { Text("Discard") }
                }
            } else {
                PrivateClipboardProvider {
                    OutlinedTextField(value = draft, onValueChange = { if (it.length <= 8192) edit(it) },
                        label = { Text("Sealed text") }, enabled = allowed, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                        isError = invalid, maxLines = 5, supportingText = {
                            Text(when {
                                packageText -> "Text only. Remove the transfer link."
                                bytes > 4096 -> "Too long. Use at most 4096 bytes."
                                else -> "Drafts clear on exit. No ordinary copy is sent."
                            })
                        })
                }
                Button(onClick = { choose(PrivateAction.Send) }, enabled = allowed && draft.isNotBlank() && !invalid) {
                    Text("Send sealed text")
                }
            }
        }
        item {
            HorizontalDivider()
            Text("Recent sealed texts", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 8.dp).semantics { heading() })
            if (view.lines.isEmpty()) Text(if (checked) "No texts to display." else "Check the inbox to read texts.",
                color = VxMuted)
        }
        itemsIndexed(view.lines.asReversed(), key = { index, line -> line.coveredId ?: "visible-$index" }) { _, line ->
            if (line.until > System.currentTimeMillis()) {
                Surface(color = if (line.own) VxRaised else VxPanel, shape = MaterialTheme.shapes.medium) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(if (line.own) "You" else name, color = VxBlue, fontWeight = FontWeight.SemiBold)
                        val id = line.coveredId
                        if (id == null) HeldMessage(line.text) { Text(line.text) } else {
                            // LazyColumn may precompose items outside the actual viewport.
                            // Only start an after-reading countdown once the row is in view.
                            val visible = remember(list,id) {
                                derivedStateOf { list.layoutInfo.visibleItemsInfo.any { it.key == id } }
                            }
                            if (line.waitingForRead) {
                                Text("Timed text", color = VxMuted)
                                if (visible.value) LaunchedEffect(line) { reveal(line) { visible.value } }
                            } else {
                                Button(onClick = {
                                    focus.clearFocus()
                                    scope.launch { reveal(line) { visible.value } }
                                }) { Text("Open once") }
                            }
                        }
                        if (line.until != Long.MAX_VALUE) {
                            val whenDue = remember(line.until) {
                                java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                                    java.text.DateFormat.MEDIUM).format(java.util.Date(line.until))
                            }
                            Text("Expires $whenDue", color = VxMuted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SealedReader(viewer: OpenedLocalText, finish: () -> Unit) {
    DisposableEffect(viewer) { onDispose { viewer.close() } }
    var remaining by remember(viewer) {
        mutableLongStateOf(viewer.remaining(System.currentTimeMillis(), SystemClock.elapsedRealtime()))
    }
    LaunchedEffect(viewer) {
        while (remaining > 0 && !viewer.closed.value) {
            delay(minOf(remaining, 150L))
            remaining = viewer.remaining(System.currentTimeMillis(), SystemClock.elapsedRealtime())
        }
        finish()
    }
    val body = viewer.read(System.currentTimeMillis(), SystemClock.elapsedRealtime()) ?: return
    Text("Closes in " + ((remaining + 999L) / 1000L) + " s",
        style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    LinearProgressIndicator(progress = { remaining.toFloat() / viewer.duration }, modifier = Modifier.fillMaxWidth())
    Button(onClick = finish) { Text("Close and hide") }
    if (LocalHoldToRead.current) HeldMessage(viewer) { Text(body) }
    else Text(body, modifier = Modifier.verticalScroll(rememberScrollState()))
}
