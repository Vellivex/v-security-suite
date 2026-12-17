package com.vellivex.messenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.paint
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Keep only the picker route across App Lock. An old result must never land in a
// different account or conversation. Process death discards the registration key.
internal class WallpaperRouting : ViewModel() {
    val key = "wallpaper-" + UUID.randomUUID()
    var pending: Triple<String, String, Long>? = null
}

private fun wallpaperJpeg(context: Context, uri: Uri): ByteArray {
    require(uri.scheme == "content")
    val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use(::readBoundedMedia)
    // The photo editor bounds source dimensions, applies EXIF orientation and downsamples on decode.
    val source = try { editorBitmap(bytes) } finally { bytes.fill(0) }
    try {
        for (edge in listOf(960, 720, 480, 320)) {
            val scale = minOf(1f, edge.toFloat() / maxOf(source.width, source.height))
            val scaled = Bitmap.createScaledBitmap(source, (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1), true)
            try {
                val output = ByteArrayOutputStream()
                check(scaled.compress(Bitmap.CompressFormat.JPEG, 78, output))
                if (output.size() <= WALLPAPER_BYTES) return output.toByteArray()
            } finally { if (scaled !== source) scaled.recycle() }
        }
        error("Wallpaper too large")
    } finally { source.recycle() }
}

private fun decodeWallpaper(encoded: String): ImageBitmap? {
    val bytes = Base64.getDecoder().decode(encoded)
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bytes.size <= WALLPAPER_BYTES && bounds.outMimeType == "image/jpeg" &&
            bounds.outWidth in 1..960 && bounds.outHeight in 1..960)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    } finally { bytes.fill(0) }
}

@Composable
internal fun chatWallpaper(inbox: InboxController?, roomId: String?): Modifier {
    val activity = LocalActivity.current as? ComponentActivity ?: return Modifier
    if (inbox == null || roomId == null || inbox.value == null) return Modifier
    val routing = remember(activity) { ViewModelProvider(activity)[WallpaperRouting::class.java] }
    var selection by remember(inbox, roomId) { mutableStateOf<Uri?>(null) }
    var error by remember(inbox, roomId) { mutableStateOf<String?>(null) }
    DisposableEffect(activity, inbox, roomId) {
        val launcher = activity.activityResultRegistry.register(routing.key, ActivityResultContracts.PickVisualMedia()) { uri ->
            val request = routing.pending
            routing.pending = null
            if (uri != null && request != null && request.first == inbox.owner && request.second == roomId &&
                SystemClock.elapsedRealtime() - request.third in 0L..300_000L) selection = uri
        }
        inbox.wallpaperPicker = {
            routing.pending = Triple(inbox.owner, roomId, SystemClock.elapsedRealtime())
            try { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            catch (_: RuntimeException) { routing.pending = null; error = "Android could not open the photo picker." }
        }
        onDispose { inbox.wallpaperPicker = null; launcher.unregister() }
    }
    LaunchedEffect(selection) {
        val uri = selection ?: return@LaunchedEffect
        var jpeg: ByteArray? = null
        try {
            withContext(Dispatchers.IO) { jpeg = wallpaperJpeg(activity.applicationContext, uri) }
            val state = inbox.repository.state.value
            if (state.userId == inbox.owner && state.selectedRoomId == roomId && !inbox.writing) {
                val next = requireNotNull(inbox.value).withWallpaper(roomId, requireNotNull(jpeg))
                inbox.save(next) {}
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "Choose a photo up to 12 MiB. If wallpaper storage is full, remove another wallpaper first." }
        finally { jpeg?.fill(0); selection = null }
    }
    error?.let { message ->
        AlertDialog(onDismissRequest = { error = null }, text = { Text(message) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } })
    }
    val encoded = inbox.value?.wallpapers?.get(roomId) ?: return Modifier
    return key(inbox.owner, roomId, encoded) {
        val image by produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.Default) { runCatching { decodeWallpaper(encoded) }.getOrNull() }
        }
        image?.let {
            Modifier.clipToBounds().paint(BitmapPainter(it), sizeToIntrinsics = false, contentScale = ContentScale.Crop, alpha = 0.18f)
        } ?: Modifier
    }
}
