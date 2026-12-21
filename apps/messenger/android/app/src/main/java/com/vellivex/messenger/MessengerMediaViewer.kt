package com.vellivex.messenger

import android.content.Context
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.ImageView
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.max

private const val PREVIEW_EDGE = 1280
private const val MAX_SOURCE_PIXELS = 64_000_000L
private const val MAX_VIDEO_MILLIS = 300_000L
private const val MAX_VOICE_MILLIS = 600_000L
private const val MAX_AUDIO_MILLIS = 600_000L

/** Keep the native reader's buffer valid even when the chat discards its preview during playback. */
private class AttachmentDataSource(input: ByteArray) : MediaDataSource() {
    private var bytes: ByteArray? = input.copyOf()
    @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        val data = bytes ?: return -1
        if (position < 0 || offset < 0 || size < 0 || offset > buffer.size - size) throw IOException("Invalid media read")
        if (size == 0) return 0
        if (position >= data.size) return -1
        val start = position.toInt()
        val count = minOf(size, data.size - start)
        data.copyInto(buffer, offset, start, start + count)
        return count
    }
    @Synchronized override fun getSize(): Long = bytes?.size?.toLong() ?: -1L
    @Synchronized override fun close() { bytes?.fill(0); bytes = null }
}

private data class MediaTracks(val width: Int, val height: Int, val durationMillis: Long)

/** Call on IO; the sender and viewer use the same inspection of the actual track headers. */
internal fun inspectMessengerMediaDuration(bytes: ByteArray, mimeType: String): Long? {
    if (!mimeType.startsWith("audio/") && !mimeType.startsWith("video/")) return null
    return inspectTracks(bytes, video = mimeType.startsWith("video/"))?.durationMillis
}

private fun inspectTracks(bytes: ByteArray, video: Boolean): MediaTracks? {
    if (bytes.isEmpty() || bytes.size > MAX_ATTACHMENT_BYTES || !recognizableMediaContainer(bytes)) return null
    val extractor = try { MediaExtractor() } catch (_: RuntimeException) { return null }
    val source = AttachmentDataSource(bytes)
    try {
        extractor.setDataSource(source)
        if (extractor.trackCount !in 1..8) return null
        var width = 0
        var height = 0
        var lengthUs = 0L
        var hasAudio = false
        for (index in 0 until extractor.trackCount) {
            val track = extractor.getTrackFormat(index)
            val mime = track.getString(MediaFormat.KEY_MIME) ?: return null
            when {
                mime.startsWith("video/") -> {
                    if (!video || width != 0) return null
                    width = track.getInteger(MediaFormat.KEY_WIDTH)
                    height = track.getInteger(MediaFormat.KEY_HEIGHT)
                    if (width !in 1..4096 || height !in 1..4096 || width.toLong() * height > 8_900_000L) return null
                    if (track.containsKey(MediaFormat.KEY_ROTATION) && track.getInteger(MediaFormat.KEY_ROTATION) % 180 != 0) {
                        val oldWidth = width; width = height; height = oldWidth
                    }
                }
                mime.startsWith("audio/") -> {
                    if (track.getInteger(MediaFormat.KEY_CHANNEL_COUNT) !in 1..8 || track.getInteger(MediaFormat.KEY_SAMPLE_RATE) !in 1..192000) return null
                    hasAudio = true
                }
                else -> continue
            }
            val trackDuration = track.getLong(MediaFormat.KEY_DURATION)
            if (trackDuration <= 0) return null
            lengthUs = max(lengthUs, trackDuration)
        }
        if ((video && width == 0) || (!video && !hasAudio)) return null
        val limit = if (video) MAX_VIDEO_MILLIS else MAX_AUDIO_MILLIS
        if (lengthUs !in 1..(limit * 1000)) return null
        return MediaTracks(width, height, (lengthUs + 999) / 1000)
    } catch (_: IOException) { return null }
    catch (_: RuntimeException) { return null }
    finally {
        try { extractor.release() } catch (_: RuntimeException) { }
        source.close()
    }
}

