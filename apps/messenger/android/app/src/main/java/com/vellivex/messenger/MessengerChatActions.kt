package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

// Draw once per size change. A chosen wallpaper always replaces this pattern.
internal fun Modifier.conversationBackdrop() = drawWithCache {
    val wash = Brush.linearGradient(listOf(VxBlue.copy(alpha = .08f), Color.Transparent, VxSky.copy(alpha = .07f)))
    val gap = 56.dp.toPx()
    val glint = 3.dp.toPx()
    val faint = VxSky.copy(alpha = .125f)
    val light = VxBlue.copy(alpha = .14f)
    val hairline = Stroke(0.85.dp.toPx())
    onDrawBehind {
        drawRect(wash)
        // Offset every other row to keep the pattern independent of message alignment.
        for (row in 0..(size.height / gap).toInt()) {
            for (col in 0..(size.width / gap).toInt()) {
                val x = gap * (col + if (row % 2 == 0) 0.35f else 0.85f)
                val y = gap * (row + 0.4f)
                when ((col * 5 + row * 3) % 11) {
                    1 -> drawCircle(faint, glint, Offset(x, y), style = hairline)
                    6 -> {
                        drawLine(light, Offset(x - glint, y), Offset(x + glint, y), hairline.width)
                        drawLine(light, Offset(x, y - glint), Offset(x, y + glint), hairline.width)
                    }
                    else -> drawCircle(faint, glint / 3, Offset(x, y))
                }
            }
        }
    }
}

internal class MessengerChatActions(
    val reply: (String, String, () -> Unit) -> Unit,
    val react: (String, String, Boolean) -> Unit,
    val edit: (String, String, (Boolean) -> Unit) -> Unit = { _, _, done -> done(false) },
    val forward: (String, String, (Boolean) -> Unit) -> Unit = { _, _, done -> done(false) },
    val timed: (String, ChatExpiry, String?, () -> Unit) -> Unit = { _, _, _, _ -> },
    val earlier: ((Boolean) -> Unit) -> Unit = { it(false) },
    val earlierSearch: ((Boolean, (EarlierSearchResult) -> Unit) -> Unit)? = null,
    val setPinned: (Boolean) -> Unit = {},
    val pinMessage: ((String, Boolean, Long) -> Unit)? = null,
    val reviewed: ((String, String?, SitePreview?, TextTimerReview, () -> Unit) -> Unit)? = null,
)

internal fun replySummary(message: MessengerMessage?): String {
    if (message == null) return "Earlier message"
    if (message.expiresAt != null && message.attachment != null) return "Disappearing media"
    if (message.attachment != null) return safeMediaName(message.attachment.name)
    messengerTransferName(message.text)?.let { return it }
    return parseChatDisplay(message.text).text.take(100).replace(Regex("\\s+"), " ").trim().ifEmpty { "Message" }
}

