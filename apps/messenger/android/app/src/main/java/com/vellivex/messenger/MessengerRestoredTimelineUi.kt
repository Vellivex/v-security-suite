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
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class UnlockedHistory private constructor(
    val index: HistoryIndex, val code: String, val consent: RestoredChatScope, focus: RestoredChatTarget?,
) {
    var pending by mutableStateOf(focus)
    val copies = RestoredChatCopies(index, consent)

    fun observe(room: String, live: List<MessengerMessage>, hidden: Set<String>) =
        copies.observe(room, live, hidden)

    fun hasAdditionalCopies(room: String) = copies.hasAdditionalCopies(room)

    companion object {
        suspend fun prepare(repository: MatrixRepository, consent: RestoredChatScope, history: HistoryIndex,
            code: String, focus: HistoryLine? = null): UnlockedHistory? {
            val state = repository.state.value
            val policy = repository.safetyPolicy(consent.owner) ?: return null
            val blocks = repository.blockSync.value.current
            if (!consent.current(state, repository.historyStoreId(consent.owner), policy, blocks) ||
                (focus != null && focus.room != consent.onlyRoom)) return null
            val opened = withContext(Dispatchers.Default) {
                val index = consent.project(history, policy) { ensureActive() } ?: return@withContext null
                val target = if (focus == null) null else {
                    RestoredChatTarget.from(index, focus, state, consent.store, policy, blocks) ?: return@withContext null
                }
                val unlock = UnlockedHistory(index, code, consent, target)
                state.selectedRoomId?.let { room ->
                    // addListener can return before the SDK's initial events arrive.
                    // Wait for that batch before displaying any copies in this chat.
                    val guard = withTimeoutOrNull(5_000L) { repository.restoredGuard.filterNotNull().first() }
                    val hidden = guard?.hiddenFor(consent.owner, consent.store, room) ?: return@withContext null
                    val latest = repository.state.value
                    if (latest.selectedRoomId != room || (focus != null && focus.id in hidden))
                        return@withContext null
                    unlock.observe(room, latest.messages, hidden)
                }
                unlock
            } ?: return null
            return opened.takeIf { repository.safetyPolicy(consent.owner) === policy &&
                repository.consentCurrent(consent) && (it.pending?.let(repository::restoredTargetCurrent) != false) }
        }
    }
}

internal fun MatrixRepository.consentCurrent(consent: RestoredChatScope) =
    consent.current(state.value, historyStoreId(consent.owner), safetyPolicy(consent.owner), blockSync.value.current)

internal class ChatArchiveAccess(val historyUnlock: String? = null) {
    var saved by mutableStateOf(false)
    var resuming by mutableStateOf<kotlinx.coroutines.Job?>(null)
    var saving: kotlinx.coroutines.Job? = null
        private set
    var available by mutableStateOf(false)
    var requestedChat by mutableStateOf<RestoredChatScope?>(null)
    var opening by mutableStateOf<RestoredChatTarget?>(null)
    var unlocked by mutableStateOf<UnlockedHistory?>(null)
    var searchNavigation: kotlinx.coroutines.Job? = null
    var window = Any()
        private set

    // Registered synchronously from the confirmation click, before any work can suspend.
    fun startResumeAction(job: kotlinx.coroutines.Job, forgetting: Boolean) {
        check(saved == forgetting && saving == null)
        if (forgetting) {
            resuming?.cancel()
            resuming = null
        } else saving = job
    }

    fun finishResumeAction(job: kotlinx.coroutines.Job) {
        if (saving === job) saving = null
    }

    fun lock() {
        window = Any()
        saving?.cancel()
        saving = null
        resuming?.cancel()
        resuming = null
        searchNavigation?.cancel()
        searchNavigation = null
        requestedChat = null
        opening = null
        unlocked = null
    }
}

internal val LocalChatArchive = staticCompositionLocalOf<ChatArchiveAccess?> { null }

@Composable
internal fun rememberChatArchive(repository: MatrixRepository, owner: String?, historyUnlock: String? = null): ChatArchiveAccess {
    val store = owner?.let { repository.historyStoreId(it) }
    val revision by MessengerErasure.revision.collectAsState()
    val access = remember(repository, owner, store, revision, historyUnlock) { ChatArchiveAccess(historyUnlock) }
    LifecycleResumeEffect(access) {
        onPauseOrDispose { access.lock() }
    }
    val consent = access.requestedChat ?: access.unlocked?.consent
    if (consent != null) {
        val state by repository.state.collectAsState()
        val status by repository.blockSync.collectAsState()
        val allowed = remember(consent, state.rooms, state.selectedRoomId, state.userId, state.connection,
            state.recovery, state.verification, status) { repository.consentCurrent(consent) }
        if (!allowed) SideEffect { access.lock() }
    }
    LaunchedEffect(access) {
        if (owner != null && store != null) {
            try { access.available = withContext(Dispatchers.IO) { repository.historyFile(owner).isFile } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { access.available = false }
        }
    }
    if (owner != null && store != null && access.available)
        RestoreRememberedHistory(repository, access, owner, store)
    return access
}

// This route is separate from a single-chat unlock. Capture the approved
// audience before asking for the code, even if verification changes meanwhile.
@Composable
internal fun RestoredInboxMenu(state: MessengerState, inbox: InboxController, backups: (() -> Unit)?, dismiss: () -> Unit) {
    val access = LocalChatArchive.current ?: return
    if (access.unlocked != null || state.userId != inbox.owner || state.recovery != MessengerRecovery.Ready ||
        state.selectedRoomId != null || state.verification != null) return
    if (!access.available) {
        if (backups != null && state.recoveredWithKey)
            DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Chat backups") },
                enabled = !state.busy, onClick = { dismiss(); backups() })
        return
    }
    val repository = inbox.repository
    val status by repository.blockSync.collectAsState()
    val consent = remember(inbox, state.rooms, state.userId, state.connection, state.recovery, status) {
        RestoredChatScope.verifiedChats(state, repository.historyStoreId(inbox.owner),
            repository.safetyPolicy(inbox.owner), status.current)
    }
    DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Unlock restored chats") },
        enabled = consent != null && !state.busy, onClick = {
            dismiss()
            if (consent != null && repository.consentCurrent(consent)) {
                access.lock()
                access.requestedChat = consent
            }
        })
}

