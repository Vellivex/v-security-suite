package com.vellivex.messenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val LocalInbox = staticCompositionLocalOf<InboxController?> { null }

internal class InboxController(
    val owner: String, val repository: MatrixRepository,
    initial: PersonalInbox? = null,
    private val launch: (suspend () -> Unit) -> Unit,
) {
    var dayRoute by mutableStateOf<DayRoute?>(null)
    var lifeRoute by mutableStateOf<LifeRoute?>(null)
    var wallpaperPicker by mutableStateOf<(() -> Unit)?>(null)
    var value by mutableStateOf<PersonalInbox?>(initial)
        private set
    var view by mutableStateOf(InboxView.All)
        private set
    var selectedFolder by mutableStateOf<String?>(null)
        private set
    var failure by mutableStateOf(false)
        private set
    var writing by mutableStateOf(false)
        private set

    // A failed write must not reveal text after a request to hide it.
    var previewWritePending by mutableStateOf(false)
        private set
    val previewsHidden get() = previewWritePending || value?.hideInboxPreviews != false

    fun togglePreviews() {
        val local = value ?: return
        if (writing) return
        val hide = !previewsHidden
        if (hide) previewWritePending = true
        save(local.copy(hideInboxPreviews = hide)) { previewWritePending = false }
    }

    var searchJump by mutableStateOf<InboxJump?>(null)
        private set

    fun openMessage(hit: InboxMessageHit) {
        if (repository.maximumRestricted(owner)) return
        val state = repository.state.value
        val target = hit.target
        val room = state.rooms.singleOrNull { it.id == target.room } ?: return
        val policy = repository.safetyPolicy(owner) ?: return
        if (searchJump != null || state.busy || state.userId != owner || state.selectedRoomId != null ||
            !hit.current(owner, room, policy, state.verification?.userId)) return
        searchJump = target
        launch {
            try {
                if (searchJump === target && repository.state.value.selectedRoomId == null && !repository.maximumRestricted(owner))
                    repository.openInboxMessage(target)
            } finally {
                if (repository.state.value.selectedRoomId != target.room) consumeJump(target)
            }
        }
    }

    fun openRestoredMessage(hit: InboxRestoredHit, access: ChatArchiveAccess) {
        if (repository.maximumRestricted(owner)) return
        val archive = access.unlocked ?: return
        val state = repository.state.value
        if (searchJump != null || access.opening != null || archive.pending != null ||
            state.busy || state.selectedRoomId != null || state.userId != owner ||
            !repository.consentCurrent(archive.consent)) return
        val room = state.rooms.singleOrNull { it.id == hit.cursor.room } ?: return
        val policy = repository.safetyPolicy(owner) ?: return
        val line = hit.resolve(archive.copies, owner, room, policy, state.verification?.userId) ?: return
        val target = RestoredChatTarget.from(archive.index, line, state, repository.historyStoreId(owner),
            policy, repository.blockSync.value.current) ?: return
        access.opening = target
        archive.pending = target
        launch {
            try {
                if (repository.maximumRestricted(owner) || access.unlocked !== archive || access.opening !== target ||
                    repository.state.value.selectedRoomId != null || !repository.consentCurrent(archive.consent) ||
                    !archive.copies.available(line) || !repository.restoredTargetCurrent(target)) return@launch
                access.searchNavigation = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                repository.openRestoredChat(target)
            } finally {
                if (access.opening === target) {
                    access.opening = null
                    access.searchNavigation = null
                }
                if (repository.state.value.selectedRoomId != target.room && archive.pending === target)
                    archive.pending = null
            }
        }
    }

    fun consumeJump(target: InboxJump) {
        if (searchJump === target) searchJump = null
    }

    suspend fun load() { value = repository.readPersonalInbox(owner) }
    fun choose(next: InboxView, key: String? = null) { selectedFolder = key; view = next }
    // A successful block removes this row immediately. Finish the repository
    // operation in the owner's scope, independent of the lifetime of a list row.
    fun resolveRequest(request: InboxRequest, block: Boolean, done: (Boolean) -> Unit) {
        launch {
            val current = repository.state.value
            val ok = owner == request.account && current.selectedRoomId == null && request.current(current) &&
                if (block) repository.changeBlock(owner, request.inviter, group = false, block = true)
                else current.connection == MessengerConnection.Synced &&
                    repository.declineInvitation(request.room, request)
            done(ok)
        }
    }
    fun save(next: PersonalInbox, done: () -> Unit) {
        if (writing || value == null) return
        writing = true
        failure = false
        launch {
            try {
                if (repository.savePersonalInbox(owner, next)) { value = next; done() }
                else failure = true
            } finally { writing = false }
        }
    }
}

