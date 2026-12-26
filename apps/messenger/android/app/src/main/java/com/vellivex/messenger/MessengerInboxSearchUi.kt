package com.vellivex.messenger

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

@Composable
internal fun InboxSearchTabs(messages: Boolean, choose: (Boolean) -> Unit) {
    if (maximumChosen()) return
    Row(Modifier.padding(horizontal = 14.dp).fillMaxWidth().clip(CircleShape).background(VxPanel)
        .selectableGroup().padding(3.dp)) {
        for (tab in listOf(false, true)) {
            val selected = tab == messages
            val ink = if (selected) VxInk else VxMuted
            Row(Modifier.weight(1f).clip(CircleShape).background(if (selected) VxBlue else VxPanel)
                .selectable(selected, role = Role.Tab) { choose(tab) }
                .semantics { contentDescription = if (tab) "Search in messages" else "Search in chats" }
                .heightIn(min = 44.dp).padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                Icon(if (tab) Icons.Outlined.Search else Icons.Outlined.Email, null, tint = ink, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (tab) "Messages" else "Chats", color = ink, fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun InboxMessageSearch(
    inbox: InboxController, state: MessengerState, query: String, modifier: Modifier = Modifier,
) {
    if (maximumChosen()) return
    val repository = inbox.repository
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    fun visible() = lifecycle.currentState == Lifecycle.State.RESUMED && !repository.maximumRestricted(inbox.owner) &&
        context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false &&
        context.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
    val owner = inbox.owner
    val verifying = state.verification?.userId
    val blocks by repository.blockSync.collectAsStateWithLifecycle()
    val policy = repository.safetyPolicy(owner)
    val history = LocalChatArchive.current
    val archive = history?.unlocked
    val copies = remember(inbox, archive, blocks, state.rooms, state.connection, state.recovery, state.userId,
        state.selectedRoomId, verifying, policy) {
        archive?.takeIf { it.consent.onlyRoom == null && it.consent.owner == owner && state.selectedRoomId == null &&
            it.consent.current(state, repository.historyStoreId(owner), policy, blocks.current) }?.copies
    }
    var includeCopies by remember(copies) { mutableStateOf(true) }
    val searchCopies = copies.takeIf { includeCopies }
    val needle = inboxSearchNeedle(query)
    var filter by remember(inbox) { mutableStateOf(ChatSearchFilter.All) }
    var archived by remember(inbox) { mutableStateOf(inbox.view == InboxView.Archive) }
    var depth by remember(inbox) { mutableStateOf(InboxSearchDepth.Recent) }
    var revision by remember(inbox) { mutableIntStateOf(0) }
    val rooms = remember(state.rooms, verifying, archived, policy, owner) {
        state.rooms.filter {
            (archived || !it.archived) && policy?.visibleRoom(it)?.inboxReadable(owner, verifying) == true
        }
    }
    // Drop stale results synchronously before starting a new scan. No query,
    // hit, event ID or snippet is written to a saved-state handle.
    var boundaries by remember(inbox, rooms, policy, verifying, needle, filter, blocks, revision, depth, searchCopies) {
        mutableStateOf<List<InboxPageCursor>>(emptyList())
    }
    val after = boundaries.lastOrNull()
    var page by remember(inbox, rooms, policy, verifying, needle, filter, blocks, revision, depth, searchCopies, after) {
        mutableStateOf(InboxMessagePage())
    }
    LaunchedEffect(inbox, rooms) {
        repository.inboxChanges.collect { changed ->
            if (rooms.any { it.id == changed }) revision++
        }
    }
    LaunchedEffect(lifecycle, inbox, rooms, policy, verifying, needle, filter, blocks, revision, depth, searchCopies, after) {
        if (needle.isEmpty() || policy == null || rooms.isEmpty()) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                delay(280L)
                var checkedState: MessengerState? = null
                fun current(): Boolean {
                    if (!visible()) return false
                    if (searchCopies == null) return true
                    val consent = searchCopies.consent
                    val latest = repository.state.value
                    val status = repository.blockSync.value
                    if (history?.unlocked?.copies !== searchCopies || latest.selectedRoomId != null ||
                        repository.safetyPolicy(owner) !== policy || repository.historyStoreId(owner) != consent.store ||
                        !status.current || status != blocks) return false
                    // Recheck the full audience once per immutable state, not once per room.
                    if (latest !== checkedState) {
                        if (!consent.current(latest, consent.store, policy, true)) return false
                        checkedState = latest
                    }
                    return true
                }
                searchInboxPage(owner, rooms, policy, verifying, needle, filter, depth, after, searchCopies,
                    read = { room, store ->
                        if (current()) repository.localInboxSnapshot(owner, room, false, depth, store) else null
                    }, progress = { page = if (current()) it else InboxMessagePage() })
            } finally {
                if (!visible()) page = InboxMessagePage()
            }
        }
    }
    InboxMessageResults(state, rooms, inbox.value?.privateContacts.orEmpty(), policy,
        needle, filter, { filter = it }, archived, { archived = !archived }, page, modifier,
        depth = depth, changeDepth = { depth = it }, pageNumber = boundaries.size + 1,
        newer = { boundaries = boundaries.dropLast(1) },
        older = { if (boundaries.lastOrNull() === after) page.next?.let { boundaries = boundaries + it } },
        copies = searchCopies, toggleCopies = if (copies == null) null else ({ includeCopies = !includeCopies }),
        openCopy = { hit ->
            if (visible() && history != null && searchCopies != null && history.unlocked?.copies === searchCopies &&
                hit in page.results) inbox.openRestoredMessage(hit, history)
        },
        retry = { revision++ }, open = {
            if (visible() && history?.opening == null && it in page.results) inbox.openMessage(it)
        })
}

@Composable
internal fun InboxMessageResults(
    state: MessengerState, rooms: List<MessengerRoom>, contacts: Map<String, PrivateContact>,
    policy: MessengerSafetyPolicy?, needle: String, filter: ChatSearchFilter, choose: (ChatSearchFilter) -> Unit,
    archived: Boolean, toggleArchived: () -> Unit, page: InboxMessagePage, modifier: Modifier = Modifier,
    depth: InboxSearchDepth = InboxSearchDepth.Recent, changeDepth: ((InboxSearchDepth) -> Unit)? = null,
    pageNumber: Int = 1, newer: () -> Unit = {}, older: () -> Unit = {},
    copies: RestoredChatCopies? = null, toggleCopies: (() -> Unit)? = null,
    openCopy: (InboxRestoredHit) -> Unit = {},
    retry: () -> Unit, open: (InboxMessageHit) -> Unit,
) {
    // A page already computed before protection changed must not disclose even its hit count.
    if (maximumChosen()) return
    val owner = state.userId ?: return
    val shown = page.forUnlock(copies)
    val byId = remember(rooms) { rooms.associateBy { it.id } }
    val searching = needle.isNotEmpty() && shown.scanned < rooms.size
    val list = rememberLazyListState()
    val extended = depth == InboxSearchDepth.Extended
    val paged = !searching && (pageNumber > 1 || shown.next != null)
    LaunchedEffect(needle, filter, archived, depth, pageNumber, copies) { list.scrollToItem(0) }
    LazyColumn(modifier.fillMaxWidth(), state = list, contentPadding = PaddingValues(14.dp, 6.dp, 14.dp, 18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            val chips = FilterChipDefaults.filterChipColors(containerColor = VxRaised, labelColor = VxMuted,
                selectedContainerColor = VxBlue, selectedLabelColor = VxInk)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                FilterChip(archived, onClick = toggleArchived, shape = CircleShape, colors = chips, border = null,
                    label = { Text("Include archived") })
                if (toggleCopies != null) FilterChip(copies != null, onClick = toggleCopies,
                    shape = CircleShape, colors = chips, border = null, label = { Text("Restored copies") })
                for (option in ChatSearchFilter.entries.filter { it != ChatSearchFilter.Pinned }) {
                    FilterChip(filter == option, onClick = { choose(option) }, shape = CircleShape, colors = chips, border = null,
                        label = { Text(option.label) })
                }
            }
            if (rooms.isNotEmpty() && changeDepth != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val coverage = if (copies == null)
                        (if (extended) "Up to 1,000 per chat on this phone" else "Up to 200 per chat on this phone")
                    else "Up to ${depth.limit} live per chat plus unlocked copies"
                    Text(coverage,
                        modifier = Modifier.weight(1f), color = VxMuted, fontSize = 13.sp, lineHeight = 17.sp)
                    TextButton(onClick = {
                        changeDepth(if (extended) InboxSearchDepth.Recent else InboxSearchDepth.Extended)
                    }) { Text(if (extended) "Recent only" else "Search older messages", color = VxBlue) }
                }
            }
            if (searching) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        if (needle.isEmpty() || rooms.isEmpty()) item {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(23.dp)).background(Brush.linearGradient(
                listOf(VxRaised, VxPanel))).vxContours().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.Lock, null, tint = VxBlue)
                Text(if (needle.isEmpty()) "Find a word or filename" else "No verified chats to search",
                    color = VxWhite, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text("Search stays on this phone. It covers available messages in verified chats, groups and Note to Self.",
                    color = VxWhite, fontSize = 14.sp, lineHeight = 20.sp)
                Text(if (copies == null) "Disappearing messages, view-once media and restored copies stay out of results."
                    else "Local backups are read only. Live messages take priority. Timed and view-once items are excluded.",
                    color = VxMuted, fontSize = 13.sp, lineHeight = 18.sp)
            }
        } else {
            item {
                val label = when {
                    searching -> "Searching chats · ${shown.scanned} of ${rooms.size}"
                    paged && shown.results.isEmpty() -> "Results changed. Try searching again."
                    paged -> "Page $pageNumber · ${shown.total} matches"
                    shown.total == 0 -> "No matching messages"
                    shown.total == 1 -> "1 matching message"
                    else -> "${shown.total} matching messages"
                }
                Text(label, fontWeight = FontWeight.SemiBold, color = VxBlue, fontSize = 15.sp)
                if (paged) InboxPageButtons(pageNumber, shown.next != null, newer, older)
            }
            items(shown.results, key = { "${it.cursor.room.length}:${it.cursor.room}${it.cursor.event}" }) { hit ->
                val room = byId[hit.cursor.room] ?: return@items
                if (policy == null) return@items
                val title = room.privateNickname(contacts) ?: room.title
                when (hit) {
                    is InboxMessageHit -> if (hit.current(owner, room, policy, state.verification?.userId))
                        InboxMessageTile(room, title, hit, hit.sender == owner, needle, !state.busy) { open(hit) }
                    is InboxRestoredHit -> if (hit.resolve(copies, owner, room, policy, state.verification?.userId) != null)
                        InboxMessageTile(room, title, hit, false, needle, !state.busy) { openCopy(hit) }
                }
            }
            if (!searching) item {
                Column {
                    if (paged && shown.results.size > 8) InboxPageButtons(pageNumber, shown.next != null, newer, older)
                    if (shown.unavailable > 0) {
                        Text("Couldn’t check ${shown.unavailable} of ${rooms.size} chats.", color = VxMuted)
                        TextButton(onClick = retry) { Text("Try again") }
                    }
                    Text(if (copies == null) "Only messages available on this phone were searched. Open a chat to load earlier messages or search unlocked restored copies."
                        else "Local copies are read only. Opening a result rechecks the chat and uses your usual read receipt settings.",
                        color = VxMuted, fontSize = 13.sp, lineHeight = 18.sp)
                }
            }
        }
    }
}

