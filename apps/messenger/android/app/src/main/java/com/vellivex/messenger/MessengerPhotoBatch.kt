package com.vellivex.messenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Only routing information and temporary grants can cross the system picker/App Lock boundary.
internal class PhotoSelection(val owner: String, val room: MessengerRoom, val at: Long = SystemClock.elapsedRealtime()) {
    fun matches(state: MessengerState): Boolean = state.userId == owner && state.canSend &&
        state.selectedRoom?.let { it.selfNotes == room.selfNotes && it.sameLocationAudience(room) } == true
    fun current(now: Long) = now - at in 0L..300_000L
}

internal class PickedPhotos(val selection: PhotoSelection, val uris: List<Uri>)

internal class PhotoPickerRoute {
    private var inFlight = false
    private var pending: PhotoSelection? = null
    var result by mutableStateOf<PickedPhotos?>(null)
        private set

    fun start(selection: PhotoSelection) {
        if (inFlight) throw MessengerFailure("Finish choosing photos first.")
        inFlight = true
        pending = selection
        result = null
    }

    fun finish(uris: List<Uri>) {
        inFlight = false
        val selection = pending ?: return
        pending = null
        // Some document picker fallbacks ignore the selection limit. Never silently truncate.
        if (uris.isNotEmpty()) result = PickedPhotos(selection,
            if (uris.size <= MAX_SHARED_STREAMS && uris.distinct().size == uris.size) uris.toList() else emptyList())
    }

    fun clear() {
        pending = null
        result = null
        // Keep any outstanding reply quarantined even if the account changes.
    }
}

// Retain at most ten 1 MiB stills. Never put original bytes, URIs, names or captions in saved state.
internal const val BATCH_JPEG_LIMIT = 1024 * 1024

internal fun prepareBatchPhoto(input: ByteArray): ByteArray {
    require(input.size in 1..MAX_ATTACHMENT_BYTES)
    val bitmap = editorBitmap(input) // bounds source dimensions, subsamples, honours EXIF orientation
    return try { encodeBatchPhoto(bitmap) } finally { bitmap.recycle() }
}

// Edits follow exactly the same size, flattening and metadata rules as the
// original selection. Encode the rendered pixels once, without touching disk.
internal fun encodeBatchPhoto(bitmap: Bitmap): ByteArray {
    for (edge in intArrayOf(1600, 1280, 960, 640)) {
        val factor = minOf(1f, edge.toFloat() / maxOf(bitmap.width, bitmap.height))
        val width = (bitmap.width * factor).toInt().coerceAtLeast(1)
        val height = (bitmap.height * factor).toInt().coerceAtLeast(1)
        // A fresh opaque surface strips metadata, colour profiles and hidden transparent pixels.
        val canvasBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(canvasBitmap)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(bitmap, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
            val output = ByteArrayOutputStream()
            check(canvasBitmap.compress(Bitmap.CompressFormat.JPEG, 88, output))
            if (output.size() in 1..BATCH_JPEG_LIMIT) return output.toByteArray()
        } finally { canvasBitmap.recycle() }
    }
    throw MessengerFailure("Choose a smaller photo.")
}

internal fun readBatchPhoto(context: Context, uri: Uri): ByteArray {
    if (!canReadSharedUri(context, uri)) throw MessengerFailure("Choose the photos again and grant read access.")
    val resolver = context.contentResolver
    require(safeMediaMime(resolver.getType(uri)).startsWith("image/"))
    val original = requireNotNull(resolver.openInputStream(uri)).use(::readBoundedMedia)
    return try { prepareBatchPhoto(original) } finally { original.fill(0) }
}

internal class BatchPhoto(val jpeg: ByteArray) {
    init { require(jpeg.size in 1..BATCH_JPEG_LIMIT) }

    var caption by mutableStateOf("")
        private set

    fun updateCaption(value: String): Boolean {
        caption = checkedShareText(value, 1) ?: return false
        return true
    }

    fun wipe() { jpeg.fill(0); caption = "" }
}

internal class PhotoBatch(val selection: PhotoSelection, photos: List<BatchPhoto>) {
    init {
        require(photos.size in 1..MAX_SHARED_STREAMS && photos.map { it.jpeg }.toSet().size == photos.size)
    }

    var remaining by mutableStateOf(photos.toList())
        private set
    var viewOnce by mutableStateOf(false)
        private set

    fun setOnce(enabled: Boolean) {
        require(!enabled || (!selection.room.selfNotes && remaining.all { it.caption.isEmpty() }))
        viewOnce = enabled
    }

    fun move(index: Int, destination: Int) {
        require(index in remaining.indices && destination in remaining.indices)
        remaining = remaining.toMutableList().apply { add(destination, removeAt(index)) }
    }

    private var delivering = false

    // Apply to the exact photo still under review. The caller hands over a new,
    // independently encoded buffer. No other item can acquire its caption or pixels.
    fun applyEdit(index: Int, expected: BatchPhoto, jpeg: ByteArray): Boolean {
        if (remaining.any { it.jpeg === jpeg }) return false
        val valid = !delivering && remaining.getOrNull(index) === expected &&
            jpeg.size in 1..BATCH_JPEG_LIMIT && (!viewOnce || expected.caption.isEmpty())
        if (!valid) {
            jpeg.fill(0)
            return false
        }
        val replacement = BatchPhoto(jpeg)
        if (!replacement.updateCaption(expected.caption)) {
            replacement.wipe()
            return false
        }
        remaining = remaining.toMutableList().apply { set(index, replacement) }
        expected.wipe()
        return true
    }

    fun discard(index: Int) {
        remaining = remaining.toMutableList().apply { removeAt(index).wipe() }
    }

    fun clear() {
        remaining.forEach { it.wipe() }
        remaining = emptyList()
    }

    // Each message has its own encrypted upload. Remove acknowledged messages immediately so that a
    // later failure, cancellation or retry cannot replay a successful prefix of the selection.
    suspend fun deliver(send: suspend (ByteArray, String, Boolean) -> Boolean): Int {
        check(!delivering)
        delivering = true
        try {
            var confirmed = 0
            while (remaining.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val photo = remaining.first()
                require(!viewOnce || photo.caption.isEmpty())
                val payload = photo.jpeg.copyOf()
                val sent = try { send(payload, photo.caption.trim(), viewOnce) } finally { payload.fill(0) }
                if (!sent || remaining.firstOrNull() !== photo) break
                discard(0)
                confirmed++
            }
            return confirmed
        } finally { delivering = false }
    }
}