internal data class ChatPalette(val label: String, val backdrop: Color, val bubble: Color)
internal val palettes = listOf(
    ChatPalette("Midnight", VxInk, Color(0xFF254B55)),
    ChatPalette("Forest", Color(0xFF0B1C17), Color(0xFF185140)),
    ChatPalette("Ocean", Color(0xFF06142C), Color(0xFF1E4684)),
    ChatPalette("Orchid", Color(0xFF21162B), Color(0xFF603C74)),
    ChatPalette("Rose", Color(0xFF24151C), Color(0xFF72344C)),
    ChatPalette("Ember", Color(0xFF221812), Color(0xFF694023)),
)

@Composable
internal fun InboxFilters(state: MessengerState, inbox: InboxController) {
    var editing by remember(inbox) { mutableStateOf(false) }
    var original by remember(inbox) { mutableStateOf<String?>(null) }
    val local = inbox.value
    val requests = state.rooms.count { it.membership == MessengerMembership.Invited }
    val display = LocalConfiguration.current
    val gutter = if (display.screenWidthDp < 360 || display.fontScale > 1.25f) 14.dp else 20.dp
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = gutter),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val chips = FilterChipDefaults.filterChipColors(
            containerColor = VxPanel, labelColor = VxMuted, selectedContainerColor = VxBlue.copy(alpha = .16f),
            selectedLabelColor = VxBlue,
        )
        for (mode in InboxView.entries.filter { it != InboxView.Custom }) {
            val active = mode == inbox.view
            FilterChip(selected = active, shape = CircleShape, colors = chips, border = null,
                onClick = { inbox.choose(mode) },
                label = { Text(if (mode == InboxView.Requests && requests > 0) "Requests · $requests" else mode.title,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium) })
        }
        if (!local?.folderOrder.isNullOrEmpty())
            VerticalDivider(Modifier.height(20.dp), color = MaterialTheme.colorScheme.outlineVariant)
        local?.folderOrder?.forEach { name ->
            FilterChip(selected = inbox.selectedFolder == name, shape = CircleShape, colors = chips, border = null, label = {
                Text(if (name.equals(InboxView.Requests.title, ignoreCase = true)) "Folder · $name" else name,
                    fontWeight = if (inbox.selectedFolder == name) FontWeight.Bold else FontWeight.Medium)
            },
                onClick = { inbox.choose(InboxView.Custom, name) })
        }
        if (inbox.selectedFolder != null) TextButton(enabled = !inbox.writing,
            onClick = { original = inbox.selectedFolder; editing = true }) {
            Text("Edit folder")
        }
        TextButton(enabled = local != null && !inbox.writing, onClick = { original = null; editing = true }) { Text("New folder") }
    }
    if (inbox.view == InboxView.Requests) {
        Row(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 6.dp)
            .clip(MaterialTheme.shapes.medium).background(VxPanel).toggleable(
            value = local?.separateRequests == true,
            enabled = local != null && !inbox.writing,
            role = Role.Switch,
            onValueChange = { separate ->
                if (local != null && inbox.value === local) inbox.save(local.copy(separateRequests = separate)) {}
            },
        ).padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("Keep requests separate", style = MaterialTheme.typography.titleSmall)
                Text("Show invitations only here on this phone. Your existing chats stay where they are.",
                    style = MaterialTheme.typography.bodySmall, color = VxMuted)
                if (inbox.failure) Text("Could not save this setting.", color = MaterialTheme.colorScheme.error)
            }
            Switch(checked = local?.separateRequests == true, onCheckedChange = null,
                enabled = local != null && !inbox.writing)
        }
    }
    if (editing && local != null) FolderEditor(inbox, local, original, state.rooms) { editing = false }
}