@Composable
internal fun RestoredInboxStatus(inbox: InboxController) {
    val access = LocalChatArchive.current ?: return
    if (access.resuming != null && access.unlocked == null) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Checking saved history…", modifier = Modifier.weight(1f),
                color = VxMuted, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { access.lock() }) { Text("Cancel", color = VxBlue) }
        }
        return
    }
    val consent = access.unlocked?.consent ?: return
    if (consent.onlyRoom != null || consent.owner != inbox.owner || !inbox.repository.consentCurrent(consent)) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text("Restored copies · Read only", modifier = Modifier.weight(1f),
            color = VxMuted, style = MaterialTheme.typography.bodySmall)
        HistoryResumeAction(inbox.repository, access, inbox.owner, allowSave = true)
        TextButton(onClick = { access.lock() }) {
            Text(if (access.saved) "Hide for now" else "Lock history", color = VxBlue)
        }
    }
}

@Composable
internal fun rememberChatTimeline(
    state: MessengerState, repository: MatrixRepository?, archive: UnlockedHistory?,
): List<ChatTimelineItem> {
    val room = state.selectedRoom
    val owner = state.userId
    val live = state.messages
    if (room != null && archive?.consent?.onlyRoom == room.id) {
        val access = LocalChatArchive.current
        DisposableEffect(archive, room.id) {
            onDispose { if (access != null && access.unlocked === archive) access.lock() }
        }
    }
    if (archive == null || repository == null || room == null || owner == null ||
        state.recovery != MessengerRecovery.Ready || state.connection != MessengerConnection.Synced)
        return remember(live) { chatTimeline(live, emptyList()) }
    val status by repository.blockSync.collectAsState()
    val policy = repository.safetyPolicy(owner)
    val store = repository.historyStoreId(owner)
    if (!status.current || policy == null || archive.index.owner != owner || archive.index.storeId != store ||
        !archive.consent.includes(room.id) ||
        !remember(archive, state.rooms, room.id, owner, store, policy, status, state.verification) {
            archive.consent.current(state, store, policy, status.current)
        })
        return remember(live) { chatTimeline(live, emptyList()) }
    // Reset the prior projection synchronously on any permission or account change.
    val verifying = state.verification?.userId
    var rows by remember(archive, owner, store, room, policy, status, verifying) { mutableStateOf<RestoredTimelineRows?>(null) }
    LaunchedEffect(archive, owner, store, room, policy, status, verifying) {
        rows = withContext(Dispatchers.Default) {
            val access = RestoredRoomAccess.verified(owner, room, policy, verifying)
            val lines = archive.copies.lines(room.id).filter {
                ensureActive()
                access?.allows(it) == true
            }.sortedBy { it.time }
            RestoredTimelineRows(lines) { ensureActive() }
        }
    }
    val guard by repository.restoredGuard.collectAsState()
    val hidden = guard?.hiddenFor(owner, store, room.id)
    if (hidden == null) return remember(live) { chatTimeline(live, emptyList()) }
    SideEffect { archive.observe(room.id, live, hidden) }
    return remember(live, rows, archive, room.id, guard) {
        rows?.let { archive.copies.merge(room.id, it, live, hidden) } ?: chatTimeline(live, emptyList())
    }
}

@Composable
internal fun RestoredChatBubble(
    line: HistoryLine, focused: Boolean, repository: MatrixRepository, archive: UnlockedHistory,
) {
    val owner = archive.index.owner
    val status by repository.blockSync.collectAsState()
    fun mayRead() = repository.state.value.selectedRoomId == line.room &&
        archive.consent.includes(line.room) && repository.consentCurrent(archive.consent) &&
        repository.restoredGuard.value?.hiddenFor(owner, archive.consent.store, line.room)?.contains(line.id) == false &&
        repository.historyAllowed(owner, line)
    if (!status.current || !mayRead()) return
    val date = remember(line) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(line.time)) }
    val highlight = if (focused) Modifier.testTag("focused_search_result")
        .border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.medium) else Modifier
    OutlinedCard(Modifier.fillMaxWidth().then(highlight)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("Local backup · Read only · " + date, style = MaterialTheme.typography.labelMedium)
            Text("Sender in backup · " + line.sender, style = MaterialTheme.typography.labelSmall)
            if (line.body.isNotBlank()) StyledChatText(line.body)
            if (!maximumChosen()) line.attachment?.let { attachment ->
                var open by remember(archive, line) { mutableStateOf(false) }
                TextButton(onClick = { open = true }) { Text(if (LocalHoldToRead.current) "Preview attachment" else "Preview " + safeMediaName(attachment.name)) }
                if (open) Dialog(onDismissRequest = { open = false },
                    properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
                    var bytes by remember(archive, line) { mutableStateOf<ByteArray?>(null) }
                    var failed by remember(archive, line) { mutableStateOf(false) }
                    DisposableEffect(archive, line) { onDispose { bytes?.fill(0) } }
                    LaunchedEffect(archive, line) {
                        try {
                            if (!mayRead()) { open = false; return@LaunchedEffect }
                            val data = repository.historyPreview(owner, archive.code, line)
                            if (mayRead()) bytes = data else { data.fill(0); open = false }
                        }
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