@Composable
internal fun MessageActionsMenu(message: MessengerMessage, reply: (() -> Unit)?, react: (String, Boolean) -> Unit,
    edit: (() -> Unit)? = null, forward: (() -> Unit)? = null,
    safety: (() -> Unit)? = null, active: Boolean = true, pin: ((Long) -> Unit)? = null,
    plan: (() -> Unit)? = null) {
    var pinning by remember(message.id) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }, modifier = Modifier.size(32.dp).semantics {
            if (active && reply != null) customActions = listOf(CustomAccessibilityAction("Reply") { reply(); true })
        }) {
            Icon(Icons.Outlined.MoreVert, "Message actions", Modifier.size(19.dp), tint = Color(0xFFD0E4EB))
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, shape = RoundedCornerShape(20.dp),
            containerColor = VxRaised) {
            if (active && reply != null) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Reply") },
                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, tint = VxBlue) }, onClick = { menu = false; reply() })
            if (active && plan != null) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Add to My Day") },
                leadingIcon = { Icon(Icons.Outlined.Star, null, tint = VxSky) }, onClick = { menu = false; plan() })
            if (active && edit != null && message.canEdit()) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Edit") },
                leadingIcon = { Icon(Icons.Outlined.Edit, null, tint = VxBlue) }, onClick = { menu = false; edit() })
            if (active && forward != null && message.canForward()) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Forward") },
                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Send, null, tint = VxBlue) }, onClick = { menu = false; forward() })
            if (active) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("React") },
                leadingIcon = { Icon(Icons.Outlined.Face, null, tint = VxBlue) }, onClick = { menu = false; picking = true })
            if (active && pin != null && message.canPinMessage()) DropdownMenuItem(colors = vxMenuItemColors(),
                text = { Text(if (message.messagePinned) "Unpin message" else "Pin message for everyone") },
                leadingIcon = { Icon(Icons.Outlined.Star, null, tint = VxSky) },
                onClick = { menu = false; if (message.messagePinned) pin(0L) else pinning = true })
            if (safety != null) {
                if (active) HorizontalDivider(color = Color(0x247F96B8))
                DropdownMenuItem(colors = vxMenuItemColors(), text = { Text(if (message.own) "Delete message" else "Delete, block or report",
                    color = Color(0xFFFF929B)) }, leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = Color(0xFFFF929B)) },
                    onClick = { menu = false; safety() })
            }
        }
    }
    if (pinning && pin != null) AlertDialog(onDismissRequest = { pinning = false }, title = { Text("Pin for everyone") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Choose how long to pin this message. A fourth pin replaces the oldest. Timed messages cannot be pinned.")
            for ((duration, title) in pinDurations)
                TextButton(onClick = { pinning = false; pin(duration) }) { Text(title) }
        } }, confirmButton = { TextButton(onClick = { pinning = false }) { Text("Cancel") } })
    if (picking) AlertDialog(onDismissRequest = { picking = false }, title = { Text("React to message") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            var custom by remember { mutableStateOf("") }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                for (emoji in MESSENGER_REACTIONS) {
                    val mine = message.reactions.any { it.emoji == emoji && it.mine }
                    TextButton(onClick = { picking = false; react(emoji, !mine) }, modifier = Modifier.semantics {
                        contentDescription = if (mine) "Remove $emoji reaction" else "Add $emoji reaction"
                    }) { Text(emoji) }
                }
            }
            OutlinedTextField(custom, { if (it.length <= 48) custom = it }, singleLine = true,
                label = { Text("Emoji from your keyboard") })
            if (custom.isNotEmpty()) {
                val mine = message.reactions.any { it.emoji == custom && it.mine }
                TextButton(enabled = validChatReaction(custom), onClick = { picking = false; react(custom, !mine) }) {
                    Text(if (mine) "Remove reaction" else "Add reaction")
                }
            }
        } }, confirmButton = { TextButton(onClick = { picking = false }) { Text("Close") } })
}

@Composable
internal fun ReactionCounts(message: MessengerMessage, enabled: Boolean, react: (String, Boolean) -> Unit) {
    if (message.reactions.isEmpty()) return
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        for (reaction in message.reactions) {
            TextButton(onClick = { react(reaction.emoji, !reaction.mine) }, enabled = enabled,
                colors = ButtonDefaults.textButtonColors(
                    containerColor = if (reaction.mine) VxBlue else Color(0x800C151B),
                    contentColor = if (reaction.mine) VxInk else VxWhite),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.padding(end = 5.dp).semantics {
                    contentDescription = "${reaction.emoji}, ${reaction.count} reactions" + if (reaction.mine) ", including yours" else ""
                }) { Text("${reaction.emoji} ${reaction.count}") }
        }
    }
}

