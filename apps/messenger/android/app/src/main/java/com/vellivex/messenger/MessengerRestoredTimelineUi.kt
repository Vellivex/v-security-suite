package com.vellivex.messenger

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class UnlockedHistory(val index: HistoryIndex, val code: String, focus: RestoredChatTarget? = null) {
    var pending by mutableStateOf(focus)
    // Once the live timeline has superseded a row, do not bring it back on pagination or deletion.
    val seen = mutableMapOf<String, MutableSet<String>>()
}

internal class ChatArchiveAccess {
    var available by mutableStateOf(false)
    var requested by mutableStateOf(false)
    var unlocked by mutableStateOf<UnlockedHistory?>(null)
}

internal val LocalChatArchive = staticCompositionLocalOf<ChatArchiveAccess?> { null }

@Composable
internal fun rememberChatArchive(repository: MatrixRepository, owner: String?): ChatArchiveAccess {
    val store = owner?.let { repository.historyStoreId(it) }
    val access = remember(repository, owner, store) { ChatArchiveAccess() }
    LifecycleResumeEffect(access) {
        onPauseOrDispose { access.unlocked = null }
    }
    LaunchedEffect(access) {
        if (owner != null && store != null) {
            try { access.available = withContext(Dispatchers.IO) { repository.historyFile(owner).isFile } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { access.available = false }
        }
    }
    return access
}

@Composable
internal fun rememberChatTimeline(
    state: MessengerState, repository: MatrixRepository?, archive: UnlockedHistory?,
): List<ChatTimelineItem> {
    val room = state.selectedRoom
    val owner = state.userId
    val live = state.messages
    if (archive == null || repository == null || room == null || owner == null ||
        state.recovery != MessengerRecovery.Ready || state.connection != MessengerConnection.Synced)
        return remember(live) { chatTimeline(live, emptyList()) }
    val status by repository.blockSync.collectAsState()
    val policy = repository.safetyPolicy(owner)
    val store = repository.historyStoreId(owner)
    if (!status.current || policy == null || archive.index.owner != owner || archive.index.storeId != store)
        return remember(live) { chatTimeline(live, emptyList()) }
    // Reset the prior projection synchronously on any permission or account change.
    val verifying = state.verification?.userId
    var rows by remember(archive, owner, store, room, policy, status, verifying) { mutableStateOf(emptyList<HistoryLine>()) }
    LaunchedEffect(archive, owner, store, room, policy, status, verifying) {
        rows = withContext(Dispatchers.Default) {
            archive.index.chatRows(owner, store, room, policy, verifying) { ensureActive() }
        }
    }
    val seen = remember(archive, room.id) { archive.seen.getOrPut(room.id) { hashSetOf() } }
    SideEffect { live.forEach { seen += it.id } }
    return remember(live, rows, archive, room.id) { chatTimeline(live, rows, seen) }
}

@Composable
internal fun RestoredChatBubble(
    line: HistoryLine, focused: Boolean, repository: MatrixRepository, archive: UnlockedHistory,
) {
    val owner = archive.index.owner
    val status by repository.blockSync.collectAsState()
    if (!status.current || !repository.historyAllowed(owner, line)) return
    val date = remember(line) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(line.time)) }
    val highlight = if (focused) Modifier.testTag("focused_search_result")
        .border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.medium) else Modifier
    OutlinedCard(Modifier.fillMaxWidth().then(highlight)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("Restored copy · " + date, style = MaterialTheme.typography.labelMedium)
            Text("Sender in backup · " + line.sender, style = MaterialTheme.typography.labelSmall)
            if (line.body.isNotBlank()) StyledChatText(line.body)
            line.attachment?.let { attachment ->
                var open by remember(archive, line) { mutableStateOf(false) }
                TextButton(onClick = { open = true }) { Text("Preview " + safeMediaName(attachment.name)) }
                if (open) Dialog(onDismissRequest = { open = false },
                    properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
                    var bytes by remember(archive, line) { mutableStateOf<ByteArray?>(null) }
                    var failed by remember(archive, line) { mutableStateOf(false) }
                    DisposableEffect(archive, line) { onDispose { bytes?.fill(0) } }
                    LaunchedEffect(archive, line) {
                        try { bytes = repository.historyPreview(owner, archive.code, line) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failed = true }
                    }
                    Card {
                        Column(Modifier.padding(16.dp)) {
                            TextButton(onClick = { open = false }) { Text("Close restored preview") }
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                val data = bytes
                                if (data != null) MessengerMediaPreview(attachment, data)
                                else if (failed) Text("Unable to preview this attachment.")
                                else LinearProgressIndicator()
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Share the live chat's scroll anchor without ever assigning a backup hit to an InboxJump. */
internal class RestoredChatFocus(
    val pending: RestoredChatTarget?, val position: Int, val highlight: String?, val consume: (String) -> Unit,
)

@Composable
internal fun rememberRestoredChatFocus(
    state: MessengerState, repository: MatrixRepository?, archive: UnlockedHistory?,
    timeline: List<ChatTimelineItem>, searching: Boolean, unavailable: () -> Unit,
): RestoredChatFocus {
    val room = state.selectedRoomId
    val target = archive?.pending
    var highlight by remember(archive, room) { mutableStateOf<String?>(null) }
    LaunchedEffect(archive, target, room, searching) {
        if (searching) highlight = null
        if (archive == null || target == null) return@LaunchedEffect
        if (searching || target.room != room) {
            archive.pending = null
            return@LaunchedEffect
        }
        // The archive projection runs off the UI thread. A live copy may
        // supersede the result while the conversation opens.
        kotlinx.coroutines.delay(5_000L)
        if (archive.pending === target) {
            archive.pending = null
            unavailable()
        }
    }
    LaunchedEffect(highlight) {
        if (highlight != null) {
            kotlinx.coroutines.delay(4_000L)
            highlight = null
        }
    }
    val position = if (archive != null && target != null && target.room == room &&
        !searching && !state.busy && repository?.restoredTargetCurrent(target) == true)
        target.match(archive.index, timeline) else -1
    return RestoredChatFocus(target, position, highlight) { id ->
        if (archive != null && target != null && archive.pending === target) {
            archive.pending = null
            highlight = id
        }
    }
}
