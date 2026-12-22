package com.vellivex.messenger

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

internal enum class InboxAction(val label: String, val verb: String, val detail: String) {
    Archive("Archive", "Archive", "Find these chats in Archive. Messages will stay in the conversation."),
    Restore("Unarchive", "Unarchive", "Move these chats back into Messages."),
    Read("Read", "Mark as read", "Clear unread markers privately. Other people won’t get read receipts."),
    Unread("Unread", "Mark as unread", "Add unread markers so you can come back to these chats."),
    ;

    fun needed(room: MessengerRoom) = when (this) {
        Archive -> !room.archived
        Restore -> room.archived
        Read -> room.unread
        Unread -> !room.unread
    }
}

internal fun MessengerState.canManageChats(owner: String) = userId == owner && owner.isNotBlank() &&
    selectedRoomId == null && connection == MessengerConnection.Synced && recovery == MessengerRecovery.Ready

internal fun List<MessengerRoom>.selectableIds(): Set<String> =
    filter { it.membership == MessengerMembership.Joined }.mapTo(linkedSetOf()) { it.id }

// Bind the confirmation to the exact IDs on screen. Never grow a batch when a new room arrives.
internal data class InboxBatch(val action: InboxAction, val ids: Set<String>) {
    fun availableIn(rooms: List<MessengerRoom>): Boolean =
        ids.isNotEmpty() && rooms.selectableIds().containsAll(ids)
    override fun toString() = "InboxBatch($action, ${ids.size})"
}

internal class InboxSelection {
    var ids by mutableStateOf<Set<String>?>(null)
    var pending by mutableStateOf<InboxBatch?>(null)
    var running by mutableStateOf(false)
    var result by mutableStateOf<String?>(null)
    val active get() = ids != null
    fun toggle(id: String) {
        if (running) return
        val current = ids.orEmpty()
        ids = if (id in current) current - id else current + id
    }
    fun cancel() {
        if (!running) { ids = null; pending = null }
    }
}

@Composable
internal fun InboxSelectionHeader(selection: InboxSelection, visible: Set<String>) {
    val chosen = selection.ids.orEmpty().intersect(visible)
    val all = chosen == visible
    BackHandler { selection.cancel() }
    LaunchedEffect(visible) {
        if (!selection.running) {
            if (visible.isEmpty()) selection.cancel()
            else if (selection.active) selection.ids = selection.ids.orEmpty().intersect(visible)
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = selection::cancel, enabled = !selection.running) {
            Icon(Icons.Outlined.Close, "Exit selection")
        }
        Text(if (selection.running) "Updating chats…" else if (chosen.isEmpty()) "Select chats"
            else "${chosen.size} selected", modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 24.sp)
        TextButton(onClick = { selection.ids = if (all) emptySet() else visible }, enabled = !selection.running) {
            Text(if (all) "Clear all" else "Select all")
        }
    }
}

@Composable
private fun ArchiveIcon(restore: Boolean) {
    val tint = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val w = size.width / 24
        val line = Stroke(1.9f * w)
        drawRect(tint, Offset(3*w,4*w), Size(18*w,4*w), style = line)
        drawRect(tint, Offset(4*w,8*w), Size(16*w,12*w), style = line)
        val tip = if (restore) 11 else 17
        drawLine(tint, Offset(12*w,11*w), Offset(12*w,17*w), line.width, StrokeCap.Round)
        for (x in listOf(9,15)) drawLine(tint, Offset(x*w,14*w), Offset(12*w,tip*w), line.width, StrokeCap.Round)
    }
}

@Composable
internal fun InboxSelectionDock(selection: InboxSelection, rooms: List<MessengerRoom>, archive: Boolean,
    state: MessengerState, inbox: InboxController) {
    val scope = rememberCoroutineScope()
    val chosen = rooms.filter { it.membership == MessengerMembership.Joined && it.id in selection.ids.orEmpty() }
    val online = state.canManageChats(inbox.owner)
    val ready = online && !state.busy && !selection.running
    val shape = RoundedCornerShape(25.dp)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (!online) Text("Reconnect to update chats", color = VxMuted)
        if (selection.running) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp)
            .clip(shape).background(Brush.horizontalGradient(listOf(VxPanel, VxRaised)))
            .border(1.dp, VxBlue.copy(alpha = .23f), shape).padding(5.dp)) {
            for (action in listOf(if (archive) InboxAction.Restore else InboxAction.Archive,
                InboxAction.Read, InboxAction.Unread)) {
                val enabled = ready && chosen.any(action::needed)
                val tint = when {
                    !enabled -> VxMuted.copy(alpha = .55f)
                    action == InboxAction.Read -> VxBlue
                    action == InboxAction.Unread -> VxSky
                    else -> VxWhite
                }
                Column(Modifier.weight(1f).clip(RoundedCornerShape(20.dp))
                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = action.verb) {
                        selection.pending = InboxBatch(action, chosen.selectableIds())
                    }.padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    CompositionLocalProvider(LocalContentColor provides tint) {
                        when (action) {
                            InboxAction.Archive, InboxAction.Restore -> ArchiveIcon(archive)
                            InboxAction.Read -> Icon(Icons.Outlined.CheckCircle, null)
                            InboxAction.Unread -> Icon(Icons.Outlined.Email, null)
                        }
                        Text(action.label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
    selection.pending?.let { request ->
        val count = request.ids.size
        val current = request.availableIn(chosen) && request.ids == selection.ids
        AlertDialog(onDismissRequest = { selection.pending = null },
            title = { Text("${request.action.verb} · $count " + if (count == 1) "chat" else "chats") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!current) Text("Your selection changed. Cancel and check the chats again.")
                else {
                    Text(request.action.detail)
                    chosen.take(4).forEach { Text(it.privateNickname(inbox.value?.privateContacts.orEmpty()) ?: it.title,
                        fontWeight = FontWeight.SemiBold, maxLines = 2) }
                    if (count > 4) Text("+ ${count - 4} more")
                }
            } },
            dismissButton = { TextButton(onClick = { selection.pending = null }) { Text("Cancel") } },
            confirmButton = { Button(enabled = ready && current, onClick = {
                selection.pending = null
                selection.running = true
                scope.launch {
                    try {
                        val failed = inbox.repository.updateSelectedChats(inbox.owner, request)
                        selection.result = when {
                            failed == null -> "Couldn’t confirm changes. Refresh and check the chats."
                            failed > 0 -> "Couldn’t confirm $failed of $count. Refresh and check the chats."
                            else -> if (count == 1) "Chat updated" else "$count chats updated"
                        }
                    } finally {
                        selection.running = false
                        selection.cancel()
                    }
                }
            }) { Text(request.action.verb) } })
    }
}