private fun recognizableMediaContainer(data: ByteArray): Boolean {
    fun prefix(offset: Int, ascii: String) = data.size >= offset + ascii.length &&
        ascii.indices.all { data[offset + it].toInt() == ascii[it].code }
    if (data.size < 8) return false
    // MP4/3GPP, Ogg, WebM, WAV, FLAC, MPEG audio/AAC and AMR. Never hand a playlist to MediaPlayer.
    return prefix(4, "ftyp") || prefix(0, "OggS") || prefix(0, "fLaC") || prefix(0, "ID3") || prefix(0, "#!AMR") ||
        (prefix(0, "RIFF") && prefix(8, "WAVE")) || (data[0] == 0x1a.toByte() && data[1] == 0x45.toByte() &&
            data[2] == 0xdf.toByte() && data[3] == 0xa3.toByte()) || (data[0] == 0xff.toByte() && data[1].toInt() and 0xe0 == 0xe0)
}

private sealed interface PreviewContent {
    data object Loading : PreviewContent
    data object Unavailable : PreviewContent
    data class Picture(val drawable: Drawable) : PreviewContent
    data class Playback(val tracks: MediaTracks) : PreviewContent
    class PlainText(val document: PrivateTextDocument) : PreviewContent
}

@Composable
internal fun MessengerMediaPreview(attachment: MessengerAttachment, bytes: ByteArray, revealInChat: Boolean = false,
    documentControls: (@Composable () -> Unit)? = null): Unit = key(attachment, bytes) {
    if (attachment.isPrivatePdf()) {
        PrivatePdfPreview(attachment, bytes, if (revealInChat) null else documentControls)
    } else {
        OrdinaryMediaPreview(attachment, bytes, revealInChat, documentControls)
    }
}

@Composable
private fun OrdinaryMediaPreview(attachment: MessengerAttachment, bytes: ByteArray, revealInChat: Boolean,
    documentControls: (@Composable () -> Unit)?) {
    val resources = LocalContext.current.resources
    val preview by produceState<PreviewContent>(PreviewContent.Loading, attachment, bytes) {
        value = withContext(Dispatchers.IO) {
            if (bytes.isEmpty() || bytes.size > MAX_ATTACHMENT_BYTES) return@withContext PreviewContent.Unavailable
            when (attachment.kind) {
                MessengerAttachmentKind.Image, MessengerAttachmentKind.Gif ->
                    previewDrawable(bytes, resources)?.let { PreviewContent.Picture(it) }
                MessengerAttachmentKind.Video, MessengerAttachmentKind.Audio, MessengerAttachmentKind.Voice ->
                    inspectTracks(bytes, attachment.kind == MessengerAttachmentKind.Video)
                        ?.takeIf { attachment.kind != MessengerAttachmentKind.Voice || it.durationMillis <= MAX_VOICE_MILLIS }
                        ?.let { PreviewContent.Playback(it) }
                MessengerAttachmentKind.File -> PrivateTextDocument.inspect(attachment, bytes)?.let { PreviewContent.PlainText(it) }
            } ?: PreviewContent.Unavailable
        }
    }
    if (revealInChat) {
        val requester = remember(bytes) { BringIntoViewRequester() }
        Box(Modifier.fillMaxWidth().bringIntoViewRequester(requester)) {
            MediaPreviewContent(preview, attachment.name, bytes)
        }
        LaunchedEffect(requester, preview) {
            if (preview != PreviewContent.Loading) {
                // The message grows after decoding, including when it was the bottom row in the chat.
                withFrameNanos { }
                requester.bringIntoView()
            }
        }
    } else {
        MediaPreviewContent(preview, attachment.name, bytes)
        if (preview is PreviewContent.PlainText) documentControls?.invoke()
    }
}

