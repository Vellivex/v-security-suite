package com.vellivex.messenger

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Results always belong to the current visible timeline. No saved-state query or plaintext cache. */
@Composable
internal fun ChatSearchBar(state: MessengerState, actions: MessengerChatActions, list: LazyListState,
    viewport: IntSize, messages: List<ChatTimelineItem>, close: (String?) -> Unit): String? {
    // Drop the query, active search and result dialog together on a protection change.
    if (maximumChosen()) return null
    val focus = remember { FocusRequester() }
    val keyboard = LocalFocusManager.current
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ChatSearchFilter.All) }
    // If a live update removes the last restored match, keep the user's
    // chosen scope until explicitly changed. Never fall back to live results.
    var restoredOnly by remember(state.userId, state.selectedRoomId) { mutableStateOf(false) }
    val hasRestored = messages.size > state.messages.size
    var filtersOpen by remember { mutableStateOf(false) }
    var resultsOpen by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(EarlierSearchResult.More) }
    var revision by remember { mutableIntStateOf(0) }
    var selectedId by remember(query, filter, restoredOnly) { mutableStateOf<String?>(null) }
    var matches by remember(query, filter, messages, restoredOnly) { mutableStateOf<List<ChatTimelineItem>?>(null) }
    val searching = restoredOnly || query.isNotBlank() || filter != ChatSearchFilter.All
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(query, filter, messages, restoredOnly) {
        val needle = query
        val scope = filter
        val copies = restoredOnly
        matches = withContext(Dispatchers.Default) {
            searchChatTimeline(messages, state.userId, needle, scope, restoredOnly = copies) { ensureActive() }
        }
    }
    val hits = matches.orEmpty()
    val current = if (hits.isEmpty()) -1 else hits.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val target = hits.getOrNull(current)?.id
    val index = if (target == null) -1 else messages.chatPosition(target)
    LaunchedEffect(target, index, viewport, revision) {
        if (index >= 0 && viewport.height > 0) {
            selectedId = target
            // The first item contains the conversation encryption notice.
            list.scrollToItem(index + 1)
        }
    }
    fun select(id: String) {
        selectedId = id
        resultsOpen = false
        keyboard.clearFocus()
        revision++
    }
    val largerPage = actions.earlierSearch != null &&
        state.selectedRoom?.inboxReadable(state.userId.orEmpty(), state.verification?.userId) == true
    fun earlier(extended: Boolean) {
        if (loading || state.busy || (extended && !largerPage)) return
        keyboard.clearFocus()
        loading = true
        val load = actions.earlierSearch
        if (load != null) load(extended) { result ->
            loading = false
            history = result
        } else actions.earlier { remaining ->
            loading = false
            history = if (remaining) EarlierSearchResult.More else EarlierSearchResult.Start
        }
    }
    BackHandler { close(target) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        OutlinedTextField(query, { query = it.take(128) }, singleLine = true,
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            label = { Text("Text, sender or filename") },
            leadingIcon = {
                IconButton(onClick = { close(target) }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Close conversation search")
                }
            },
            trailingIcon = {
                if (query.isNotEmpty()) IconButton(onClick = { query = ""; focus.requestFocus() }) {
                    Icon(Icons.Outlined.Close, "Clear search")
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onSearch = { keyboard.clearFocus(); revision++ }))
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Box {
                TextButton(onClick = { filtersOpen = true }, modifier = Modifier.semantics {
                    contentDescription = "Filter conversation search"
                }) { Text((if (restoredOnly) "Restored · " else "") + filter.label + " ▾") }
                DropdownMenu(filtersOpen, onDismissRequest = { filtersOpen = false }, containerColor = VxRaised) {
                    if (hasRestored || restoredOnly) DropdownMenuItem(colors = vxMenuItemColors(),
                        text = { Text(if (restoredOnly) "Include live messages" else "Restored messages only") },
                        onClick = { restoredOnly = !restoredOnly; filtersOpen = false; keyboard.clearFocus() })
                    for (option in ChatSearchFilter.entries) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text(option.label) },
                        onClick = { filter = option; filtersOpen = false; keyboard.clearFocus() })
                }
            }
            if (searching) {
                if (current >= 0) {
                    TextButton(onClick = { keyboard.clearFocus(); resultsOpen = true }) {
                        Text("${current + 1} of ${hits.size}")
                    }
                    IconButton(onClick = { hits.getOrNull(current + 1)?.let { select(it.id) } },
                        enabled = current < hits.lastIndex) { Icon(Icons.Outlined.KeyboardArrowUp, "Older match") }
                    IconButton(onClick = { hits.getOrNull(current - 1)?.let { select(it.id) } },
                        enabled = current > 0) { Icon(Icons.Outlined.KeyboardArrowDown, "Newer match") }
                } else Text(if (matches == null) "Searching…" else "No matches")
            } else Text("Search loaded messages or choose a filter", style = MaterialTheme.typography.labelSmall)
        }
        if (searching && !restoredOnly) when (history) {
            EarlierSearchResult.Start -> Text("Start of conversation reached", style = MaterialTheme.typography.labelSmall)
            EarlierSearchResult.Limit -> Text("Search limit reached · 5,000 messages", style = MaterialTheme.typography.labelSmall)
            else -> Row(Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween) {
                TextButton(onClick = { earlier(false) }, enabled = !loading && !state.busy,
                    modifier = Modifier.semantics { contentDescription = "Search earlier messages" }) {
                    Text(when {
                        loading -> "Loading…"
                        history == EarlierSearchResult.Retry -> "Try again"
                        else -> "Earlier"
                    })
                }
                if (largerPage) TextButton(onClick = { earlier(true) }, enabled = !loading && !state.busy) {
                    Text("Load up to 500 earlier messages")
                }
            }
        }
    }
    if (resultsOpen) AlertDialog(onDismissRequest = { resultsOpen = false },
        title = { Text("Search results") }, text = {
            val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
            LazyColumn(Modifier.heightIn(max = 340.dp)) {
                items(hits, key = { it.id }) { msg ->
                    TextButton(onClick = { select(msg.id) }) {
                        Column(Modifier.fillMaxWidth()) {
                            val sender = when (msg) {
                                is ChatTimelineItem.Live -> if (msg.message.own) "You" else msg.message.sender
                                is ChatTimelineItem.Restored -> "Local backup · " + msg.line.sender
                            }
                            Text(sender + " · " + date.format(Date(msg.timestampMillis)), maxLines = 1,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                            val summary = when (msg) {
                                is ChatTimelineItem.Live -> replySummary(msg.message)
                                is ChatTimelineItem.Restored -> parseChatDisplay(msg.line.body).text
                                    .ifBlank { msg.line.attachment?.name.orEmpty() }
                            }
                            Text(if (LocalHoldToRead.current) "Preview hidden" else summary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { resultsOpen = false }) { Text("Close") } })
    return target
}
