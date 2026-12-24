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
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.flow.collectLatest

private val clock = DateTimeFormatter.ofPattern("HH:mm")
private val dayTime = DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm z")

private class SendTime(start: LocalDateTime) {
    var date by mutableStateOf(start.toLocalDate().toString())
    var time by mutableStateOf(clock.format(start))
}

@Composable
internal fun EncryptionOutboxButton(repository: MatrixRepository, owner: String, roomId: String, review: () -> Unit) {
    var status by remember(repository, owner, roomId) { mutableStateOf<String?>(null) }
    LaunchedEffect(repository, owner, roomId) {
        ScheduledStorage.revisions.collectLatest {
            status = try { encryptionQueueLabel(repository.waitingForEncryption(owner, roomId)) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { "Couldn’t read queued messages · Review" }
        }
    }
    val label = status ?: return
    TextButton(onClick = review, modifier = Modifier.fillMaxWidth()) { Text(label) }
}

@Composable
internal fun ScheduledMessagesDialog(
    repository: MatrixRepository, owner: String, currentRoom: MessengerRoom, state: MessengerState,
    draft: String, timer: TextTimerReview?, replying: Boolean, close: () -> Unit, onSaved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var entries by remember(owner) { mutableStateOf<List<ScheduledText>?>(null) }
    var editing by remember(owner) { mutableStateOf<ScheduledText?>(null) }
    var processing by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val captured = remember { currentRoom }
    val zone = remember { ZoneId.systemDefault() }
    val draftTime = remember { SendTime(LocalDateTime.now(zone).plusHours(1)) }
    val edit = editing
    val input = if (edit == null) draftTime else remember(edit.id) {
        SendTime(LocalDateTime.ofInstant(Instant.ofEpochMilli(edit.whenMillis), zone))
    }
    val instant = remember(input.date, input.time, zone) { scheduledInstant(input.date, input.time, zone) }
    val canSchedule = draft.isNotBlank() && messengerTransferName(draft) == null && !replying &&
        timer != null && state.canSend && captured.sameLocationAudience(currentRoom)
    fun visibleRoom(item: ScheduledText) = state.rooms.firstOrNull {
        it.id == item.room && it.encrypted && it.peerVerified && !it.contactKeyChanged &&
            !it.contactComparison.requiresCheck && it.membership == MessengerMembership.Joined &&
            (!it.isGroup || it.canReadHistory)
    }
    val destination = edit?.let { visibleRoom(it) }
    val ready = if (edit == null) canSchedule && state.connection == MessengerConnection.Synced
        else destination != null && edit.canReschedule(System.currentTimeMillis()) && instant?.toEpochMilli() != edit.whenMillis
    fun back() {
        if (edit == null) close() else editing = null
    }
    LaunchedEffect(owner, reload) {
        entries = repository.scheduledTexts(owner)
        if (entries == null) note = "Could not read the schedule. Try again."
    }
    AlertDialog(onDismissRequest = { if (!processing) back() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn), title = {
        Text(if (edit == null) "Scheduled messages" else "Reschedule message")
    }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (edit != null && destination == null) {
                Text("The conversation is unavailable. Go back and check the schedule.")
            } else if (edit != null || canSchedule) {
                Text("Send to ${destination?.title ?: captured.title}", fontWeight = FontWeight.SemiBold)
                Text(parseChatDisplay(edit?.body ?: draft).text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                val expiry = if (edit == null) timer?.selected?.duration else edit.expiry
                expiry?.let { Text("Disappears after ${it.label} once sent.") }
                if (edit != null) Text("Currently scheduled for ${dayTime.format(Instant.ofEpochMilli(edit.whenMillis).atZone(zone))}. The original time stays active until you save.")
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    for (minutes in listOf(10L, 60L, 1_440L))
                        TextButton(enabled = !processing, onClick = {
                            val future = LocalDateTime.now(zone).plusMinutes(minutes)
                            input.date = future.toLocalDate().toString()
                            input.time = clock.format(future)
                        }) { Text(when (minutes) { 10L -> "In 10 min"; 60L -> "In an hour"; else -> "Tomorrow" }) }
                }
                OutlinedTextField(input.date, { if (it.length <= 10) input.date = it }, label = { Text("Date (YYYY-MM-DD)") },
                    singleLine = true, enabled = !processing, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(input.time, { if (it.length <= 5) input.time = it }, label = { Text("Time (HH:mm)") },
                    singleLine = true, enabled = !processing, modifier = Modifier.fillMaxWidth())
                Text(when {
                    instant == null -> "Enter a valid, unambiguous local date and time."
                    instant.toEpochMilli() <= System.currentTimeMillis() -> "Choose a future date and time."
                    else -> dayTime.format(instant.atZone(zone))
                })
                Text("This phone must be online. Android may delay delivery. The message is held if recipients, verification or either timer change, if the shared timer can’t be checked, or if delivery is a day late.",
                    style = MaterialTheme.typography.bodySmall)
            } else {
                Text("To schedule a new text, write it in an encrypted conversation first. Replies and tool packages cannot be scheduled.")
            }
            if (edit != null) return@Column
            note?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            TextButton(enabled = !processing, onClick = { note = null; reload++ }) { Text("Refresh all scheduled texts") }
            val queue = entries?.sortedBy { if (it.waitingForEncryption) (if (it.room == currentRoom.id) 0 else 1) else 2 }
            if (queue?.isEmpty() == true) Text("Nothing scheduled on this phone.")
            queue?.forEach { item ->
                val room = visibleRoom(item)
                Text(room?.title ?: "Unavailable conversation", fontWeight = FontWeight.SemiBold)
                if (room != null) HeldMessage(item.body) {
                    Text(parseChatDisplay(item.body).text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                val timeLabel = dayTime.format(Instant.ofEpochMilli(item.whenMillis).atZone(zone))
                Text(if (item.waitingForEncryption) "Queued $timeLabel" else timeLabel)
                if (item.waitingForEncryption && item.status == OutboxStatus.Pending) {
                    val until = item.whenMillis + SCHEDULE_MAX_AGE
                    val deadline = dayTime.format(Instant.ofEpochMilli(until).atZone(zone))
                    Text(if (System.currentTimeMillis() >= until) "Held for review. The 24-hour wait has ended."
                        else "Waiting for encryption. This phone can send automatically until $deadline. A change to recipients, keys or timers pauses delivery.")
                }
                when (item.status) {
                    OutboxStatus.Held -> Text(if (item.waitingForEncryption)
                        "Held for review. Check the recipients, keys and timer before sending a new message."
                        else "Held for review. Cancel and schedule again after checking the recipients and timer.")
                    OutboxStatus.Unconfirmed -> Text("Delivery unconfirmed. Check the chat before sending again.")
                    OutboxStatus.Pending -> if (room != null && item.canReschedule(System.currentTimeMillis())) {
                        TextButton(enabled = !processing, onClick = { note = null; editing = item }) { Text("Reschedule") }
                    }
                }
                TextButton(enabled = !processing, onClick = {
                    processing = true
                    scope.launch {
                        note = if (repository.cancelScheduled(owner, item)) null else "The entry changed. Check the conversation."
                        entries = null
                        processing = false
                        reload++
                    }
                }) { Text(when {
                    item.status == OutboxStatus.Unconfirmed -> "Remove entry"
                    item.waitingForEncryption -> "Cancel queued message"
                    else -> "Cancel scheduled message"
                }) }
            }
        }
    }, confirmButton = {
        if (edit != null || canSchedule) TextButton(enabled = ready && instant != null &&
            instant.toEpochMilli() > System.currentTimeMillis() && !processing && !state.busy && entries != null, onClick = {
            if (instant != null && !processing) {
                processing = true
                scope.launch {
                    if (edit != null) {
                        val saved = repository.rescheduleText(owner, edit, instant.toEpochMilli())
                        note = if (saved) null else "Time change not confirmed. Check the schedule and conversation."
                        editing = null
                        entries = null
                        reload++
                    } else if (timer != null && repository.scheduleReviewedText(owner, captured, draft, instant.toEpochMilli(), timer)) onSaved()
                    else note = "Check the time, timer, connection and recipients before trying again."
                    processing = false
                }
            }
        }) { Text(if (edit == null) "Schedule send" else "Save new time") }
    }, dismissButton = {
        TextButton(onClick = { back() }, enabled = !processing) { Text(if (edit == null) "Close" else "Back") }
    })
}
