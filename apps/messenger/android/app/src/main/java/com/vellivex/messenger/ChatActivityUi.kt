package com.vellivex.messenger

import android.os.SystemClock
import android.view.ViewTreeObserver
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun chatActivityStatus(repository: MatrixRepository?, state: MessengerState, list: LazyListState,
    sharing: ChatSharing, exposed: Boolean, lastEditAt: Long): ChatActivityStatus {
    val focused = LocalWindowInfo.current.isWindowFocused
    val owner = LocalLifecycleOwner.current
    val view = LocalView.current
    val lifecycle by owner.lifecycle.currentStateAsState()
    val account = state.userId ?: return ChatActivityStatus()
    val roomId = state.selectedRoomId ?: return ChatActivityStatus()
    if (repository == null || !exposed || !focused || !view.hasWindowFocus() || lifecycle != Lifecycle.State.RESUMED || !state.canSend ||
        state.connection != MessengerConnection.Synced || (!sharing.read && !sharing.typing)) return ChatActivityStatus()

    var coverageRevision by remember { mutableIntStateOf(0) }
    val visit = remember(repository, account, roomId, sharing, coverageRevision) { ChatVisit(account, roomId) }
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
    LaunchedEffect(visit) {
        try {
            while (visit.visible) {
                val layout = list.layoutInfo
                val visible = layout.visibleItemsInfo.filter {
                    it.offset + it.size in (layout.viewportStartOffset + 1)..layout.viewportEndOffset
                }.mapNotNullTo(mutableSetOf()) { it.key as? String }
                val target = if (sharing.read) visibleReadTarget(messages, visible) else null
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
internal fun ChatSharingDialog(setting: ChatSharing, change: suspend (ChatSharing) -> Boolean, close: () -> Unit, direct: Boolean = false) {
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
            }
            if (failed) Text("Could not save your settings. Try again.", Modifier.padding(top = 8.dp))
        } }, confirmButton = { TextButton(onClick = close, enabled = !busy) { Text("Done") } })
}
