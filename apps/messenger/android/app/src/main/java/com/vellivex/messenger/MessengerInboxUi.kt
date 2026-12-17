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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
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
    private val launch: (suspend () -> Unit) -> Unit,
) {
    var wallpaperPicker by mutableStateOf<(() -> Unit)?>(null)
    var value by mutableStateOf<PersonalInbox?>(null)
        private set
    var view by mutableStateOf(InboxView.All)
        private set
    var selectedFolder by mutableStateOf<String?>(null)
        private set
    var failure by mutableStateOf(false)
        private set
    var writing by mutableStateOf(false)
        private set

    suspend fun load() { value = repository.readPersonalInbox(owner) }
    fun choose(next: InboxView, key: String? = null) { selectedFolder = key; view = next }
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
    ChatPalette("Midnight", Color(0xFF0C151B), Color(0xFF254B55)),
    ChatPalette("Forest", Color(0xFF0B1C17), Color(0xFF185140)),
    ChatPalette("Ocean", Color(0xFF06142C), Color(0xFF1E4684)),
    ChatPalette("Orchid", Color(0xFF21162B), Color(0xFF603C74)),
    ChatPalette("Rose", Color(0xFF24151C), Color(0xFF72344C)),
    ChatPalette("Ember", Color(0xFF221812), Color(0xFF694023)),
)

@Composable
internal fun InboxFilters(state: MessengerState, inbox: InboxController) {
    var editing by remember { mutableStateOf(false) }
    var original by remember { mutableStateOf<String?>(null) }
    val local = inbox.value
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        for (mode in InboxView.entries.filter { it != InboxView.Custom }) {
            FilterChip(selected = mode == inbox.view, onClick = { inbox.choose(mode) },
                label = { Text(mode.title) })
        }
        local?.folders?.keys?.forEach { name ->
            FilterChip(selected = inbox.selectedFolder == name, label = { Text(name) },
                onClick = { inbox.choose(InboxView.Custom, name) })
        }
        if (inbox.selectedFolder != null) TextButton(onClick = { original = inbox.selectedFolder; editing = true }) {
            Text("Edit folder")
        }
        TextButton(enabled = local != null, onClick = { original = null; editing = true }) { Text("New folder") }
    }
    if (editing && local != null) FolderEditor(inbox, local, original, state.rooms) { editing = false }
}

@Composable
private fun FolderEditor(inbox: InboxController, local: PersonalInbox, original: String?,
    rooms: List<MessengerRoom>, close: () -> Unit) {
    var title by remember { mutableStateOf(original.orEmpty()) }
    var members by remember { mutableStateOf(local.folders[original].orEmpty()) }
    val candidate = runCatching { local.editFolder(original, title, members) }.getOrNull()
    AlertDialog(onDismissRequest = close, title = { Text(original ?: "New folder") }, text = {
        Column {
            OutlinedTextField(title, { title = it.take(32) }, label = { Text("Folder name") }, singleLine = true,
                isError = title.isNotBlank() && candidate == null)
            Text("Folders are private to this phone. Removing one keeps your chats.", style = MaterialTheme.typography.bodySmall)
            if (title.isNotBlank() && candidate == null) Text("Use a unique name. You can create up to 30 folders.")
            LazyColumn(Modifier.heightIn(max = 260.dp)) {
                items(rooms.filter { it.membership == MessengerMembership.Joined }, key = { it.id }) { room ->
                    Row(Modifier.fillMaxWidth().clickable {
                        members = if (room.id in members) members - room.id else members + room.id
                    }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = room.id in members, onCheckedChange = null)
                        Text(room.title + if (room.archived) " (archived)" else "", Modifier.padding(start = 10.dp))
                    }
                }
            }
            if (inbox.failure) Text("Save failed. Please try again.")
        }
    }, confirmButton = { TextButton(enabled = candidate != null && !inbox.writing, onClick = {
        if (candidate != null) inbox.save(candidate) { inbox.choose(InboxView.Custom, title.trim()); close() }
    }) { Text("Save") } }, dismissButton = {
        Row {
            if (original != null) TextButton(enabled = !inbox.writing, onClick = {
                inbox.save(local.copy(folders = local.folders - original)) { inbox.choose(InboxView.All); close() }
            }) { Text("Remove folder") }
            TextButton(onClick = close) { Text("Cancel") }
        }
    })
}

@Composable
internal fun RoomInboxMenu(room: MessengerRoom, inbox: InboxController) {
    var show by remember(room.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Box {
        IconButton(onClick = { show = true }, modifier = Modifier.size(48.dp)) { Text("•••") }
        DropdownMenu(expanded = show, onDismissRequest = { show = false }) {
            DropdownMenuItem(text = { Text(if (room.archived) "Unarchive" else "Archive") }, onClick = {
                show = false
                scope.launch { inbox.repository.changeInboxStatus(room.id, archived = !room.archived) }
            })
            DropdownMenuItem(text = { Text(if (room.unread) "Mark as read" else "Mark as unread") }, onClick = {
                show = false
                scope.launch { inbox.repository.changeInboxStatus(room.id, unread = !room.unread) }
            })
        }
    }
}

@Composable
internal fun ChatColours(inbox: InboxController, id: String, close: () -> Unit) {
    val value = inbox.value ?: return
    AlertDialog(onDismissRequest = close, title = { Text("Chat colours and wallpaper") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Wallpaper stays on this phone and is erased on sign-out.")
            TextButton(enabled = !inbox.writing && inbox.wallpaperPicker != null,
                onClick = { close(); inbox.wallpaperPicker?.invoke() }) {
                Text(if (id in value.wallpapers) "Change wallpaper" else "Choose photo wallpaper")
            }
            if (id in value.wallpapers) TextButton(enabled = !inbox.writing, onClick = {
                inbox.save(value.withWallpaper(id, null), close)
            }) { Text("Remove wallpaper") }
            if (inbox.failure) Text("Could not save these settings.")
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
            Text("Saved on this phone. After saving, choose Share profile update to send a copy to verified contacts.", style = MaterialTheme.typography.bodySmall)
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
                    Text("Verified contacts · choose up to 10")
                    if (contacts.isEmpty()) Text("A joined, verified direct conversation is required.")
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
                    if (audience.size == 1) "Sent to one verified contact." else "Sent to ${audience.size} verified contacts."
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
