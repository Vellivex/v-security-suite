package com.vellivex.messenger

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ChatMediaActions(
    val attach: () -> Unit,
    val preview: (MessengerMessage) -> Unit,
    val save: (MessengerMessage) -> Unit,
    val openedId: String? = null,
    val transferring: Boolean = false,
    val selection: (@Composable () -> Unit)? = null,
    val reader: @Composable (MessengerMessage) -> Unit = {},
    val shares: MessengerShares? = null,
)
private data class MediaRead(val event: MessengerMessage, val export: Uri? = null)

internal fun mediaDetails(attachment: MessengerAttachment): String {
    val size = if (attachment.size < 1024 * 1024) "${(attachment.size.coerceAtLeast(0) + 1023) / 1024} KiB"
        else java.lang.String.format(java.util.Locale.ROOT, "%.1f MiB", attachment.size / 1_048_576.0)
    val kind = when (attachment.kind) {
        MessengerAttachmentKind.Image -> "Photo"
        MessengerAttachmentKind.Gif -> "GIF"
        MessengerAttachmentKind.Video -> "Video"
        MessengerAttachmentKind.File -> "File"
        MessengerAttachmentKind.Audio -> "Audio"
        MessengerAttachmentKind.Voice -> "Voice note"
    }
    return listOfNotNull(kind, attachment.durationMillis?.takeIf { it > 0 }?.let { "${it / 1000}s" }, size).joinToString(" · ")
}