private enum class ReviewStep { Details, Block, Decline }

@Composable
internal fun InboxPrivacyDialog(inbox: InboxController, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var choice by remember(inbox) { mutableStateOf<Boolean?>(null) }
    var busy by remember(inbox) { mutableStateOf(true) }
    var failed by remember(inbox) { mutableStateOf(false) }
    LaunchedEffect(inbox) {
        choice = inbox.repository.inboxSync(inbox.owner)
        failed = choice == null
        busy = false
    }
    val synced = choice
    AlertDialog(properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!busy) close() },
        title = { Text("Inbox privacy") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (synced != null) {
                    Text(if (synced) "Sync is on" else "On this phone only", style = MaterialTheme.typography.titleMedium)
                    Text("By default, new pins, archive choices and manual read or unread marks stay on this phone until you sign out.")
                    Text("Sync lets the Messenger server see those changes and share them with your other devices. Marking a chat as read also tells the server how far you’ve read.")
                    Text("Switching affects future changes only. Existing local choices still apply here. Earlier synced choices remain on the server.")
                    Text("You can manage read receipts and typing indicators separately in each chat.")
                } else if (busy) Text("Checking your settings…")
                if (failed) Text("Could not confirm your setting. Close and try again.", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            if (synced != null) TextButton(enabled = !busy && !failed, onClick = {
                busy = true
                scope.launch {
                    val saved = inbox.repository.setInboxSync(inbox.owner, synced, !synced)
                    busy = false
                    if (saved) close() else failed = true
                }
            }) { Text(if (synced) "Keep on this phone" else "Sync future changes") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Close") } })
}

@Composable
internal fun InboxRequestReview(room: MessengerRoom, state: MessengerState, inbox: InboxController) {
    val request = room.inboxRequest(inbox.owner)?.takeIf { it.current(state) } ?: return
    var step by remember(request) { mutableStateOf<ReviewStep?>(null) }
    var busy by remember(request) { mutableStateOf(false) }
    var failed by remember(request) { mutableStateOf(false) }
    TextButton(onClick = { failed = false; step = ReviewStep.Details },
        contentPadding = PaddingValues(0.dp)) { Text("Review request") }
    val action = step ?: return
    val enabled = !busy && !state.busy
    val online = state.connection == MessengerConnection.Synced
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!busy) step = null },
        title = { Text(when (action) {
            ReviewStep.Details -> if (request.group) "Group request" else "Message request"
            ReviewStep.Block -> "Block this person?"
            ReviewStep.Decline -> "Decline this request?"
        }) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Inviter’s Vellivex ID", style = MaterialTheme.typography.labelMedium)
                Text(request.inviter, style = MaterialTheme.typography.bodyLarge)
                when (action) {
                    ReviewStep.Details -> {
                        if (request.nameCollision(state, inbox.value?.privateContacts.orEmpty())) Text(
                            "A different chat uses this name. Compare the full ID before accepting.",
                            color = MaterialTheme.colorScheme.error)
                        when {
                            !request.encrypted -> Text("Encryption is unconfirmed. Messenger will not accept this request.",
                                color = MaterialTheme.colorScheme.error)
                            request.group && !request.verifiedInviter ->
                                Text("Verify this inviter in a direct chat before joining the group.")
                            request.group -> Text("The inviter’s key is available. Check the full membership after joining.")
                            else -> Text("You have not joined this chat. Check the ID with the sender before accepting.")
                        }
                        val shared = remember(state.rooms, request) { request.sharedGroups(state) }
                        HorizontalDivider()
                        if (shared.isEmpty()) Text("No shared groups found on this phone.")
                        else {
                            Text("Groups in common · ${shared.size}", style = MaterialTheme.typography.titleSmall)
                            shared.take(5).forEach { Text(it.title, maxLines = 2) }
                            if (shared.size > 5) Text("And ${shared.size - 5} more")
                            Text("Sharing a group does not prove who sent this request.",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (request.encrypted) Text("Tap the invitation above Review request to accept or report it.")
                        OutlinedButton(onClick = { step = ReviewStep.Block }, enabled = enabled,
                            modifier = Modifier.fillMaxWidth()) { Text("Block inviter") }
                        OutlinedButton(onClick = { step = ReviewStep.Decline }, enabled = enabled && online,
                            modifier = Modifier.fillMaxWidth()) { Text("Decline request") }
                        if (!online) Text("Reconnect to decline.")
                    }
                    ReviewStep.Block -> Text("Hide this person’s messages, invitations and calls on this phone. Shared groups pause while they are a member. This block ends if you sign out. The invitation stays pending.")
                    ReviewStep.Decline -> Text("The sender can see that you declined and can invite you again.")
                }
                if (failed) Text("This request could not be updated. Check Messages and try again.",
                    color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            if (action == ReviewStep.Details) TextButton(onClick = { step = null }) { Text("Done") }
            else Button(enabled = enabled && (action == ReviewStep.Block || online), onClick = {
                busy = true
                failed = false
                inbox.resolveRequest(request, block = action == ReviewStep.Block) { ok ->
                    busy = false
                    failed = !ok
                    if (ok) step = null
                }
            }) { Text(if (action == ReviewStep.Block) "Block on this phone" else "Decline") }
        },
        dismissButton = {
            if (action != ReviewStep.Details) TextButton(enabled = !busy, onClick = {
                failed = false
                step = ReviewStep.Details
            }) { Text("Cancel") }
        },
    )
}

@Composable
private fun FolderChoice(label: String, checked: Boolean, enabled: Boolean,
    modifier: Modifier = Modifier, detail: String? = null, choose: (Boolean) -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
        value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = choose),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(label, maxLines = 2)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun FolderEditor(inbox: InboxController, local: PersonalInbox, original: String?,
    rooms: List<MessengerRoom>, close: () -> Unit) {
    var title by remember { mutableStateOf(original.orEmpty()) }
    var members by remember { mutableStateOf(local.folders[original].orEmpty()) }
    var rules by remember { mutableStateOf(local.folderRules[original] ?: FolderRules()) }
    var position by remember { mutableIntStateOf(if (original == null) local.folderOrder.size else local.folderOrder.indexOf(original)) }
    val count = local.folders.size + if (original == null) 1 else 0
    val candidate = remember(local, original, title, members, rules, position) {
        runCatching { local.editFolder(original, title, members, rules, position) }.getOrNull()
    }
    val editable = !inbox.writing && inbox.value === local
    AlertDialog(properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (editable) close() }, title = { Text(if (original == null) "New folder" else "Edit folder") }, text = {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
            item {
                OutlinedTextField(title, { title = it.take(32) }, label = { Text("Folder name") },
                    enabled = editable, singleLine = true, isError = title.isNotBlank() && candidate == null)
                if (title.isNotBlank() && candidate == null) Text("Use a unique name. You can create up to 30 folders.")
                Text("Folders stay on this phone. Removing one keeps your chats.", style = MaterialTheme.typography.bodySmall)
                if (count > 1) {
                    Text("Position ${position + 1} of $count", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton(enabled = editable && position > 0, onClick = { position-- }) { Text("Move earlier") }
                        TextButton(enabled = editable && position < count - 1, onClick = { position++ }) { Text("Move later") }
                    }
                }
                Text("Include automatically", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                FolderChoice("Direct chats", rules.direct, editable) { rules = rules.copy(direct = it) }
                FolderChoice("Group chats", rules.groups, editable) { rules = rules.copy(groups = it) }
                HorizontalDivider()
                Text("Individual chats", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                Text("Tick or untick a chat to override the settings above. Reset follows them again. Archived chats stay hidden until unarchived.",
                    style = MaterialTheme.typography.bodySmall)
                if (inbox.failure) Text("Save failed. Please try again.", color = MaterialTheme.colorScheme.error)
            }
            items(rooms.filter { it.membership == MessengerMembership.Joined }, key = { it.id }) { room ->
                val chosen = room.id in members
                val excluded = room.id in rules.excluded
                val status = when {
                    chosen -> "Always included"
                    excluded -> "Always excluded"
                    else -> "Automatic"
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FolderChoice(room.privateNickname(local.privateContacts) ?: room.title, rules.includes(room, members),
                        editable, Modifier.weight(1f), status + if (room.archived) " · Archived" else "") { include ->
                        members = if (include) members + room.id else members - room.id
                        rules = rules.copy(excluded = if (include) rules.excluded - room.id else rules.excluded + room.id)
                    }
                    if (chosen || excluded) TextButton(enabled = editable, onClick = {
                        members = members - room.id
                        rules = rules.copy(excluded = rules.excluded - room.id)
                    }) { Text("Reset") }
                }
            }
        }
    }, confirmButton = { TextButton(enabled = candidate != null && editable, onClick = {
        if (candidate != null && inbox.value === local) {
            val savedName = title.trim()
            inbox.save(candidate) { inbox.choose(InboxView.Custom, savedName); close() }
        }
    }) { Text("Save") } }, dismissButton = {
        Row {
            if (original != null) TextButton(enabled = editable, onClick = {
                if (inbox.value === local) inbox.save(local.removeFolder(original)) { inbox.choose(InboxView.All); close() }
            }) { Text("Remove folder") }
            TextButton(enabled = editable, onClick = close) { Text("Cancel") }
        }
    })
}

@Composable
internal fun RoomInboxMenu(room: MessengerRoom, inbox: InboxController) {
    var show by remember(room.id) { mutableStateOf(false) }
    val canEdit = inbox.value != null && room.canUsePrivateContact()
    var editContact by remember(inbox.owner, room.id, room.peerId, room.contactKeyRevision, canEdit) {
        mutableStateOf(false)
    }
    val scope = rememberCoroutineScope()
    Box {
        IconButton(onClick = { show = true }, modifier = Modifier.size(48.dp).semantics {
            contentDescription = "Conversation options for ${room.title}"
        }) { Icon(Icons.Outlined.MoreVert, null, modifier = Modifier.size(20.dp), tint = VxDisabled) }
        DropdownMenu(expanded = show, onDismissRequest = { show = false }, containerColor = VxPanel,
            shape = MaterialTheme.shapes.medium) {
            if (canEdit) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Nickname and note") }, enabled = !inbox.writing, onClick = {
                show = false
                editContact = true
            })
            DropdownMenuItem(colors = vxMenuItemColors(), text = { Text(if (room.archived) "Unarchive" else "Archive") }, onClick = {
                show = false
                scope.launch { inbox.repository.changeInboxStatus(room.id, archived = !room.archived) }
            })
            DropdownMenuItem(colors = vxMenuItemColors(), text = { Text(if (room.unread) "Mark as read" else "Mark as unread") }, onClick = {
                show = false
                scope.launch { inbox.repository.changeInboxStatus(room.id, unread = !room.unread) }
            })
        }
    }
    if (editContact && canEdit) PrivateContactDialog(inbox, room) { editContact = false }
}

