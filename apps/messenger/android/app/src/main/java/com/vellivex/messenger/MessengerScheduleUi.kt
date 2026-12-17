package com.vellivex.messenger

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

private val clock = DateTimeFormatter.ofPattern("HH:mm")
private val dayTime = DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm z")

@Composable
internal fun ScheduledMessagesDialog(
    repository: MatrixRepository, owner: String, currentRoom: MessengerRoom, state: MessengerState,
    draft: String, timer: ChatTimerChoice?, replying: Boolean, close: () -> Unit, onSaved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var entries by remember { mutableStateOf<List<ScheduledText>?>(null) }
    var processing by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val captured = remember { currentRoom }
    val zone = remember { ZoneId.systemDefault() }
    val here = remember { LocalDateTime.now(zone).plusHours(1) }
    var date by remember { mutableStateOf(here.toLocalDate().toString()) }
    var time by remember { mutableStateOf(clock.format(here)) }
    val instant = remember(date, time, zone) { scheduledInstant(date, time, zone) }
    val canSchedule = draft.isNotBlank() && messengerTransferName(draft) == null && !replying &&
        timer != null && state.canSend && captured.sameLocationAudience(currentRoom)
    LaunchedEffect(owner, reload) {
        entries = repository.scheduledTexts(owner)
        if (entries == null) note = "Could not read the schedule. Try again."
    }
    AlertDialog(onDismissRequest = { if (!processing) close() }, title = { Text("Scheduled messages") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (canSchedule) {
                Text("Send to ${captured.title}", fontWeight = FontWeight.SemiBold)
                Text(parseChatDisplay(draft).text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                timer?.duration?.let { Text("Disappears after ${it.label} once sent.") }
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    for (minutes in listOf(10L, 60L, 1_440L))
                        TextButton(onClick = {
                            val future = LocalDateTime.now(zone).plusMinutes(minutes)
                            date = future.toLocalDate().toString()
                            time = clock.format(future)
                        }) { Text(when (minutes) { 10L -> "In 10 min"; 60L -> "In an hour"; else -> "Tomorrow" }) }
                }
                OutlinedTextField(date, { if (it.length <= 10) date = it }, label = { Text("Date (YYYY-MM-DD)") },
                    singleLine = true, enabled = !processing, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(time, { if (it.length <= 5) time = it }, label = { Text("Time (HH:mm)") },
                    singleLine = true, enabled = !processing, modifier = Modifier.fillMaxWidth())
                Text(if (instant != null) dayTime.format(instant.atZone(zone)) else "Enter a valid, unambiguous local date and time.")
                Text("This phone must be online. Android may delay delivery. The message is held if recipients, verification or either timer change, if the shared timer can’t be checked, or if delivery is a day late.",
                    style = MaterialTheme.typography.bodySmall)
            } else {
                Text("To schedule a new text, write it in a verified conversation first. Replies and tool packages cannot be scheduled.")
            }
            note?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            TextButton(enabled = !processing, onClick = { note = null; reload++ }) { Text("Refresh all scheduled texts") }
            val queue = entries
            if (queue?.isEmpty() == true) Text("Nothing scheduled on this phone.")
            queue?.forEach { item ->
                val room = state.rooms.firstOrNull { it.id == item.room && it.peerVerified }
                Text(room?.title ?: "Unavailable conversation", fontWeight = FontWeight.SemiBold)
                if (room != null) Text(parseChatDisplay(item.body).text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(dayTime.format(Instant.ofEpochMilli(item.whenMillis).atZone(zone)))
                when (item.status) {
                    OutboxStatus.Held -> Text("Held for review. Cancel and schedule again after checking the recipients and timer.")
                    OutboxStatus.Unconfirmed -> Text("Delivery unconfirmed. Check the chat before sending again.")
                    OutboxStatus.Pending -> Unit
                }
                TextButton(enabled = !processing, onClick = {
                    processing = true
                    scope.launch {
                        note = if (repository.cancelScheduled(owner, item.id)) null else "The entry changed. Check the conversation."
                        processing = false
                        reload++
                    }
                }) { Text(if (item.status == OutboxStatus.Unconfirmed) "Remove entry" else "Cancel scheduled message") }
            }
        }
    }, confirmButton = {
        if (canSchedule) TextButton(enabled = instant != null && !processing && !state.busy &&
            state.connection == MessengerConnection.Synced && entries != null, onClick = {
            if (instant != null && !processing) {
                processing = true
                scope.launch {
                    if (repository.scheduleText(owner, captured, draft, instant.toEpochMilli(), timer?.duration)) onSaved()
                    else note = "Check the time, connection and recipients before trying again."
                    processing = false
                }
            }
        }) { Text("Schedule send") }
    }, dismissButton = { TextButton(onClick = close, enabled = !processing) { Text("Close") } })
}