@Composable
internal fun messengerChatMedia(state: MessengerState, repo: MatrixRepository, pickers: MessengerMediaPickers,
    routing: MessengerPickerState): ChatMediaActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val owner = requireNotNull(state.userId)
    val room = requireNotNull(state.selectedRoomId)
    // Skip picker registration, routed shares and previews entirely in this mode.
    // Leaving the normal branch also cancels jobs and wipes any preview or draft.
    if (maximumChosen()) {
        var blocked by remember(owner, room) { mutableStateOf(false) }
        if (blocked) MaximumUnavailable("Attachment access") { blocked = false }
        return ChatMediaActions(attach = { blocked = true }, preview = { blocked = true }, save = { blocked = true })
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    var permissionRevision by remember { mutableIntStateOf(0) }
    var permissionDenied by remember { mutableStateOf(false) }
    var showFoldersAfterGrant by remember { mutableStateOf(false) }
    var browsing by remember { mutableStateOf<MessengerPick?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var camera by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var stickers by remember { mutableStateOf(false) }
    var gifCatalog by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<MessengerMediaDraft?>(null) }
    var approvedVideo by remember { mutableStateOf<ApprovedVideo?>(null) }
    var reduced by remember { mutableStateOf<Pair<MessengerMediaDraft, Int>?>(null) }
    var clipSelection by remember { mutableStateOf<ClipSelection?>(null) }
    var keptSound by remember { mutableStateOf(false) }
    var photosTarget by remember { mutableStateOf<PhotoSelection?>(null) }
    var photos by remember { mutableStateOf<PhotoBatch?>(null) }
    var reviewingShare by remember { mutableStateOf<RoutedShare?>(null) }
    var caption by remember { mutableStateOf("") }
    var sendOnce by remember { mutableStateOf(false) }
    // Keep the choice through editing and partial batch retries. Never carry it to another selection.
    var mediaChoice by remember(owner, room) { mutableStateOf<ChatTimerChoice?>(null) }
    var timerUnavailable by remember(owner, room) { mutableStateOf(false) }
    val sharedDuration = state.selectedRoom?.let { ChatExpiry.fromMillis(it.sharedTextMillis) }
    val mediaExpiry = earlierTextTimer(mediaChoice?.duration, sharedDuration)
    fun selectTimer(value: ChatExpiry?) {
        mediaChoice = ChatTimerChoice(earlierTextTimer(value, sharedDuration))
        timerUnavailable = false
    }
    var opened by remember { mutableStateOf<AttachmentReadTarget?>(null) }
    val openedId = opened?.id
    var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
    var confirmation by remember { mutableStateOf<MediaRead?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
    var runningJob by remember { mutableStateOf<Job?>(null) }
    fun clearDraft() {
        if (reviewingShare != null && routing.shares.routed === reviewingShare) routing.shares.routed = null
        editing = false
        reviewingShare = null
        clipSelection = null
        approvedVideo = null
        keptSound = false
        reduced = null
        draft?.bytes?.fill(0); draft = null; caption = ""; sendOnce = false; mediaChoice = null; timerUnavailable = false
    }
    fun clearPreview() { previewBytes?.fill(0); previewBytes = null; opened = null }
    fun clearUi() {
        runningJob?.cancel(); runningJob = null; progress = null
        choosing = false; gifCatalog = false; browsing = null; recording = false; notice = null; confirmation = null
        permissionDenied = false
        camera = false; stickers = false
        photos?.clear(); photos = null; photosTarget = null
        clearDraft(); clearPreview()
    }
    DisposableEffect(Unit) { onDispose { clearUi() } }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        if (opened?.attachment?.viewOnce == true || photosTarget != null || opened?.expiresAt != null ||
            clipSelection != null || editing || draft?.needsVideoReview(approvedVideo) == true) clearUi()
    }
    LaunchedEffect(photosTarget, state.userId, state.selectedRoom, state.canSend) {
        if (photosTarget?.matches(state) == false) clearUi()
    }
    LaunchedEffect(clipSelection, state.userId, state.selectedRoom, state.canSend, routing.shares.routed) {
        val clip = clipSelection ?: return@LaunchedEffect
        val left = 300_000L - (android.os.SystemClock.elapsedRealtime() - clip.target.at)
        if (clip.valid(repo.state.value, routing.shares.routed)) kotlinx.coroutines.delay(left.coerceAtLeast(0L))
        if (clipSelection === clip) clearUi()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { clearUi() }
    BackHandler(enabled = openedId != null) { clearUi() }
    LaunchedEffect(state.selectedRoom.allowsMediaRead()) {
        if (!state.selectedRoom.allowsMediaRead()) clearUi()
    }
    // Keep the original deadline even if the timeline drops or replaces the event.
    val preview = opened
    val currentPreview = preview?.takeIf { it.current(state) }
    LaunchedEffect(preview, currentPreview) {
        if (preview != null && currentPreview == null && opened === preview) clearUi()
    }
    LaunchedEffect(preview) {
        val deadline = preview?.expiresAt ?: return@LaunchedEffect
        val window = MediaPreviewWindow(deadline, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
        while (opened === preview) {
            val left = window.remaining(System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
            if (left == 0L) {
                clearUi()
                repo.refreshTimedMessages()
                break
            }
            kotlinx.coroutines.delay(minOf(left, 1_000L))
        }
    }
    fun task(label: String, operation: suspend () -> Unit) {
        if (runningJob?.isActive == true) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { operation() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                coroutineContext.ensureActive()
                notice = if (e is MessengerFailure) e.message ?: "The attachment could not be opened."
                    else "The attachment operation could not finish. Check your connection or choose the file again."
            }
            finally {
                if (runningJob === coroutineContext.job) { progress = null; runningJob = null }
            }
        }
        runningJob = job
        notice = null
        progress = label
        job.start()
    }
    fun read(request: MediaRead, approvedMobile: Boolean = false) {
        val attachment = request.event.attachment ?: return
        if (!request.event.liveAttachment() || (request.export != null && !request.event.canExportAttachment())) return
        if (attachment.viewOnce && (request.event.own || request.event.openedHere)) return
        if (!request.event.canPreviewTimedFile()) {
            notice = "This file type cannot be previewed privately. The incoming attachment timer prevents saving a copy."
            return
        }
        if (request.event.expiresAt != null && attachment.isPrivatePdf() && android.os.Build.VERSION.SDK_INT < 30) {
            notice = "Opening a timed PDF privately requires Android 11 or later."
            return
        }
        if (!isMediaWifi(context)) when (mediaPolicy(context)) {
            MobileMediaPolicy.WifiOnly -> { notice = "Connect to Wi-Fi to download this attachment, or change Media and storage in your profile."; return }
            MobileMediaPolicy.Ask -> if (!approvedMobile) { confirmation = request; return }
            MobileMediaPolicy.Allow -> Unit
        }
        val destination = request.export
        val target = if (destination == null) opened ?: return
            else AttachmentReadTarget(owner, state.selectedRoom ?: return, request.event)
        if (!target.matches(state.selectedRoom, request.event) || !target.current(repo.state.value)) return
        task(if (destination == null) "Downloading attachment…" else "Saving attachment…") {
            val bytes = if (attachment.viewOnce) {
                repo.openViewOnce(room, request.event.id) ?: throw MessengerFailure("View-once media needs a connection. The item may have been opened on another device, expired, or become unavailable.")
            } else repo.readAttachment(room, request.event.id)
                ?: throw MessengerFailure("Couldn’t download this attachment. Check your connection and try again.")
            var retained = false
            try {
                if (VGuardMaximum.restricted(context, owner)) return@task
                if (bytes.size !in 1..MAX_ATTACHMENT_BYTES) throw MessengerFailure("This attachment exceeds the download limit.")
                val current = repo.state.value
                if (current.userId != owner || current.selectedRoomId != room || !current.selectedRoom.allowsMediaRead() ||
                    !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@task
                val latest = current.messages.singleOrNull { it.id == request.event.id } ?: return@task
                if (!target.matches(current.selectedRoom, latest) || !request.event.liveAttachment()) return@task
                if (destination == null) {
                    if (opened !== target) return@task
                    previewBytes = bytes
                    retained = true
                } else {
                    if (!latest.canExportAttachment()) return@task
                    withContext(Dispatchers.IO) {
                        if (VGuardMaximum.restricted(context, owner)) return@withContext
                        context.contentResolver.openOutputStream(destination, "wt")?.use { it.write(bytes) }
                            ?: throw MessengerFailure("Android could not save this copy. Check the selected destination.")
                    }
                    notice = "Saved ${safeMediaName(attachment.name)} to the location you chose."
                }
            } finally { if (!retained) bytes.fill(0) }
        }
    }
    fun chooseSave(message: MessengerMessage) {
        val attachment = message.attachment ?: return
        if (!message.canExportAttachment()) return
        if (!isMediaWifi(context) && mediaPolicy(context) == MobileMediaPolicy.WifiOnly) {
            notice = "Connect to Wi-Fi to save this attachment, or change Media and storage in your profile."
            return
        }
        try { pickers.export(owner, room, message.id, attachment) }
        catch (e: MessengerFailure) { notice = e.message }
    }
    fun selectFile(uri: Uri, pick: MessengerPick) {
        if (!state.canSend || uri.scheme != "content") return
        val audience = PhotoSelection(owner, state.selectedRoom ?: return)
        browsing = null
        task("Reading attachment…") {
            // A cancelled handoff from the IO dispatcher must release its plaintext too.
            var imported: MessengerMediaDraft? = null
            try {
                val large = withContext(Dispatchers.IO) {
                    val clip = largeClip(context, uri, pick)
                    if (clip == null) imported = readPickedMedia(context, uri, pick)
                    clip
                }
                if (!audience.matches(repo.state.value) || lifecycle.currentState != Lifecycle.State.RESUMED) return@task
                clearDraft()
                if (large != null) clipSelection = ClipSelection(uri, large, audience, null)
                draft = imported
                imported = null
            } finally {
                imported?.bytes?.fill(0)
            }
        }
    }
    val permissionReturn = routing.permissionResult
    LaunchedEffect(permissionReturn, lifecycleState) {
        if (permissionReturn == null || lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        val route = routing.takePermissionReturn(owner, room) ?: return@LaunchedEffect
        if (!state.canSend) return@LaunchedEffect
        permissionRevision++
        permissionDenied = !route.granted
        choosing = false
        showFoldersAfterGrant = false
        recording = route.pick == null
        browsing = route.pick
    }
    val inbound = routing.result
    LaunchedEffect(inbound, lifecycleState) {
        if (inbound == null || lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        routing.result = null
        if (inbound.request.owner != owner || inbound.request.room != room) return@LaunchedEffect
        if (!inbound.request.isCurrent()) {
            notice = "Choose the attachment or destination again."
            return@LaunchedEffect
        }
        val pick = inbound.request.pick
        if (pick != null && state.canSend) {
            if (inbound.request.folder) {
                try {
                    require(DocumentsContract.isTreeUri(inbound.uri))
                    context.contentResolver.takePersistableUriPermission(inbound.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    browsing = pick
                    showFoldersAfterGrant = true
                } catch (_: Exception) { notice = "Couldn’t add that folder. Choose another folder and allow read access." }
            } else selectFile(inbound.uri, pick)
        } else if (inbound.request.event != null) {
            val event = state.messages.firstOrNull { it.id == inbound.request.event && it.attachment != null }
            if (event != null) read(MediaRead(event, inbound.uri)) else notice = "Reopen this attachment before saving a copy."
        }
    }
    val pickedPhotos = routing.photos.result
    LaunchedEffect(pickedPhotos, lifecycleState) {
        if (pickedPhotos == null || lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        routing.photos.clear()
        val target = pickedPhotos.selection
        if (!target.matches(repo.state.value) || routing.shares.routed != null || runningJob != null ||
            !target.current(android.os.SystemClock.elapsedRealtime())) return@LaunchedEffect
        if (pickedPhotos.uris.isEmpty()) {
            notice = "Choose up to $MAX_SHARED_STREAMS different photos."
            return@LaunchedEffect
        }
        clearUi()
        photosTarget = target
        task("Preparing photos…") {
            val prepared = mutableListOf<BatchPhoto>()
            try {
                for ((index, uri) in pickedPhotos.uris.withIndex()) {
                    if (!target.matches(repo.state.value) || lifecycle.currentState != Lifecycle.State.RESUMED) return@task
                    progress = "Preparing photo ${index + 1} of ${pickedPhotos.uris.size}…"
                    // Keep references even if cancellation interrupts the handoff back to the UI.
                    withContext(Dispatchers.IO) { prepared.add(BatchPhoto(readBatchPhoto(context, uri))) }
                }
                if (photosTarget !== target || !target.matches(repo.state.value) ||
                    lifecycle.currentState != Lifecycle.State.RESUMED) return@task
                photos = PhotoBatch(target, prepared)
                prepared.clear()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw MessengerFailure("Couldn’t prepare photo ${prepared.size + 1}. Choose readable images up to 12 MiB each.") }
            finally {
                prepared.forEach { it.wipe() }
                if (photosTarget === target && photos == null) photosTarget = null
            }
        }
    }
    val shared = routing.shares.routed
    LaunchedEffect(shared, lifecycleState, state.canSend, draft, runningJob, openedId, clipSelection) {
        if (shared == null || shared.content.streams.isEmpty() || !state.canSend || draft != null || clipSelection != null ||
            runningJob != null || openedId != null || lifecycleState != Lifecycle.State.RESUMED ||
            !shared.matches(owner, room, android.os.SystemClock.elapsedRealtime())) return@LaunchedEffect
        val uri = shared.content.streams[shared.index]
        val audience = PhotoSelection(owner, state.selectedRoom ?: return@LaunchedEffect)
        clearUi()
        task("Reviewing shared file…") {
            var imported: MessengerMediaDraft? = null
            try {
                val large = withContext(Dispatchers.IO) {
                    if (!canReadSharedUri(context, uri)) throw MessengerFailure("Share the file again and allow read access.")
                    val clip = largeClip(context, uri, MessengerPick.File)
                    if (clip == null) imported = readPickedMedia(context, uri, MessengerPick.File)
                    clip
                }
                if (routing.shares.routed !== shared || !shared.matches(repo.state.value.userId,
                        repo.state.value.selectedRoomId, android.os.SystemClock.elapsedRealtime()) ||
                        !audience.matches(repo.state.value) || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@task
                reviewingShare = shared
                if (large != null) clipSelection = ClipSelection(uri, large, audience, shared)
                draft = imported
                if (shared.index == 0) caption = shared.content.text
                imported = null
            } finally {
                if (reviewingShare !== shared && routing.shares.routed === shared) routing.shares.routed = null
                imported?.bytes?.fill(0)
            }
        }
    }
    val batch = photos
    val clip = clipSelection
    val selectedSource = browsing
    val pending = draft
    val operation = progress
    val once = currentPreview?.attachment?.takeIf { it.viewOnce }
    LaunchedEffect(owner, room, pending, batch, sharedDuration, state.selectedRoom?.sharedTimerUnavailable) {
        if (pending == null && batch == null) return@LaunchedEffect
        if (mediaChoice != null) {
            // Preserve a shorter limit observed during review even if a later
            // refresh lifts it. Only a deliberate new choice can extend it.
            if (mediaChoice?.duration != mediaExpiry) selectTimer(mediaExpiry)
        } else {
            val choice = initialMediaTimer(repo.textTimer(owner, room), state.selectedRoom)
            if (pending === draft && batch === photos && mediaChoice == null) {
                mediaChoice = choice
                timerUnavailable = choice == null
            }
        }
    }
    val pane: (@Composable () -> Unit)? = when {
        once != null -> { {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(once.name, style = MaterialTheme.typography.titleLarge)
                previewBytes?.let { MessengerMediaPreview(once, it) }
                progress?.let { Text(it); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                notice?.let { Text(it) }
                confirmation?.let { request ->
                    Text("Download using mobile data?")
                    TextButton(onClick = { confirmation = null; read(request, approvedMobile = true) }) { Text("Download") }
                }
                TextButton(onClick = ::clearUi) { Text("Close") }
            }
        } }
        batch != null && operation == null -> { {
            if (timerUnavailable) Text("Review the media timer. Sending requires a fresh shared timer check.")
            PhotoBatchReview(batch, expiry = mediaExpiry, setExpiry = ::selectTimer, sharedDuration = sharedDuration,
                online = mediaChoice != null && batch.selection.matches(state) && !state.busy &&
                state.connection == MessengerConnection.Synced && lifecycleState == Lifecycle.State.RESUMED,
                close = ::clearUi, send = {
                    val total = batch.remaining.size
                    val lifetime = mediaExpiry
                    task("Sending photos…") {
                        val sent = batch.deliver { bytes, text, viewOnce ->
                            val current = repo.state.value
                            if (photos !== batch || !batch.selection.matches(current) ||
                                current.connection != MessengerConnection.Synced ||
                                lifecycle.currentState != Lifecycle.State.RESUMED) return@deliver false
                            progress = "Sending photo ${total - batch.remaining.size + 1} of $total…"
                            repo.sendAttachment(room, "Photo.jpg", "image/jpeg", bytes, caption = text, viewOnce = viewOnce,
                                expectedOwner = owner, expectedAudience = batch.selection.room, mediaExpiry = lifetime)
                        }
                        if (photos === batch) {
                            if (batch.remaining.isEmpty()) { photos = null; photosTarget = null; mediaChoice = null; timerUnavailable = false }
                            else notice = "Confirmed $sent of $total. Sending stopped. Check the chat before retrying the remaining photos."
                        }
                    }
                })
        } }
        camera -> { {
            MessengerCamera(onCapture = { captured ->
                camera = false
                clearDraft()
                if (captured.mime != "image/jpeg") draft = captured
                else task("Preparing photo…") {
                    var cleaned: MessengerMediaDraft? = null
                    try {
                        withContext(Dispatchers.Default) {
                            cleaned = requireNotNull(privatePhotoDraft(captured.name, captured.mime, captured.bytes))
                        }
                        draft = cleaned
                        cleaned = null
                    } finally { captured.bytes.fill(0); cleaned?.bytes?.fill(0) }
                }
            }, cancel = { camera = false; choosing = true })
        } }
        editing && pending != null -> { {
            val audience = remember(pending) { state.selectedRoom?.let { PhotoSelection(owner, it) } }
            fun current(): Boolean {
                val now = repo.state.value
                return editing && draft === pending && audience != null && audience.matches(now) &&
                    now.selectedRoom?.contactKeyRevision == audience.room.contactKeyRevision &&
                    lifecycle.currentState == Lifecycle.State.RESUMED &&
                    (clip == null || clipSelection === clip && clip.valid(now, routing.shares.routed))
            }
            if (pending.mime.startsWith("video/")) {
                val original = approvedVideo
                if (original == null || original.draft !== pending) LaunchedEffect(pending) { clearUi() }
                else MessengerVideoMaskEditor(owner, original, discard = ::clearUi) { edited ->
                    if (!current() || approvedVideo !== original || edited.draft === pending) false
                    else {
                        approvedVideo = edited
                        draft = edited.draft
                        pending.bytes.fill(0)
                        editing = false
                        true
                    }
                }
            } else MessengerPhotoEditor(pending, save = { edited ->
                check(current() && edited !== pending)
                pending.bytes.fill(0)
                reduced = null
                draft = edited
                editing = false
            }, close = { editing = false })
        } }
        stickers -> { {
            MessengerStickerShelf(repo, owner, selected = { sticker, animated ->
                stickers = false
                task("Creating sticker…") {
                    val next = withContext(Dispatchers.Default) { stickerDraft(sticker, animated) }
                    clearDraft()
                    draft = next
                }
            }, close = { stickers = false; choosing = true })
        } }
        choosing -> { {
            BackHandler { choosing = false }
            Column(Modifier.fillMaxSize().testTag("attachment_choices").verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Attach", style = MaterialTheme.typography.titleLarge)
                Text("Up to 12 MiB per attachment. Compress supported videos up to 5 minutes and 256 MiB on this phone.",
                    style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(modifier = Modifier.weight(1f), onClick = { choosing = false; camera = true }) { Text("Camera") }
                    OutlinedButton(modifier = Modifier.weight(1f), onClick = { choosing = false; stickers = true }) { Text("Stickers") }
                }
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { choosing = false; gifCatalog = true }) {
                    Text("Search built-in GIFs")
                }
                for (pick in MessengerPick.entries) {
                    OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                        choosing = false
                        showFoldersAfterGrant = false
                        browsing = pick
                    }) { Text(pick.label) }
                }
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                    choosing = false
                    recording = true
                }) { Text("Record voice note") }
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                    choosing = false
                    val target = state.selectedRoom
                    if (target != null && state.canSend) {
                        try { pickers.openPhotos(owner, target) } catch (e: MessengerFailure) { notice = e.message }
                    }
                }) { Text("Choose multiple photos (up to $MAX_SHARED_STREAMS)") }
                TextButton(onClick = { choosing = false }) { Text("Cancel") }
            }
        } }
        gifCatalog -> { {
            MessengerGifPicker(repo, owner, selected = { gif ->
                val bytes = context.assets.open("reaction-gifs/${gif.file}.gif").use(::readBoundedMedia)
                clearDraft()
                draft = MessengerMediaDraft("${gif.file}.gif", "image/gif", bytes)
                gifCatalog = false
            }, close = { gifCatalog = false; choosing = true })
        } }
        recording -> { {
            key(owner, room, permissionRevision) {
                val audience = remember { state.selectedRoom?.let { PhotoSelection(owner, it) } }
                MessengerVoiceRecorder(owner, current = {
                    val latest = repo.state.value
                    audience != null && audience.matches(latest) &&
                        latest.selectedRoom?.contactKeyRevision == audience.room.contactKeyRevision
                }, onDraft = {
                    recording = false
                    clearDraft()
                    draft = it
                }, close = { recording = false }, requestPermission = {
                    try { pickers.requestMicrophonePermission(owner, room) } catch (e: MessengerFailure) { notice = e.message }
                }, permissionDenied = permissionDenied)
            }
        } }
        selectedSource != null -> { {
            key(permissionRevision) {
                MessengerAttachmentBrowser(selectedSource, select = { selectFile(it, selectedSource) },
                    addFolder = { try { pickers.addFolder(owner, room, selectedSource) } catch (e: MessengerFailure) { notice = e.message } },
                    androidPicker = { try { pickers.open(owner, room, selectedSource) } catch (e: MessengerFailure) { notice = e.message } },
                    requestPermission = {
                        try { pickers.requestGalleryPermission(owner, room, selectedSource) } catch (e: MessengerFailure) { notice = e.message }
                    }, permissionDenied = permissionDenied,
                    close = { browsing = null; notice = null }, startInFolders = showFoldersAfterGrant)
            }
        } }
        clip != null && pending == null -> { {
            VideoCompressionReview(clip, preparing = operation != null, compress = { sound ->
                if (clipSelection === clip && clip.valid(repo.state.value, routing.shares.routed) &&
                    lifecycle.currentState == Lifecycle.State.RESUMED) task("Compressing video…") {
                    var result: MessengerMediaDraft? = null
                    clip.percent.value = 0
                    try {
                        withContext(Dispatchers.IO) {
                            if (clip.share != null && !canReadSharedUri(context, clip.uri))
                                throw MessengerFailure("Share the video again and allow read access.")
                            result = prepareClip(context.applicationContext, clip.uri, clip.info, sound) {
                                clip.percent.value = it
                            }
                        }
                        if (clipSelection !== clip || !clip.valid(repo.state.value, routing.shares.routed) ||
                            lifecycle.currentState != Lifecycle.State.RESUMED) return@task
                        keptSound = sound
                        draft = result
                        result = null
                    } finally { result?.bytes?.fill(0) }
                }
            }, skip = if (clip.share?.next() == null) null else ({
                if (reviewingShare === routing.shares.routed) routing.shares.routed = reviewingShare?.next()
                clearDraft()
            }), close = ::clearUi)
        } }
        pending != null && pending.needsVideoReview(approvedVideo) -> { {
            VideoVoiceReview(owner, pending, discard = ::clearUi) { choice ->
                if (draft !== pending || repo.state.value.userId != owner || repo.state.value.selectedRoomId != room ||
                    lifecycle.currentState != Lifecycle.State.RESUMED ||
                    clip != null && !clip.valid(repo.state.value, routing.shares.routed)) false
                else {
                    approvedVideo = choice
                    draft = choice.draft
                    if (choice.draft !== pending) pending.bytes.fill(0)
                    true
                }
            }
        } }
        pending != null -> { {
            val info = attachmentMetadata(pending.name, pending.mime, pending.bytes.size.toLong(), pending.voice, pending.durationMillis)
            val candidates = additionalRecipients(state, room)
            var copies by remember(pending) { mutableStateOf<List<MessengerRoom>>(emptyList()) }
            var documentReady by remember(pending) { mutableStateOf(false) }
            val selectionValid = copies.all { chosen -> candidates.any { it.id == chosen.id && it.peerId == chosen.peerId } }
            BackHandler { if (progress == null) clearDraft() }
            Column(Modifier.fillMaxSize().testTag("attachment_review").verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Review attachment", style = MaterialTheme.typography.titleLarge)
                Text("To ${state.selectedRoom?.title.orEmpty()} · ${state.selectedRoom?.peerId ?: "group"}")
                reviewingShare?.let { Text("Shared file ${it.index + 1} of ${it.content.streams.size}") }
                Text(pending.name); Text(mediaDetails(info), style = MaterialTheme.typography.bodySmall)
                val changedSound = approvedVideo?.takeIf { it.draft === pending && it.effect != MessengerVoiceEffect.Original }
                if (changedSound != null) Text("Voice effect · " + changedSound.effect.name, color = VxBlue)
                if (clip != null) {
                    val sound = when {
                        !keptSound -> "No sound"
                        changedSound != null -> "Changed sound"
                        else -> "Original sound"
                    }
                    Text("Compressed from ${clipSize(clip.info.size)} · $sound", color = VxBlue)
                    Text("Play the copy to check it before sending.", style = MaterialTheme.typography.bodySmall)
                }
                if (timerUnavailable) Text("Review the media timer. Sending requires a fresh shared timer check.")
                if (mediaExpiry != null && !info.supportsMediaTimer()) Text(
                    if (sharedDuration != null) "This file cannot disappear. Choose a supported attachment for this chat."
                    else "This file cannot disappear. Remove the timer only if you want to send a permanent copy.",
                    style = MaterialTheme.typography.bodySmall)
                MessengerMediaPreview(info, pending.bytes) {
                    // Inherited timers cannot make an unsupported or failed preview sendable.
                    DisposableEffect(pending) {
                        documentReady = true
                        onDispose { documentReady = false }
                    }
                    MediaTimerPicker(mediaExpiry, progress == null, ::selectTimer, document = true,
                        sharedDuration = sharedDuration, newDocument = info.mimeType !in setOf("text/plain", "text/markdown",
                            "text/x-markdown", "text/csv", "text/tab-separated-values"))
                }
                if (info.kind == MessengerAttachmentKind.File && !info.isPrivateTextDocument() && !info.isPrivatePdf()) {
                    Text("Timers are available for supported UTF-8 text documents and privately previewed PDFs up to 4 MiB and 64 pages.",
                        style = MaterialTheme.typography.bodySmall)
                }
                if (info.kind == MessengerAttachmentKind.Image) {
                    OutlinedButton(enabled = progress == null, onClick = { editing = true }) { Text("Edit photo or blur faces") }
                    Text("Location and camera tags removed. Check the filename and image for identifying details.", style = MaterialTheme.typography.bodySmall)
                    if (pending.mime == "image/jpeg") {
                        val saved = reduced?.takeIf { it.first === pending }?.second
                        if (saved != null) Text("Data saver · " + dataAmount(saved.toLong()) + " saved. Check this copy before sending.")
                        else {
                            Text("Data saver replaces this draft with a smaller JPEG. Your original file stays on your device.",
                                style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(enabled = progress == null && !state.busy, onClick = {
                                if (draft === pending) task("Preparing a smaller copy…") {
                                    var smaller: ByteArray? = null
                                    try {
                                        withContext(Dispatchers.Default) { smaller = smallerChatPhoto(pending.bytes) }
                                        val current = repo.state.value
                                        if (draft !== pending || current.selectedRoomId != room || owner != current.userId ||
                                            !current.canSend || lifecycle.currentState != Lifecycle.State.RESUMED) return@task
                                        val jpeg = smaller
                                        if (jpeg == null) notice = "This photo is already compact. Your draft is unchanged."
                                        else {
                                            val copy = MessengerMediaDraft("Photo.jpg", "image/jpeg", jpeg)
                                            reduced = copy to (pending.bytes.size - jpeg.size)
                                            draft = copy
                                            smaller = null
                                            pending.bytes.fill(0)
                                        }
                                    } finally { smaller?.fill(0) }
                                }
                            }) { Text("Data saver") }
                        }
                    }
                }
                if (info.kind == MessengerAttachmentKind.Video) {
                    VideoMaskButton(owner, progress == null) {
                        if (draft === pending && approvedVideo?.draft === pending) editing = true
                    }
                }
                if (info.kind != MessengerAttachmentKind.File && info.supportsMediaTimer() && !sendOnce)
                    MediaTimerPicker(mediaExpiry, progress == null, ::selectTimer, sharedDuration = sharedDuration)
                if (info.kind == MessengerAttachmentKind.File && sharedDuration == null && (timerUnavailable || mediaExpiry != null)) {
                    TextButton(enabled = progress == null, onClick = { selectTimer(null) }) {
                        Text("Remove timer for this file")
                    }
                }
                if (info.allowsViewOnce() && state.selectedRoom?.selfNotes != true && mediaChoice != null &&
                    (mediaExpiry == null || sendOnce)) {
                    Row(Modifier.fillMaxWidth().toggleable(value = sendOnce, enabled = progress == null, role = Role.Checkbox,
                        onValueChange = { sendOnce = it; copies = emptyList() }), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = sendOnce, onCheckedChange = null)
                        Text("View once", modifier = Modifier.padding(start = 8.dp))
                    }
                    if (sendOnce && mediaExpiry != null) Text("A shared timer now applies. Turn off View once to review the timer, or discard this attachment.")
                    else if (sendOnce) Text("Each recipient account gets one opening across its devices. Open within 30 days while online. Recipients can still capture a copy.",
                        style = MaterialTheme.typography.bodySmall)
                }
                val captionKeyboard = LocalConversationKeyboard.current
                if (!sendOnce && !protectedMessageField(captionKeyboard, "Caption (optional)", caption,
                        { caption = it }, 1024, progress == null)) {
                    PrivateClipboardProvider {
                        OutlinedTextField(caption, { if (it.encodeToByteArray().size <= 1024) caption = it }, enabled = progress == null,
                            modifier = Modifier.fillMaxWidth(), label = { Text("Caption (optional)") }, maxLines = 4)
                    }
                }
                progress?.let { Text(it); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (!sendOnce) {
                    AdditionalMediaRecipients(candidates, copies, progress == null) { copies = it }
                    if (copies.isNotEmpty()) Text("Each additional chat can require a shorter timer. Unsupported files stop the remaining sends.",
                        style = MaterialTheme.typography.bodySmall)
                    if (!selectionValid) Text("One of the conversations changed. Review the recipients again.")
                }
                TextButton(enabled = state.canSend && progress == null && !state.busy && selectionValid &&
                    (clip == null || (clip.valid(state, routing.shares.routed) && lifecycleState == Lifecycle.State.RESUMED)) &&
                    mediaChoice != null && (mediaExpiry == null || (!sendOnce && info.supportsMediaTimer() &&
                        (info.kind != MessengerAttachmentKind.File || documentReady))), onClick = {
                    val targets = copies
                    val viewOnce = sendOnce
                    val lifetime = mediaExpiry
                    val text = if (viewOnce) "" else caption.trim()
                    task("Sending attachment…") {
                        if (editing || draft !== pending || pending.needsVideoReview(approvedVideo)) return@task
                        if (clip != null && (clipSelection !== clip || !clip.valid(repo.state.value, routing.shares.routed) ||
                            lifecycle.currentState != Lifecycle.State.RESUMED)) return@task
                        val payload = pending.bytes.copyOf()
                        try {
                            if (!repo.sendAttachment(room, pending.name, pending.mime, payload, pending.voice, pending.durationMillis, text, viewOnce,
                                    expectedOwner = clip?.target?.owner, expectedAudience = clip?.target?.room,
                                    mediaExpiry = lifetime)) {
                                notice = "Check the chat and its shared timer before retrying. This attachment could not be confirmed."
                                return@task
                            }
                            if (text.isNotEmpty()) captionKeyboard?.sent()
                            // Each recipient goes through a new encryption, upload and roster check.
                            // Never retry the first chat if a separate copy fails partway through.
                            for ((index, target) in targets.withIndex()) {
                                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                if (repo.state.value.userId != owner || repo.state.value.selectedRoomId != room ||
                                    !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                                    !repo.sendAttachment(room, pending.name, pending.mime, payload, pending.voice,
                                        pending.durationMillis, text, separateCopy = target, mediaExpiry = lifetime)) {
                                    notice = "Sent to this chat and $index additional contacts. Check before resending to " +
                                        targets.drop(index).joinToString { it.peerId.orEmpty() }
                                    clearDraft()
                                    return@task
                                }
                            }
                            if (reviewingShare != null && reviewingShare === routing.shares.routed) {
                                routing.shares.routed = reviewingShare?.next()
                            }
                            clearDraft()
                        } finally { payload.fill(0) }
                    }
                }) { Text(if (copies.isEmpty()) "Send attachment" else "Send to ${copies.size + 1} chats") }
                if (reviewingShare?.next() != null) TextButton(onClick = {
                    if (reviewingShare === routing.shares.routed) routing.shares.routed = reviewingShare?.next()
                    clearDraft(); notice = null
                }, enabled = progress == null) { Text("Skip file") }
                TextButton(onClick = { clearDraft(); notice = null }, enabled = progress == null) {
                    Text(if (reviewingShare?.next() == null) "Discard" else "Discard remaining files")
                }
            }
        } }
        operation != null && openedId == null -> { {
            BackHandler(onBack = ::clearUi)
            Column(Modifier.fillMaxSize().testTag("attachment_progress").padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(operation, style = MaterialTheme.typography.titleLarge)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick = ::clearUi) { Text("Cancel") }
            }
        } }
        else -> null
    }
    val message = notice?.takeIf { openedId == null }
    val selection: (@Composable () -> Unit)? = if (pane == null && message == null) null else { {
        Column(Modifier.fillMaxSize()) {
            if (message != null) Row(Modifier.fillMaxWidth().testTag("attachment_notice").padding(16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(message, modifier = Modifier.weight(1f))
                TextButton(onClick = { notice = null }) { Text("OK") }
            }
            pane?.invoke()
            if (message != null) BackHandler { notice = null }
        }
    } }
    confirmation?.takeIf { it.export != null }?.let { requested -> AlertDialog(onDismissRequest = { confirmation = null }, title = { Text("Download using mobile data?") },
        text = { Text("Wi-Fi is unavailable. Download ${safeMediaName(requested.event.attachment?.name.orEmpty())} now?") },
        confirmButton = { TextButton(onClick = { confirmation = null; read(requested, approvedMobile = true) }) { Text("Download") } },
        dismissButton = { TextButton(onClick = { confirmation = null }) { Text("Cancel") } }) }
    return ChatMediaActions(
        shares = routing.shares,
        selection = selection,
        attach = { clearUi(); choosing = true },
        preview = { event ->
            if (runningJob?.isActive != true && (event.attachment?.viewOnce != true || (!event.own && !event.openedHere))) {
                clearUi()
                val chat = state.selectedRoom
                if (chat != null && event.liveAttachment()) {
                    val target = AttachmentReadTarget(owner, chat, event)
                    if (target.current(repo.state.value)) {
                        opened = target
                        read(MediaRead(event))
                    }
                }
            }
        },
        save = { event -> clearUi(); chooseSave(event) },
        openedId = currentPreview?.id,
        transferring = progress != null,
        reader = { event ->
            val bytes = previewBytes?.takeIf { opened === currentPreview && currentPreview?.matches(state.selectedRoom, event) == true }
            val request = confirmation
            val detail = notice
            val operation = progress
            if (bytes != null && event.attachment != null && event.liveAttachment())
                MessengerMediaPreview(event.attachment, bytes, revealInChat = true)
            if (request != null) {
                Text("Download using mobile data?")
                TextButton(onClick = { confirmation = null; read(request, approvedMobile = true) }) { Text("Download") }
            }
            if (operation != null) {
                Text(operation)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (detail != null) Text(detail)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = ::clearUi) { Text("Close") }
                if (bytes != null && event.canExportAttachment()) TextButton(onClick = { chooseSave(event) }) { Text("Save a copy…") }
                if (detail != null && bytes == null) TextButton(onClick = {
                    notice = null
                    read(MediaRead(event))
                }) { Text("Retry") }
            }
        },
    )
}

@Composable
internal fun MessengerMediaSettings(close: () -> Unit) {
    val context = LocalContext.current
    var policy by remember { mutableStateOf(mediaPolicy(context)) }
    var cleanup by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = close, title = { Text("Media and storage") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Attachments download when you open or save them. Choose when downloads may start without Wi-Fi.")
            for (value in MobileMediaPolicy.entries) Row(Modifier.fillMaxWidth().selectable(selected = policy == value,
                role = Role.RadioButton, onClick = { policy = value; setMediaPolicy(context, value) }).padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RadioButton(selected = policy == value, onClick = null); Text(value.label)
            }
            Text("Messenger releases private previews when closed. Copies you save with Android remain at the location you choose.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { cleanup = if (clearMessengerVoiceDrafts(context)) "Temporary recording files cleared." else "Could not clear every temporary file. Try again." }) { Text("Clear temporary recording files") }
            cleanup?.let { Text(it) }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Done") } })
}

@Composable
internal fun MediaTimerPicker(choice: ChatExpiry?, enabled: Boolean, select: (ChatExpiry?) -> Unit,
    document: Boolean = false, sharedDuration: ChatExpiry? = null, newDocument: Boolean = false) {
    var choosing by remember { mutableStateOf(false) }
    val effective = earlierTextTimer(choice, sharedDuration)
    OutlinedButton(enabled = enabled, onClick = { choosing = true }, modifier = Modifier.testTag("media_timer")) {
        Text(effective?.let { "Hide media after ${it.label}" } ?: "Media timer · Off")
    }
    if (sharedDuration != null) Text("Shared limit · ${sharedDuration.label}. Earlier senders can still send permanent files.",
        style = MaterialTheme.typography.bodySmall)
    if (effective != null) Text("Each copy hides within ${effective.label} of the server receiving it. " +
        "Use Alpha ${if (newDocument) 30 else if (document) 28 else 26} or later on all phones. Recipients can still capture a copy.", style = MaterialTheme.typography.bodySmall)
    if (choosing && enabled) {
        fun choose(duration: ChatExpiry?) {
            choosing = false
            select(earlierTextTimer(duration, sharedDuration))
        }
        AlertDialog(onDismissRequest = { choosing = false }, title = { Text("Disappearing media") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Choose how long this attachment and its caption stay visible. A shorter shared timer in any destination still applies to that copy.")
                Text("Timed media can be opened in Messenger until it expires. Saving, forwarding and including it in a chat backup are disabled. Encrypted history can remain.")
                if (sharedDuration != null && sharedDuration !in ChatExpiry.entries) {
                    TextButton(onClick = { choose(sharedDuration) }) {
                        Text("Use shared timer · " + sharedDuration.label)
                    }
                }
                for (duration in listOf(null) + ChatExpiry.entries.sortedBy { it.millis }) {
                    if (sharedDuration != null && (duration == null || duration.millis > sharedDuration.millis)) continue
                    TextButton(onClick = { choose(duration) }) {
                        Text((if (effective == duration) "✓ " else "") + (duration?.label ?: "Off"))
                    }
                }
                CustomChatTimer(false, { choose(it.duration) }, maximum = sharedDuration)
            } }, confirmButton = { TextButton(onClick = { choosing = false }) { Text("Cancel") } })
    }
}