@Composable
private fun InboxPageButtons(page: Int, hasOlder: Boolean, newer: () -> Unit, older: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = newer, enabled = page > 1) { Text("Newer results") }
        TextButton(onClick = older, enabled = hasOlder) { Text("Older results") }
    }
}

@Composable
private fun InboxMessageTile(
    room: MessengerRoom, title: String, hit: InboxSearchResult, own: Boolean, needle: String,
    enabled: Boolean, open: () -> Unit,
) {
    val snippet = remember(hit, needle) {
        buildAnnotatedString {
            append(hit.excerpt)
            val at = hit.excerpt.indexOf(needle, ignoreCase = true)
            if (at >= 0) addStyle(SpanStyle(color = VxInk, background = VxBlue,
                fontWeight = FontWeight.Bold), at, at + needle.length)
        }
    }
    val shape = RoundedCornerShape(20.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(VxPanel).border(1.dp, VxRaised, shape)
        .clickable(enabled = enabled, role = Role.Button, onClick = open).padding(13.dp),
        horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        VxAvatar(title, room.id, 40.dp, group = room.isGroup, notes = room.selfNotes)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, color = VxWhite,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(inboxTimeLabel(hit.timestamp, System.currentTimeMillis()), color = VxMuted,
                    fontSize = 12.sp, maxLines = 1)
            }
            val sender = when {
                hit is InboxRestoredHit -> "Local backup · Recorded sender · ${hit.sender}"
                own -> "You"
                room.isGroup -> room.members.firstOrNull { it.userId == hit.sender }?.label ?: hit.sender
                else -> null
            }
            val detail = listOfNotNull(sender, "Archived".takeIf { room.archived }).joinToString(" · ")
            if (detail.isNotEmpty()) Text(detail, color = VxSky, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (LocalHoldToRead.current) androidx.compose.ui.text.AnnotatedString("Preview hidden") else snippet, color = VxWhite, maxLines = 3, overflow = TextOverflow.Ellipsis, fontSize = 15.sp, lineHeight = 21.sp)
        }
    }
}