@Composable
internal fun ChatColours(inbox: InboxController, id: String, close: () -> Unit) {
    val value = inbox.value ?: return
    AlertDialog(onDismissRequest = close, title = { Text("Chat appearance") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            if (inbox.failure) Text("Could not save these settings.")
            Text("Message text size", style = MaterialTheme.typography.titleMedium)
            Text("Applies to all chats on this phone. Each size follows your Android font settings.")
            Column(Modifier.selectableGroup()) {
                for (size in MessageTextSize.entries) {
                    val selected = value.messageTextSize == size
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(selected, enabled = !inbox.writing, role = Role.RadioButton) {
                            if (selected) close() else inbox.save(value.copy(messageTextSize = size), close)
                        }.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected, onClick = null, enabled = !inbox.writing)
                        Text(size.label, Modifier.padding(start = 12.dp), fontSize = size.fontSp.sp, lineHeight = size.lineSp.sp)
                    }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("Colours and wallpaper", style = MaterialTheme.typography.titleMedium)
            Text("Wallpaper stays on this phone and is erased on sign-out.")
            TextButton(enabled = !inbox.writing && inbox.wallpaperPicker != null,
                onClick = { close(); inbox.wallpaperPicker?.invoke() }) {
                Text(if (id in value.wallpapers) "Change wallpaper" else "Choose photo wallpaper")
            }
            if (id in value.wallpapers) TextButton(enabled = !inbox.writing, onClick = {
                inbox.save(value.withWallpaper(id, null), close)
            }) { Text("Remove wallpaper") }
            Text("Choose the background colour and sent bubble colour for this chat.")
            palettes.forEachIndexed { i, palette ->
                Row(Modifier.fillMaxWidth().padding(top = 6.dp).background(palette.backdrop)
                    .clickable(enabled = !inbox.writing) {
                        inbox.save(value.copy(colours = value.colours + (id to i)), close)
                    }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(26.dp).clip(CircleShape).background(palette.bubble))
                    Text(palette.label + if ((value.colours[id] ?: 0) == i) " ✓" else "", Modifier.padding(start = 12.dp))
                }
            }
        } }, confirmButton = { TextButton(onClick = close) { Text("Close") } })
}

