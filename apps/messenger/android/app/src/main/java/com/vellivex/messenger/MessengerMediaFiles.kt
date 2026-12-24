package com.vellivex.messenger

import android.Manifest

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Locale

internal enum class MessengerPick(val mime: String, val label: String) {
    Photo("image/*", "Photo"), Gif("image/gif", "GIF"), Video("video/*", "Short video"), File("*/*", "File"),
}

internal data class MediaPickRequest(val owner: String, val room: String, val pick: MessengerPick? = null,
    val event: String? = null, val folder: Boolean = false, val at: Long = SystemClock.elapsedRealtime())
internal fun MediaPickRequest.isCurrent(now: Long = SystemClock.elapsedRealtime()) = now - at in 0L..(15 * 60_000L)
internal data class MediaPickResult(val request: MediaPickRequest, val uri: Uri)

internal data class MediaPermissionRequest(val owner: String, val room: String, val pick: MessengerPick?,
    val at: Long = SystemClock.elapsedRealtime()) {
    init { require(pick != MessengerPick.File) }
    fun permissions() = if (pick == null) arrayOf(Manifest.permission.RECORD_AUDIO) else galleryPermissions(pick == MessengerPick.Video)
    fun isCurrent(now: Long) = now - at in 0L..(5 * 60_000L)
}
internal data class MediaPermissionReturn(val request: MediaPermissionRequest, val granted: Boolean) {
    val pick get() = request.pick
}
internal class MessengerPickerState : ViewModel() {
    val shares = MessengerShares()
    val photos = PhotoPickerRoute()
    override fun onCleared() { clear() }
    var pending: MediaPickRequest? = null
    var result by mutableStateOf<MediaPickResult?>(null)
    private var permissionRequest: MediaPermissionRequest? = null
    private var permissionInFlight = false
    var permissionResult by mutableStateOf<MediaPermissionReturn?>(null)
        private set

    fun beginPermission(request: MediaPermissionRequest) {
        if (permissionInFlight) throw MessengerFailure("Finish the Android permission request first.")
        permissionInFlight = true
        permissionRequest = request
        permissionResult = null
    }
    fun finishPermission(reply: Map<String, Boolean>, now: Long = SystemClock.elapsedRealtime()) {
        permissionInFlight = false
        val request = permissionRequest ?: return
        permissionRequest = null
        if (!request.isCurrent(now)) return
        val answered = request.permissions().mapNotNull { reply[it] }
        if (answered.isNotEmpty()) permissionResult = MediaPermissionReturn(request, answered.any { it })
    }
    fun takePermissionReturn(owner: String, room: String, now: Long = SystemClock.elapsedRealtime()): MediaPermissionReturn? {
        val returned = permissionResult ?: return null
        permissionResult = null
        return returned.takeIf { it.request.owner == owner && it.request.room == room && it.request.isCurrent(now) }
    }
    fun clear() {
        shares.clear()
        photos.clear()
        pending = null
        result = null
        permissionRequest = null
        permissionResult = null
        // Drain an outstanding OS reply before another account can use this launcher.
    }
}

