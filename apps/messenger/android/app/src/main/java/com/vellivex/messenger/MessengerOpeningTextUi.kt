package com.vellivex.messenger

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun OpeningTimerDialog(limit: ChatExpiry, selected: ChatExpiry?, saving: Boolean, error: String?,
    choose: (ChatTimerChoice) -> Unit, close: () -> Unit) {
    AlertDialog(onDismissRequest = { if (!saving) close() }, title = { Text("After opening") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("New incoming texts in this chat will stay covered until you open them once on this phone.")
            Text("Your ${limit.label} limit starts when the server receives a text and still applies while unread. An earlier sender deadline always wins.",
                style = MaterialTheme.typography.bodyMedium)
            Text("You need a connection and a trusted contact key to open each text. Closing the viewer, locking the phone or leaving Messenger ends the view. Opening sends no read receipt. Your normal activity settings still apply to other messages.",
                style = MaterialTheme.typography.bodySmall)
            Text("Older apps and other phones can keep their copies. Signing out clears this local rule and may restore hidden history. Attachments and V Cipher packages are unchanged.",
                style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val choices = OPEN_TEXT_WINDOWS.filter { it < limit.millis }.mapNotNull(ChatExpiry::fromMillis)
                for (window in listOf(null) + choices) {
                    OutlinedButton(enabled = !saving, onClick = { choose(ChatTimerChoice(window)) }) {
                        Text((if (window == selected) "✓ " else "") + (window?.label ?: "Off"))
                    }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close, enabled = !saving) { Text("Back") } })
}

internal class LocalTextReader(private val scope: CoroutineScope) {
    @Volatile private var generation = 0L
    var resumed by mutableStateOf(false)
        private set
    var viewer by mutableStateOf<OpenedLocalText?>(null)
        private set
    var waiting by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
    val active get() = waiting || viewer != null

    fun resume() { resumed = true }
    fun pause() {
        resumed = false
        generation++
        close()
    }

    fun close() { viewer?.close(); viewer = null }

    fun open(repository: MatrixRepository, account: String, room: MessengerRoom, message: MessengerMessage) {
        if (active || !resumed) return
        val visit = generation
        waiting = true
        failed = false
        scope.launch {
            try {
                val result = repository.openIncomingText(account, room, message) { generation == visit }
                if (visit != generation || !resumed) result?.close()
                else {
                    failed = result == null
                    viewer = result
                }
            } finally { waiting = false }
        }
    }
}

@Composable
internal fun rememberLocalTextReader(state: MessengerState): LocalTextReader {
    val scope = rememberCoroutineScope()
    val reader = remember(state.userId, state.selectedRoomId, state.selectedRoom?.contactKeyRevision) { LocalTextReader(scope) }
    LifecycleResumeEffect(reader) {
        reader.resume()
        onPauseOrDispose { reader.pause() }
    }
    reader.viewer?.let { view ->
        val closed by view.closed.collectAsState()
        if (closed || !view.permitted(state) || !reader.resumed) {
            LaunchedEffect(view) { reader.close() }
        } else CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            DisposableEffect(view) { onDispose { view.close() } }
            var left by remember(view) { mutableLongStateOf(view.remaining(System.currentTimeMillis(), SystemClock.elapsedRealtime())) }
            LaunchedEffect(view) {
                while (left > 0L && !view.closed.value) {
                    delay(minOf(left, 150L))
                    left = view.remaining(System.currentTimeMillis(), SystemClock.elapsedRealtime())
                }
                reader.close()
            }
            val body = view.read(System.currentTimeMillis(), SystemClock.elapsedRealtime())
            if (body != null) AlertDialog(onDismissRequest = reader::close,
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Closes in ${(left + 999) / 1000} s")
                    LinearProgressIndicator(progress = { left.toFloat() / view.duration }, modifier = Modifier.fillMaxWidth(),
                        color = VxBlue, trackColor = VxRaised)
                } },
                text = { Column(Modifier.verticalScroll(rememberScrollState())) { StyledChatText(body) } },
                confirmButton = { TextButton(onClick = reader::close) { Text("Close and hide") } })
        }
    }
    if (reader.failed && reader.resumed) AlertDialog(onDismissRequest = { reader.failed = false },
        title = { Text("Text unavailable") }, text = { Text("The text may have expired or the conversation changed. Check the contact and your connection.") },
        confirmButton = { TextButton(onClick = { reader.failed = false }) { Text("Close") } })
    return reader
}

@Composable
internal fun PrivateTextButton(reader: LocalTextReader, state: MessengerState, repository: MatrixRepository?,
    message: MessengerMessage) {
    val room = state.selectedRoom
    val account = state.userId
    val ready = repository != null && room != null && account != null && reader.resumed && !reader.active &&
        !state.busy && state.verification == null && state.connection == MessengerConnection.Synced &&
        room.allowsPrivateOpening(account, message.sender, room.contactKeyRevision)
    val duration = ChatExpiry.fromMillis(message.openWindowMillis)?.label.orEmpty()
    Text("View once on this phone", color = VxSky, style = MaterialTheme.typography.labelLarge)
    TextButton(onClick = {
        if (ready) reader.open(repository, account, room, message)
    }, enabled = ready) { Text("Open for up to $duration") }
    if (state.connection != MessengerConnection.Synced) Text("Reconnect to open.", style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun ReadingTimerDialog(limit: ChatExpiry?, selected: ChatExpiry?, saving: Boolean, error: String?, group: Boolean = false,
    choose: (ChatTimerChoice) -> Unit, close: () -> Unit) {
    AlertDialog(onDismissRequest = { if (!saving) close() }, title = { Text("After reading") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("New incoming texts appear automatically when they come into view in this chat. Each timer starts then. You can reopen the chat until it runs out.")
            Text(if (limit == null) "Unread texts wait unless the sender set an earlier deadline."
                else "Your ${limit.label} limit still runs from delivery to the server, even while unread. Earlier sender deadlines also apply.",
                style = MaterialTheme.typography.bodyMedium)
            Text(if (group) "Only on this phone. Reconnect to check member keys and start reading. Texts from members who have left stay covered. Your read receipt setting is separate. Signing out clears local timers."
                else "Only on this phone. Reconnect to check this contact’s keys and start reading. Your read receipt setting is separate. Other devices and older apps may keep copies. Signing out clears local timers.",
                style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text("After reading · " + (selected?.label ?: "Off"), style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val choices = (ChatExpiry.entries + requireNotNull(ChatExpiry.fromMillis(5_000L))).sortedBy { it.millis }
                for (window in listOf(null) + choices) {
                    OutlinedButton(enabled = !saving, onClick = { choose(ChatTimerChoice(window)) }) {
                        Text((if (window == selected) "✓ " else "") + (window?.label ?: "Off"))
                    }
                }
            }
            CustomChatTimer(saving, choose)
        }
    }, confirmButton = { TextButton(onClick = close, enabled = !saving) { Text("Back") } })
}

@Composable
internal fun WaitingTimedText(id: String, attempt: Int, group: Boolean = false, retry: () -> Unit) {
    var delayed by remember(id, attempt) { mutableStateOf(false) }
    LaunchedEffect(id, attempt) { delay(2_000L); delayed = true }
    Text("Timed text", color = VxSky, style = MaterialTheme.typography.labelLarge)
    if (delayed) {
        Text(if (group) "Keep this text in view. Check your connection, group verification and phone storage. The sender must still be a member."
            else "Keep this text in view. Check your connection, contact keys and phone storage.",
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = retry) { Text("Try reading again") }
    }
}