@Composable
internal fun ChatEditDialog(message: MessengerMessage, actions: MessengerChatActions,
    keyboard: ChatKeyboard? = null, close: () -> Unit) {
    var draft by remember(message.id) { mutableStateOf(message.text) }
    var saving by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text("Edit message") }, text = {
        if (!protectedMessageField(keyboard, "Message", draft, { draft = it }, 4096, !saving))
            PrivateClipboardProvider {
                OutlinedTextField(draft, { if (it.encodeToByteArray().size <= 4096) draft = it }, label = { Text("Message") })
            }
    }, confirmButton = { TextButton(onClick = {
        saving = true
        actions.edit(message.id, draft) { ok -> saving = false; if (ok) { keyboard?.sent(); close() } }
    }, enabled = !saving && draft.isNotBlank() && draft != message.text) { Text("Save") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
internal fun ChatForwardDialog(message: MessengerMessage, rooms: List<MessengerRoom>, actions: MessengerChatActions, close: () -> Unit) {
    var selected by remember(message.id) { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    val recipient = rooms.find { it.id == selected }
    AlertDialog(onDismissRequest = close, title = { Text("Forward message") }, text = { Column {
        HeldMessage(message.id) { Text(replySummary(message)) }
        if (message.attachment != null) Text("Forwarding encrypts a new copy. The destination’s shared timer applies to supported attachments.")
        if (rooms.isEmpty()) Text("No other verified conversations.")
        LazyColumn(Modifier.heightIn(max = 230.dp)) {
            items(rooms, key = { it.id }) { room ->
                TextButton(onClick = { selected = room.id }) {
                    Text((if (room.id == selected) "✓ " else "") + room.title + (if (room.isGroup) " (group)" else ""))
                }
            }
        }
    } }, confirmButton = { TextButton(onClick = {
        if (recipient != null) {
            sending = true
            actions.forward(message.id, recipient.id) { ok -> sending = false; if (ok) close() }
        }
    }, enabled = !sending && recipient != null) { Text("Forward") } }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
internal fun AccountTextTimerDialog(repository: MatrixRepository, account: String, close: () -> Unit) {
    val drafts = LocalTextDrafts.current?.takeIf { it.owner == account }
    val scope = rememberCoroutineScope()
    var current by remember(account) { mutableStateOf<ChatTimerChoice?>(null) }
    var loading by remember(account) { mutableStateOf(true) }
    var saving by remember(account) { mutableStateOf(false) }
    var error by remember(account) { mutableStateOf<String?>(null) }
    LaunchedEffect(account, loading) {
        if (loading) {
            current = repository.personalTextTimers(account)?.accountDefault
            loading = false
        }
    }
    val choice = current
    if (choice == null) {
        AlertDialog(onDismissRequest = close, title = { Text("Default disappearing timer") },
            text = { Text(if (loading) "Checking this phone’s settings…" else "Couldn’t check your text timer.") },
            confirmButton = { if (!loading) TextButton(onClick = { loading = true }) { Text("Retry") } },
            dismissButton = { TextButton(onClick = close) { Text("Close") } })
        return
    }
    ChatExpiryDialog(choice.duration, true, saving, error, select = { next ->
        if (!saving) {
            saving = true
            scope.launch {
                try {
                    if (repository.setDefaultTextTimer(account, next)) {
                        if (next.duration != null) drafts?.discardInherited()
                        close()
                    } else error = "Couldn’t save your timer. Reopen settings to check it."
                } finally { saving = false }
            }
        }
    }, inherit = null, close = close, forAccount = true, personalStatus = "On this phone · " + (choice.duration?.label ?: "Off"))
}

@Composable
internal fun ChatExpiryDialog(selected: ChatExpiry?, forConversation: Boolean, saving: Boolean, error: String?,
    select: (ChatTimerChoice) -> Unit, inherit: (() -> Unit)?, close: () -> Unit, incoming: Boolean = false, shared: Boolean = false, editable: Boolean = true,
    sharedStatus: String? = null, forAccount: Boolean = false, personalStatus: String? = null,
    incomingMedia: Boolean = false, group: Boolean = false, openingOptions: (@Composable () -> Unit)? = null) {
    AlertDialog(onDismissRequest = { if (!saving) close() },
        title = { Text(when {
            shared -> "Shared message timer"
            incomingMedia -> "Incoming attachments"
            incoming -> "Timers for incoming messages"
            forAccount -> "Default disappearing timer"
            forConversation -> "Default timer for my texts"
            else -> "Timer for next text"
        }) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            personalStatus?.let {
                Surface(Modifier.fillMaxWidth(), color = VxBlue.copy(alpha = .14f), shape = RoundedCornerShape(14.dp)) {
                    Text(it, color = VxSky, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.titleSmall)
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (shared) {
                sharedStatus?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                Text("The creator sets a maximum for new texts, replies, locations, polls and supported attachments. Update every phone. Older versions can keep copies.")
                Text("A permanent file can be forwarded here if it supports this timer. Disappearing messages cannot be forwarded. View once and profile photos are unavailable with this timer. Calls and V Cipher packages stay unchanged.")
                Text("The timer starts when the server receives a message. Earlier deadlines stay in place. After reconnecting, Messenger checks available timer changes before showing messages. Older apps or backups may keep copies. The server sees when settings change.")
                if (!editable) Text("Only the creator can change this timer. Reconnect to check for updates.")
            } else if (incomingMedia) {
                val source = if (group) "other members of this group" else "this contact"
                Text("Hide new photos, videos, voice notes and files from $source on this phone. Timing starts when the server receives the attachment, even if unopened. An earlier sender deadline still wins.")
                Text("You can’t save or forward these files. Files without a private preview won’t open. View-once items still open only once.", style = MaterialTheme.typography.bodySmall)
                Text("Turning this off leaves earlier deadlines in place. Other phones and encrypted history keep their copies. Signing out clears this rule and can restore hidden attachments.", style = MaterialTheme.typography.bodySmall)
                Text("Attachment limit · " + (selected?.label ?: "Off"), style = MaterialTheme.typography.titleSmall)
            } else if (incoming) {
                Text(if (group) "Hide new messages from other members on this phone only. This keeps your own messages and group settings unchanged. Texts and attachments have separate timers. Earlier deadlines always win."
                    else "Hide new messages from this contact on this phone. Texts and attachments have separate timers. Earlier deadlines always win.")
                openingOptions?.invoke()
                Text("Calls are unaffected. Other phones and encrypted history keep their copies. Signing out clears these rules and can restore hidden messages.", style = MaterialTheme.typography.bodySmall)
                Text("Fixed text limit · " + (selected?.label ?: "Off"), style = MaterialTheme.typography.titleSmall)
                Text("Starts when the server receives a text, even if unread. Turning this limit off keeps any after-reading timer.",
                    style = MaterialTheme.typography.bodySmall)
            } else {
                if (forAccount) {
                    Text("Applies to new texts and replies in all existing and new chats on this phone. A chat’s own setting, including Off, takes priority.")
                    Text("Turning this on clears drafts in chats using this default. A timer change can put scheduled texts on hold. Signing out clears the setting.",
                        style = MaterialTheme.typography.bodySmall)
                } else if (forConversation) {
                    Text("Applies to new texts and replies in this chat on this phone. Choose Off to opt out of your account default.")
                }
                Text("A shorter shared timer still applies.", style = MaterialTheme.typography.bodySmall)
            }
            if (selected != null && selected !in ChatExpiry.entries) Text("Current timer · ${selected.label}")
            if (inherit != null) TextButton(enabled = !saving, onClick = inherit) {
                Text(if (forConversation) "Use account default" else "Use conversation default")
            }
            if (editable) for (choices in (listOf(null) + ChatExpiry.entries.sortedBy { it.millis }).chunked(2)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (duration in choices) {
                        val active = selected == duration
                        TextButton(enabled = !saving, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            colors = ButtonDefaults.textButtonColors(
                                containerColor = VxBlue.copy(alpha = if (active) .24f else .07f),
                                contentColor = if (active) VxSky else MaterialTheme.colorScheme.onSurface),
                            shape = RoundedCornerShape(14.dp), onClick = { select(ChatTimerChoice(duration)) }) {
                            Text((if (active) "✓ " else "") + (duration?.label ?: "Off"))
                        }
                    }
                }
            }
            if (editable) CustomChatTimer(saving, select)
            if (!incoming && !incomingMedia && !shared) {
                if (forConversation) Text("You can adjust the timer for a new attachment up to the shared limit. V Cipher packages are unaffected.",
                    style = MaterialTheme.typography.bodySmall)
                Text("Timing starts when the server receives the message. Updated Messenger apps hide it at expiry. Older apps, encrypted history, backups and saved copies can keep it.",
                    style = MaterialTheme.typography.bodySmall)
            }
        } }, confirmButton = { TextButton(enabled = !saving, onClick = close) { Text("Close") } })
}

@Composable
internal fun SharedTimerDialog(repository: MatrixRepository, account: String, room: MessengerRoom, close: () -> Unit) {
    val current = ChatExpiry.fromMillis(room.sharedTextMillis)
    var saving by remember(account, room.id) { mutableStateOf(false) }
    var error by remember(account, room.id) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val status = when {
        room.sharedTimerUnavailable -> "Checking the shared timer. Messages stay hidden until the check finishes. Reconnect if needed."
        else -> "Shared timer · " + (current?.label ?: "Off") +
            if (room.earlierTimersUnavailable) ". Earlier messages are hidden because their timers could not be verified." else ""
    }
    ChatExpiryDialog(current, true, saving, error, select = { choice ->
        if (!saving) {
            saving = true
            scope.launch {
                try {
                    if (repository.setSharedTimer(account, room.id, choice)) close()
                    else error = "Couldn’t confirm the new setting. Reconnect and check again."
                } finally { saving = false }
            }
        }
    }, inherit = null, close = close, shared = true, editable = room.canSetSharedTimer, sharedStatus = status)
}

@Composable
internal fun IncomingTimerDialog(repository: MatrixRepository, account: String, room: String, group: Boolean = false, close: () -> Unit) {
    val timers = repository.safetyPolicy(account)?.incomingTimers
    val current = timers?.active(room)
    val window = timers?.afterOpening(room)
    val read = timers?.afterReading(room)
    val media = timers?.activeMedia(room)
    var editingMedia by remember(account, room) { mutableStateOf(false) }
    var editingRead by remember(account, room) { mutableStateOf(false) }
    var editingWindow by remember(account, room) { mutableStateOf(false) }
    var saving by remember(account, room) { mutableStateOf(false) }
    var error by remember(account, room) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    if (editingMedia) {
        ChatExpiryDialog(media, true, saving, error, select = { choice ->
            if (!saving) {
                saving = true
                scope.launch {
                    try {
                        if (repository.setIncomingMediaTimer(account, room, choice)) close()
                        else error = "Couldn’t save this timer. Check your phone clock and conversation."
                    } finally { saving = false }
                }
            }
        }, inherit = null, close = { editingMedia = false; error = null }, incomingMedia = true, group = group, editable = timers != null)
        return
    }
    if (editingRead) {
        ReadingTimerDialog(current, read, saving, error, group = group, choose = { choice ->
            if (!saving) {
                saving = true
                scope.launch {
                    try {
                        if (repository.setReadingTimer(account, room, current, choice)) close()
                        else error = if (group) "Reconnect and check group verification and the incoming limit."
                            else "Couldn’t save the reading timer. Check the contact and incoming limit."
                    } finally { saving = false }
                }
            }
        }, close = { editingRead = false; error = null })
        return
    }
    if (!group && editingWindow && current != null) {
        OpeningTimerDialog(current, window, saving, error, choose = { choice ->
            if (!saving) {
                saving = true
                scope.launch {
                    try {
                        if (repository.setOpeningTimer(account, room, current, choice)) close()
                        else error = "Couldn’t save the opening timer. Check the contact and incoming limit."
                    } finally { saving = false }
                }
            }
        }, close = { editingWindow = false; error = null })
        return
    }
    ChatExpiryDialog(current, true, saving, error, select = { choice ->
        if (!saving) {
            saving = true
            scope.launch {
                try {
                    if (repository.setIncomingTimer(account, room, choice)) close()
                    else error = "Couldn’t save this timer. Check your phone clock and conversation."
                } finally { saving = false }
            }
        }
    }, inherit = null, close = close, incoming = true, group = group, editable = timers != null, openingOptions = {
        TextButton(enabled = timers != null && !saving, onClick = { editingMedia = true; error = null }) {
            Text("Incoming attachments · " + (media?.label ?: "Off"))
        }
        Text("Texts and replies", style = MaterialTheme.typography.titleSmall)
        TextButton(enabled = timers != null && !saving && window == null,
            onClick = { editingRead = true; error = null }) {
            Text("After reading · " + (read?.label ?: "Off"))
        }
        if (!group) {
            if (window != null) Text("Turn off After opening to use automatic reading.", style = MaterialTheme.typography.bodySmall)
            if (read != null) Text("Turn off After reading to use the one-time viewer.", style = MaterialTheme.typography.bodySmall)
            else if (current != null && current.millis > OPEN_TEXT_WINDOWS.first()) {
                TextButton(enabled = !saving, onClick = { editingWindow = true; error = null }) {
                    Text("After opening · " + (window?.label ?: "Off"))
                }
                if (window != null) Text("Choosing a new incoming limit resets the opening timer for future texts.",
                    style = MaterialTheme.typography.bodySmall)
            } else Text("Set an incoming limit longer than five seconds first to hide texts sooner after opening.",
                style = MaterialTheme.typography.bodySmall)
        }
    })
}
