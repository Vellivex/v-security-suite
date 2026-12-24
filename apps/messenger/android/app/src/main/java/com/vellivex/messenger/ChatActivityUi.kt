package com.vellivex.messenger

import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun chatActivityStatus(repository: MatrixRepository?, state: MessengerState, list: LazyListState,
    sharing: ChatSharing, exposed: Boolean, lastEditAt: Long, readingAttempt: Int = 0): ChatActivityStatus {
    val focused = LocalWindowInfo.current.isWindowFocused
    val owner = LocalLifecycleOwner.current
    val view = LocalView.current
    val lifecycle by owner.lifecycle.currentStateAsState()
    val account = state.userId ?: return ChatActivityStatus()
    val roomId = state.selectedRoomId ?: return ChatActivityStatus()
    val waiting = state.messages.any { it.waitingForRead } && state.canStartIncomingReading()
    val shareActivity = state.canSend && (sharing.read || sharing.typing)
    if (repository == null || !exposed || !focused || !view.hasWindowFocus() || lifecycle != Lifecycle.State.RESUMED ||
        state.connection != MessengerConnection.Synced || (!shareActivity && !waiting)) return ChatActivityStatus()

    var coverageRevision by remember { mutableIntStateOf(0) }
    val visit = remember(repository, account, roomId, state.selectedRoom?.members, state.selectedRoom?.contactKeyRevision, sharing, coverageRevision) {
        ChatVisit(account, roomId)
    }
    val startedAt = remember(visit) { SystemClock.elapsedRealtime() }
    val messages by rememberUpdatedState(state.messages)
    val editTime by rememberUpdatedState(lastEditAt)
    var status by remember(visit) { mutableStateOf(ChatActivityStatus()) }
    DisposableEffect(visit, owner, view) {
        // Recomposition may be suspended in the background. Revoke the in-flight visit synchronously.
        fun cover() {
            if (visit.visible) { visit.visible = false; coverageRevision++ }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) cover()
        }
        val window = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus -> if (!hasFocus) cover() }
        val tree = view.viewTreeObserver
        owner.lifecycle.addObserver(observer)
        tree.addOnWindowFocusChangeListener(window)
        if (!view.hasWindowFocus() || owner.lifecycle.currentState != Lifecycle.State.RESUMED) cover()
        onDispose {
            visit.visible = false
            owner.lifecycle.removeObserver(observer)
            if (tree.isAlive) tree.removeOnWindowFocusChangeListener(window)
        }
    }
    if (waiting) {
        // Avoid prefetch, scrolling through history, partial slivers and covered windows.
        // Revoke queued work as soon as the visible set changes or the window loses focus.
        LaunchedEffect(visit, list, state.selectedRoom?.contactComparison, readingAttempt) {
            snapshotFlow {
                if (list.isScrollInProgress) emptyList() else {
                    val layout = list.layoutInfo
                    val ids = layout.visibleItemsInfo.filter {
                        readableRow(it.offset, it.size, layout.viewportStartOffset, layout.viewportEndOffset)
                    }.mapNotNullTo(mutableSetOf()) { it.key as? String }
                    visibleTimedTexts(messages, ids)
                }
            }.collectLatest { rows ->
                if (rows.isEmpty()) return@collectLatest
                delay(200)
                if (!visit.visible) return@collectLatest
                try {
                    repository.startVisibleTextTimers(visit, rows)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    // Leave the body covered. Retry only on a new visible batch or an explicit tap.
                }
            }
        }
    }
    if (!shareActivity) return status
    LaunchedEffect(visit) {
        try {
            while (visit.visible) {
                val layout = list.layoutInfo
                val target = if (sharing.read && !list.isScrollInProgress) {
                    val visible = layout.visibleItemsInfo.filter {
                        readableReceiptRow(it.offset, it.size, layout.viewportStartOffset, layout.viewportEndOffset)
                    }.mapNotNullTo(mutableSetOf()) { it.key as? String }
                    visibleReadTarget(messages, visible)
                } else null
                val typing = editTime > startedAt && SystemClock.elapsedRealtime() - editTime < 3_500
                try {
                    status = withTimeoutOrNull(3_000) {
                        repository.updateChatActivity(visit, target, typing, sharing)
                    } ?: ChatActivityStatus()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { status = ChatActivityStatus() }
                delay(1_000)
            }
        } finally {
            visit.visible = false
            withContext(NonCancellable) {
                try { withTimeoutOrNull(2_000) { repository.endChatVisit(visit) } } catch (_: Exception) { }
            }
        }
    }
    return status
}