@Composable
private fun MediaPreviewContent(p: PreviewContent, name: String, bytes: ByteArray) {
    when (p) {
        PreviewContent.Loading -> CircularProgressIndicator()
        PreviewContent.Unavailable -> Text("A private preview is unavailable for this file.")
        is PreviewContent.Picture -> key(p.drawable) {
            val drawable = p.drawable
            val bounds = Modifier.fillMaxWidth().heightIn(min = 60.dp, max = 300.dp)
            if (drawable is BitmapDrawable) {
                Image(bitmap = drawable.bitmap.asImageBitmap(), contentDescription = name, modifier = bounds)
            } else {
                AndroidView(factory = { context -> ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                    contentDescription = name
                    setImageDrawable(drawable)
                } }, modifier = bounds)
                LifecycleResumeEffect(drawable) {
                    (drawable as? Animatable)?.start()
                    onPauseOrDispose { (drawable as? Animatable)?.stop() }
                }
            }
        }
        is PreviewContent.PlainText -> DocumentPages(p.document, bytes)
        is PreviewContent.Playback -> key(bytes) { AttachmentPlayback(bytes, p.tracks) }
    }
}

@Composable
private fun PrivatePdfPreview(attachment: MessengerAttachment, bytes: ByteArray, controls: (@Composable () -> Unit)?) {
    val app = LocalContext.current.applicationContext
    var page by remember { mutableStateOf(0) }
    var zoom by remember { mutableStateOf(false) }
    key(page) {
        var result by remember { mutableStateOf<PrivatePdfPage?>(null) }
        var done by remember { mutableStateOf(false) }
        LaunchedEffect(bytes, page) {
            result = privatePdfPage(app, attachment, bytes, page)
            done = true
        }
        val shown = result
        Column(Modifier.fillMaxWidth()) {
            if (!done) CircularProgressIndicator()
            else if (shown == null) {
                Text("This PDF page cannot be opened privately. Use Android 11 or later and an unprotected PDF of up to 64 pages and 4 MiB.")
                if (page > 0) TextButton(onClick = { page-- }) { Text("Previous") }
            } else {
                val bitmap = shown.bitmap
                val width = if (zoom) bitmap.width.dp else 0.dp
                val aspect = bitmap.width.toFloat() / bitmap.height
                val area = if (zoom) Modifier.horizontalScroll(rememberScrollState()) else Modifier
                Box(Modifier.fillMaxWidth().heightIn(max = 430.dp).verticalScroll(rememberScrollState()).then(area)) {
                    Image(bitmap = bitmap.asImageBitmap(), contentDescription = "PDF page " + (page + 1),
                        modifier = (if (zoom) Modifier.width(width) else Modifier.fillMaxWidth()).aspectRatio(aspect))
                }
                Text("Page " + (page + 1) + " of " + shown.count)
                Row {
                    TextButton(onClick = { if (page > 0) page-- }, enabled = page > 0) { Text("Previous") }
                    TextButton(onClick = { if (page + 1 < shown.count) page++ },
                        enabled = page + 1 < shown.count) { Text("Next") }
                    TextButton(onClick = { zoom = !zoom }) { Text(if (zoom) "Fit" else "Zoom") }
                }
                controls?.invoke()
            }
        }
    }
}

@Composable
private fun DocumentPages(document: PrivateTextDocument, bytes: ByteArray) {
    var page by remember(document) { mutableStateOf(0) }
    // Plain Compose text only, with no link handling, scripts, clipboard action or saved text state.
    Column(Modifier.fillMaxWidth()) {
        if (document.pages > 1) {
            Text("Page " + (page + 1) + " of " + document.pages)
            Row {
                TextButton(onClick = { if (page > 0) page-- }, enabled = page > 0) { Text("Previous") }
                TextButton(onClick = { if (page + 1 < document.pages) page++ }, enabled = page + 1 < document.pages) { Text("Next") }
            }
            if (document.pages > 10) androidx.compose.material3.Slider(
                value = page.toFloat(), valueRange = 0f..(document.pages - 1).toFloat(),
                onValueChange = { page = it.toInt().coerceIn(0, document.pages - 1) },
                modifier = Modifier.semantics { contentDescription = "Document page" },
            )
        }
        key(page) {
            Text(remember(document, page) { document.page(bytes, page) },
                modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState()))
        }
    }
}