// The system picker leaves the Activity. Keep only its routing data across App Lock;
// imported bytes are read only after the original account and conversation reopen.
internal class MessengerMediaPickers(activity: ComponentActivity, private val stateForAccount: () -> MessengerPickerState?) {
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { reply ->
        val state = stateForAccount() ?: return@registerForActivityResult
        val request = state.pending ?: return@registerForActivityResult
        state.pending = null
        val uri = reply.data?.data
        if (reply.resultCode == android.app.Activity.RESULT_OK && uri?.scheme == ContentResolver.SCHEME_CONTENT &&
            request.isCurrent()) state.result = MediaPickResult(request, uri)
    }
    private val permissionLauncher = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { reply ->
        stateForAccount()?.finishPermission(reply)
    }
    private val photosLauncher = activity.registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_SHARED_STREAMS)
    ) { uris -> stateForAccount()?.photos?.finish(uris) }

    fun openPhotos(owner: String, room: MessengerRoom) {
        val state = stateForAccount() ?: throw MessengerFailure("Unlock Messenger and open the conversation first.")
        state.photos.start(PhotoSelection(owner, room))
        try { photosLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        catch (_: RuntimeException) {
            state.photos.finish(emptyList())
            throw MessengerFailure("Android could not open the photo picker.")
        }
    }

    fun requestGalleryPermission(owner: String, room: String, pick: MessengerPick) =
        requestPermission(MediaPermissionRequest(owner, room, pick))
    fun requestMicrophonePermission(owner: String, room: String) =
        requestPermission(MediaPermissionRequest(owner, room, null))
    private fun requestPermission(request: MediaPermissionRequest) {
        val state = stateForAccount() ?: throw MessengerFailure("Unlock Messenger and open the conversation first.")
        state.beginPermission(request)
        try { permissionLauncher.launch(request.permissions()) } catch (_: RuntimeException) {
            state.finishPermission(emptyMap())
            throw MessengerFailure("Android could not open the permission request.")
        }
    }
    fun open(owner: String, room: String, pick: MessengerPick) = start(MediaPickRequest(owner, room, pick = pick),
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(pick.mime))
    fun addFolder(owner: String, room: String, pick: MessengerPick) = start(MediaPickRequest(owner, room, pick = pick, folder = true),
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
    fun export(owner: String, room: String, event: String, attachment: MessengerAttachment) = start(MediaPickRequest(owner, room, event = event),
        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(safeMediaMime(attachment.mimeType))
            .putExtra(Intent.EXTRA_TITLE, safeMediaName(attachment.name)))
    private fun start(request: MediaPickRequest, intent: Intent) {
        val state = stateForAccount() ?: throw MessengerFailure("Unlock Messenger and open the conversation first.")
        state.clear()
        state.pending = request
        try { launcher.launch(intent) } catch (_: RuntimeException) {
            state.clear()
            throw MessengerFailure("Android could not open the document picker.")
        }
    }
}

internal class MessengerMediaDraft(val name: String, val mime: String, val bytes: ByteArray,
    val voice: Boolean = false, val durationMillis: Long? = null)

internal fun safeMediaName(value: String): String = value.substringAfterLast('/').substringAfterLast('\\')
    .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim().take(120)
    .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "Attachment"

internal fun safeMediaMime(value: String?): String = value.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
    .takeIf { it.length <= 128 && it.matches(Regex("[a-z0-9][a-z0-9!#$&^_.+\\-]*/[a-z0-9][a-z0-9!#$&^_.+\\-]*")) }
    ?: "application/octet-stream"

internal fun readBoundedMedia(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val chunk = ByteArray(16 * 1024)
    while (true) {
        val count = input.read(chunk)
        if (count < 0) break
        if (count == 0) throw MessengerFailure("Android could not read this file.")
        if (count > MAX_ATTACHMENT_BYTES - output.size()) throw MessengerFailure("Choose a file of 12 MiB or less.")
        output.write(chunk, 0, count)
    }
    if (output.size() == 0) throw MessengerFailure("This file is empty.")
    return output.toByteArray()
}

internal fun readPickedMedia(context: Context, uri: Uri, pick: MessengerPick): MessengerMediaDraft {
    val resolver = context.contentResolver
    var name = "Attachment"
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val size = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (size >= 0 && !cursor.isNull(size) && cursor.getLong(size) > MAX_ATTACHMENT_BYTES) throw MessengerFailure("Choose a file of 12 MiB or less.")
            val displayName = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (displayName >= 0 && !cursor.isNull(displayName)) name = safeMediaName(cursor.getString(displayName))
        }
    }
    val mime = safeMediaMime(resolver.getType(uri))
    val bytes = resolver.openInputStream(uri)?.use(::readBoundedMedia) ?: throw MessengerFailure("Android could not read this file.")
    try {
        if (pick == MessengerPick.Photo && !mime.startsWith("image/")) throw MessengerFailure("Choose an image file.")
        if (pick == MessengerPick.Gif && (mime != "image/gif" || bytes.size < 6 ||
                bytes.copyOfRange(0, 6).toString(Charsets.US_ASCII) !in setOf("GIF87a", "GIF89a"))) throw MessengerFailure("Choose a GIF image.")
        if (pick == MessengerPick.Video && !mime.startsWith("video/")) throw MessengerFailure("Choose a video file.")
        privatePhotoDraft(name, mime, bytes)?.let { cleaned ->
            bytes.fill(0)
            return cleaned
        }
        val duration = if (mime.startsWith("video/")) inspectMessengerMediaDuration(bytes, mime)
            ?: throw MessengerFailure("Choose a supported video up to 5 minutes and 12 MiB.") else null
        return MessengerMediaDraft(name, mime, bytes, durationMillis = duration)
    } catch (e: Exception) { bytes.fill(0); throw e }
}

internal enum class MobileMediaPolicy(val label: String) { WifiOnly("Wi-Fi only"), Ask("Ask before downloading"), Allow("Allow mobile data") }
internal fun mediaPolicy(context: Context): MobileMediaPolicy = MobileMediaPolicy.entries.firstOrNull {
    it.name == context.getSharedPreferences("messenger_media_settings", Context.MODE_PRIVATE).getString("mobile", null)
} ?: MobileMediaPolicy.Ask
internal fun setMediaPolicy(context: Context, value: MobileMediaPolicy) {
    context.getSharedPreferences("messenger_media_settings", Context.MODE_PRIVATE).edit().putString("mobile", value.name).apply()
}
internal fun isMediaWifi(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
    return try {
        manager.getNetworkCapabilities(manager.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } catch (_: SecurityException) {
        // Treat an inaccessible network type like any other unconfirmed Wi-Fi connection.
        false
    }
}
internal fun clearMessengerVoiceDrafts(context: Context): Boolean {
    val directory = File(context.cacheDir, "messenger-voice-drafts")
    return !directory.exists() || directory.deleteRecursively()
}
internal fun clearMessengerMediaData(context: Context): Boolean {
    var grantsRemoved = true
    try {
        for (root in attachmentRoots(context)) {
            try { if (!forgetAttachmentRoot(context, root)) grantsRemoved = false }
            catch (_: RuntimeException) { grantsRemoved = false }
        }
    } catch (_: RuntimeException) { grantsRemoved = false }
    val draftsRemoved = clearMessengerVoiceDrafts(context)
    val settingsRemoved = context.getSharedPreferences("messenger_media_settings", Context.MODE_PRIVATE).edit().clear().commit()
    return grantsRemoved && draftsRemoved && settingsRemoved
}