@Composable
internal fun ChatSharingDialog(setting: ChatSharing, change: suspend (ChatSharing) -> Boolean, close: () -> Unit,
    direct: Boolean = false, group: Boolean = false, eligibleGroup: Boolean = false) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun update(next: ChatSharing) {
        if (busy) return
        busy = true
        scope.launch {
            try { failed = !change(next) } finally { busy = false }
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("Chat privacy") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Members of this chat and the Messenger server can see the read and typing indicators you share from this device.")
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(setting.read, { update(setting.copy(read = it)) }, enabled = !busy)
                Text("Share and show read receipts")
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(setting.typing, { update(setting.copy(typing = it)) }, enabled = !busy)
                Text("Share and show typing indicators")
            }
            if (direct) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(setting.delivery, { update(setting.copy(delivery = it)) }, enabled = !busy)
                    Text("Confirm delivery of new direct texts")
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(setting.attachmentDelivery, { update(setting.copy(attachmentDelivery = it)) }, enabled = !busy)
                    Text("Confirm delivery of new attachments")
                }
                Text("Encrypted confirmations tell your contact when this phone receives a message, even in the background. This can reveal when you’re online. For photos, files and voice notes this confirms message arrival only. It says nothing about downloads, viewing or playback. View-once media is excluded.")
            } else if (group) {
                Text("Tap an underlined status under a message you sent to see who confirmed delivery or shared a read receipt.")
                if (eligibleGroup) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(setting.groupDelivery, { update(setting.copy(groupDelivery = it)) }, enabled = !busy)
                        Text("Confirm delivery of new group texts")
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(setting.groupAttachmentDelivery, { update(setting.copy(groupAttachmentDelivery = it)) }, enabled = !busy)
                        Text("Confirm delivery of new group attachments")
                    }
                    Text("Everyone in this group can see encrypted confirmations from this phone, even in the background. This can reveal when you’re online. The server can see the timing of encrypted events. Only ordinary messages qualify. A confirmation covers arrival, never opening or playback. Check these settings again after a membership change.")
                } else {
                    Text("Delivery confirmations require keys for every member, up to $GROUP_DELIVERY_LIMIT people, with no pending invitations.")
                }
            }
            if (failed) Text("Could not save your settings. Try again.", Modifier.padding(top = 8.dp))
        } }, confirmButton = { TextButton(onClick = close, enabled = !busy) { Text("Done") } })
}

@Composable
internal fun GroupReceiptCaption(account: String, room: MessengerRoom, message: MessengerMessage,
    status: ChatActivityStatus, showReads: Boolean, caption: String, colour: Color) {
    // The dialog takes focus away from the chat. Stop sharing while it is open
    // and retain only the selected row's readers for the lifetime of this view.
    var snapshot by remember(account, room.id, room.members, message.id, showReads) {
        mutableStateOf<Set<String>?>(null)
    }
    val hasReaders = showReads && message.id in status.readCounts
    val available = hasReaders || message.groupDeliveredTo.isNotEmpty()
    val action = if (available) Modifier.clickable(role = Role.Button, onClickLabel = "Show message status") {
        snapshot = if (hasReaders) status.readers(message.id) else emptySet()
    }.padding(vertical = 6.dp) else Modifier
    Text(caption, modifier = action, fontSize = 10.sp, color = colour,
        textDecoration = if (available) TextDecoration.Underline else null)
    val saved = snapshot ?: return
    LifecycleResumeEffect(message.id) { onPauseOrDispose { snapshot = null } }
    val peers = room.activityPeers(account)
    val readers = saved.intersect(peers).sorted()
    val delivered = message.groupDeliveredTo.intersect(peers).sorted()
    if (readers.isEmpty() && delivered.isEmpty()) return
    AlertDialog(onDismissRequest = { snapshot = null }, title = { Text("Message status") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            if (readers.isNotEmpty()) {
                Text("Read by " + readers.size)
                readers.forEach { Text(it) }
                Text("These members shared a read position at or beyond this message.", Modifier.padding(vertical = 8.dp))
            }
            if (delivered.isNotEmpty()) {
                Text("Delivered to " + delivered.size)
                delivered.forEach { Text(it) }
                Text("A device confirmed arrival. Files may still need to download.", Modifier.padding(vertical = 8.dp))
            }
            Text("Confirmations are optional. A missing name does not mean delivery failed.")
        } }, confirmButton = { TextButton(onClick = { snapshot = null }) { Text("Done") } })
}