// Decode an image at thumbnail resolution and re-encode only the pixels, dropping EXIF.
private fun profileImage(context: Context, uri: Uri): String {
    require(uri.scheme == "content")
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
    require(bounds.outWidth in 1..16000 && bounds.outHeight in 1..16000)
    val options = BitmapFactory.Options().apply {
        while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize.coerceAtLeast(1) > 650)
            inSampleSize = inSampleSize.coerceAtLeast(1) * 2
    }
    val original = context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, options) } ?: error("Image")
    val size = minOf(original.width, original.height)
    val cropped = Bitmap.createBitmap(original, (original.width-size)/2, (original.height-size)/2, size, size)
    val resized = Bitmap.createScaledBitmap(cropped, 256, 256, true)
    val bytes = ByteArrayOutputStream()
    check(resized.compress(Bitmap.CompressFormat.JPEG, 86, bytes))
    return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
}

@Composable
internal fun LocalProfileButton(inbox: InboxController) {
    val local = inbox.value ?: return
    var open by remember { mutableStateOf(false) }
    var name by remember(local.name) { mutableStateOf(local.name) }
    var about by remember(local.about) { mutableStateOf(local.about) }
    var photo by remember(local.avatar) { mutableStateOf(local.avatar) }
    var error by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            try { photo = withContext(Dispatchers.IO) { profileImage(context, uri) }; error = false }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
        }
    }
    val encoded = if (open) photo else local.avatar
    val avatar = remember(encoded) {
        if (encoded.isBlank()) null else runCatching {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }.getOrNull()
    }
    if (!open && avatar != null) Image(avatar, "Profile photo", Modifier.size(60.dp).clip(CircleShape))
    OutlinedButton(onClick = { name = local.name; about = local.about; photo = local.avatar; open = true }) {
        Text(if (local.name.isBlank()) "Edit profile" else "Edit profile · " + local.name)
    }
    var sharing by remember(inbox.owner) { mutableStateOf(false) }
    if (local.name.isNotBlank() || local.about.isNotBlank() || local.avatar.isNotBlank()) {
        OutlinedButton(onClick = { sharing = true }) { Text("Share profile update") }
        if (sharing) ShareProfileDialog(inbox, null) { sharing = false }
    }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text("Edit profile") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (avatar != null) Image(avatar, "Preview", Modifier.size(80.dp).clip(CircleShape))
            Row {
                TextButton(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text("Choose photo") }
                if (photo.isNotBlank()) TextButton(onClick = { photo = "" }) { Text("Remove") }
            }
            if (error) Text("Could not read that image.")
            OutlinedTextField(name, { name = it.take(50) }, label = { Text("Display name") }, singleLine = true)
            OutlinedTextField(about, { about = it.take(140) }, label = { Text("About") })
            Text("Saved on this phone. After saving, choose Share profile update to send a copy to selected contacts.", style = MaterialTheme.typography.bodySmall)
            if (inbox.failure) Text("Could not save. Please try again.")
        }
    }, confirmButton = { TextButton(onClick = {
        inbox.save(local.copy(name = name.trim(), about = about.trim(), avatar = photo)) { open = false }
    }, enabled = !inbox.writing) { Text("Save") } }, dismissButton = {
        TextButton(onClick = { open = false }) { Text("Cancel") }
    })
}