private fun previewDrawable(bytes: ByteArray, resources: Resources): Drawable? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val w = bounds.outWidth
    val h = bounds.outHeight
    if (w !in 1..16384 || h !in 1..16384 || w.toLong() * h > MAX_SOURCE_PIXELS) return null
    if (bounds.outMimeType !in setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/heif", "image/heic", "image/avif")) return null
    var sample = 1
    while ((max(w, h) + sample - 1) / sample > PREVIEW_EDGE) sample *= 2
    return try {
        if (Build.VERSION.SDK_INT >= 28) {
            val animate = bounds.outMimeType == "image/gif" && boundedGif(bytes, w, h)
            decodePicture(bytes, sample, animate, resources)
        } else BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?.let { BitmapDrawable(resources, it) }
    } catch (_: IOException) { null } catch (_: RuntimeException) { null }
}

@RequiresApi(28)
private fun decodePicture(bytes: ByteArray, sample: Int, animate: Boolean, resources: Resources): Drawable {
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    val options = ImageDecoder.OnHeaderDecodedListener { decoder, _, _ ->
        decoder.setTargetSampleSize(sample)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    return if (animate) ImageDecoder.decodeDrawable(source, options)
        else BitmapDrawable(resources, ImageDecoder.decodeBitmap(source, options))
}

// Only animate small, structurally valid GIFs. Larger animations still have a bounded first-frame preview.
private fun boundedGif(bytes: ByteArray, width: Int, height: Int): Boolean {
    if (width > 1280 || height > 1280 || bytes.size < 14) return false
    fun octet(i: Int) = bytes[i].toInt() and 255
    fun palette(packed: Int) = if (packed and 128 != 0) 3 * (2 shl (packed and 7)) else 0
    var pos = 13 + palette(octet(10))
    var frames = 0
    while (pos < bytes.size) {
        when (octet(pos++)) {
            0x3b -> return frames > 0
            0x21 -> pos++ // Extension label, followed by data sub-blocks.
            0x2c -> {
                if (pos + 9 > bytes.size) return false
                val fw = octet(pos + 4) or (octet(pos + 5) shl 8)
                val fh = octet(pos + 6) or (octet(pos + 7) shl 8)
                if (fw !in 1..width || fh !in 1..height) return false
                frames++
                if (frames > 180 || frames.toLong() * width * height > 48_000_000L) return false
                pos += 10 + palette(octet(pos + 8)) // Descriptor, optional local palette, LZW code size.
            }
            else -> return false
        }
        do {
            if (pos >= bytes.size) return false
            val count = octet(pos++)
            pos += count
        } while (count != 0)
    }
    return false
}

private class AttachmentPlayer(context: Context, bytes: ByteArray, private val tracks: MediaTracks) {
    private val media = MediaPlayer()
    private val data = AttachmentDataSource(bytes)
    private val manager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { if (it < 0) pause() }.build()
    var ready by mutableStateOf(false); private set
    var playing by mutableStateOf(false); private set
    var failed by mutableStateOf(false); private set
    private var closed = false

    fun prepare() {
        try {
            media.setAudioAttributes(attributes)
            media.setOnErrorListener { _, _, _ -> if (!closed) fail(); true }
            media.setOnCompletionListener {
                if (!closed) { playing = false; releaseFocus() }
            }
            media.setOnPreparedListener {
                if (!closed) {
                    val maxDuration = if (tracks.width == 0) MAX_AUDIO_MILLIS else MAX_VIDEO_MILLIS
                    if (it.duration.toLong() !in 1..maxDuration) fail() else ready = true
                }
            }
            media.setDataSource(data)
            media.prepareAsync()
        } catch (_: IOException) { fail() } catch (_: RuntimeException) { fail() }
    }
    private fun fail() { ready = false; failed = true; close() }
    fun display(holder: SurfaceHolder?) {
        if (!closed) try { media.setDisplay(holder) } catch (_: RuntimeException) { fail() }
    }
    var speed by mutableStateOf(1f); private set
    fun cycleSpeed() {
        if (closed || !ready || tracks.width != 0) return
        val next = when (speed) { 1f -> 1.5f; 1.5f -> 2f; else -> 1f }
        try {
            // PlaybackParams with a nonzero speed starts playback, even on paused players.
            if (playing) media.playbackParams = media.playbackParams.setSpeed(next)
            speed = next
        } catch (_: RuntimeException) { speed = 1f }
    }
    fun toggle() {
        if (!ready || closed) return
        if (playing) { pause(); return }
        try {
            if (manager?.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
            media.start(); playing = true
            if (tracks.width == 0) try {
                media.playbackParams = media.playbackParams.setSpeed(speed)
            } catch (_: RuntimeException) { speed = 1f }
        } catch (_: RuntimeException) { fail() }
    }
    fun pause() {
        if (closed || !playing) return
        try { media.pause() } catch (_: RuntimeException) { fail() }
        playing = false
        releaseFocus()
    }
    private fun releaseFocus() {
        try { manager?.abandonAudioFocusRequest(focus) } catch (_: RuntimeException) { }
    }
    fun seek(target: Int) {
        if (closed || !ready) return
        try {
            val end = media.duration.toLong().coerceAtLeast(1L)
            media.seekTo(target.toLong().coerceIn(0L, end - 1), MediaPlayer.SEEK_CLOSEST)
        } catch (_: RuntimeException) { fail() }
    }
    fun position(): Int = if (ready && !closed) try { media.currentPosition } catch (_: IllegalStateException) { 0 } else 0
    fun close() {
        if (closed) return
        closed = true; playing = false; ready = false
        releaseFocus()
        try { media.release() } catch (_: RuntimeException) { }
        data.close()
    }
}

@Composable
private fun AttachmentPlayback(bytes: ByteArray, tracks: MediaTracks) {
    val context = LocalContext.current
    val player = remember(bytes) {
        try { AttachmentPlayer(context, bytes, tracks) } catch (_: RuntimeException) { null }
    }
    if (player == null) { Text("Playback is unavailable on this phone."); return }
    DisposableEffect(player) {
        player.prepare()
        onDispose { player.close() }
    }
    LifecycleResumeEffect(player) { onPauseOrDispose { player.pause() } }
    if (player.failed) { Text("Playback is unavailable on this phone."); return }
    var elapsed by remember(player) { mutableStateOf(0) }
    var seekTarget by remember(player) { mutableStateOf<Int?>(null) }
    LaunchedEffect(player.playing, player) {
        elapsed = player.position()
        while (player.playing) { delay(350); elapsed = player.position() }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (tracks.width > 0) AndroidView(factory = { c -> SurfaceView(c).apply {
            setSecure(true)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) = player.display(holder)
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                override fun surfaceDestroyed(holder: SurfaceHolder) { player.pause(); player.display(null) }
            })
        } }, modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).aspectRatio(tracks.width.toFloat() / tracks.height))
        androidx.compose.material3.Slider(
            value = (seekTarget ?: elapsed).toFloat(), enabled = player.ready,
            valueRange = 0f..tracks.durationMillis.coerceAtLeast(1L).toFloat(),
            onValueChange = { seekTarget = it.toInt() },
            onValueChangeFinished = {
                seekTarget?.let { player.seek(it); elapsed = it }
                seekTarget = null
            },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Playback position" }
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = player::toggle, enabled = player.ready) { Text(if (player.playing) "Pause" else "Play") }
            Text("${playbackTime((seekTarget ?: elapsed).toLong())} / ${playbackTime(tracks.durationMillis)}")
            if (tracks.width == 0) TextButton(onClick = player::cycleSpeed, enabled = player.ready) {
                Text(if (player.speed == 1.5f) "1.5×" else "${player.speed.toInt()}×")
            }
        }
    }
}

private fun playbackTime(millis: Long): String = String.format(Locale.ROOT, "%d:%02d", millis / 60000, (millis / 1000) % 60)