@Composable
private fun ProfileChoice(label: String, checked: Boolean, enabled: Boolean, select: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { select(!checked) },
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = select, enabled = enabled)
        Text(label)
    }
}

@Composable
internal fun ShareProfileDialog(inbox: InboxController, room: MessengerRoom?, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val owner = inbox.owner
    val state by inbox.repository.state.collectAsStateWithLifecycle()
    val saved = inbox.value ?: return
    // Capture the approved view. A new account, profile or contact key must never inherit approval.
    val source = remember(owner, room?.id) { saved }
    val direct = remember(owner, room?.id) { room }
    val contacts = state.rooms.filter { it.mayShareProfile(owner) }.distinctBy { it.peerId }
    var selected by remember(owner, room?.id) { mutableStateOf(listOfNotNull(direct)) }
    var name by remember { mutableStateOf(false) }
    var about by remember { mutableStateOf(false) }
    var photo by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    val update = ProfileCopy(if (name) source.name else "", if (about) source.about else "",
        if (photo) source.avatar else "")
    val current = selected.all { chosen ->
        chosen.sameProfileRecipient(owner, state.rooms.firstOrNull { it.id == chosen.id })
    }
    val ready = state.userId == owner && state.connection == MessengerConnection.Synced &&
        state.recovery == MessengerRecovery.Ready && current && selected.size in 1..10 &&
        selected.distinctBy { it.peerId }.size == selected.size &&
        update.matchesSaved(saved) && update.label(owner).encodeToByteArray().size <= 1024
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose { job?.cancel(); close() }
    }
    AlertDialog(onDismissRequest = { job?.cancel(); close() }, title = { Text("Share profile update") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (result != null) Text(result.orEmpty())
            else if (job != null) Text("Sending separate encrypted copies…")
            else {
                Text("Choose what to include with your ID, $owner. Recipients can keep this copy. Future changes stay on this phone.")
                if (source.name.isNotBlank()) ProfileChoice("Name · " + source.name, name, true) { name = it }
                if (source.about.isNotBlank()) ProfileChoice("About · " + source.about, about, true) { about = it }
                if (source.avatar.isNotEmpty()) {
                    ProfileChoice("Profile photo", photo, true) { photo = it }
                    if (photo) Text("Chats with a shared timer cannot receive profile photos. Send the photo as a new attachment there.")
                    if (photo) remember(source.avatar) {
                        runCatching {
                            val bytes = update.photoBytes()
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                        }.getOrNull()
                    }?.let { Image(it, "Photo to send", Modifier.size(72.dp).clip(CircleShape)) }
                }
                if (source.name.isBlank() && source.about.isBlank() && source.avatar.isEmpty())
                    Text("Save a name, About or photo in your profile first.")
                HorizontalDivider()
                if (direct != null) Text("Send a copy to " + direct.peerId)
                else {
                    Text("Contacts · choose up to 10")
                    if (contacts.isEmpty()) Text("Open an encrypted direct chat first.")
                    for (contact in contacts) {
                        val checked = selected.any { it.peerId == contact.peerId }
                        ProfileChoice(contact.title + "\n" + contact.peerId, checked, checked || selected.size < 10) { value ->
                            selected = if (value) selected + contact else selected.filterNot { it.peerId == contact.peerId }
                        }
                    }
                }
                if (!current) Text("A contact changed or is unavailable. Close and check the conversation first.")
                else if (state.connection != MessengerConnection.Synced) Text("Reconnect to share your profile.")
                else if ((name || about || photo) && !update.matchesSaved(saved)) Text("Check your saved profile and reopen.")
            }
        }
    }, confirmButton = {
        if (result != null) TextButton(onClick = close) { Text("Done") }
        else TextButton(enabled = job == null && ready, onClick = {
            val audience = selected.toList()
            job = scope.launch {
                val unconfirmed = audience.filterNot { inbox.repository.sendProfileUpdate(owner, it, update) }
                result = if (unconfirmed.isEmpty()) {
                    if (audience.size == 1) "Sent to one contact." else "Sent to ${audience.size} contacts."
                } else "Check these chats before trying again. Sending could not be confirmed for\n" +
                        unconfirmed.joinToString("\n") { it.peerId.orEmpty() }
            }
        }) { Text(if (direct != null) "Send copy" else "Send to ${selected.size}") }
    }, dismissButton = {
        if (result == null) TextButton(onClick = { job?.cancel(); close() }) {
            Text(if (job == null) "Cancel" else "Stop remaining")
        }
    })
}
