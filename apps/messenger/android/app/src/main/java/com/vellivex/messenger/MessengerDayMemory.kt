// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Read one explicitly selected image. No gallery crawl, persistent URI, file name
// or chat pointer. A new opaque canvas strips metadata and transparent pixels.
internal fun dayMemoryPreview(bytes: ByteArray): String {
    require(bytes.size in 1..MAX_ATTACHMENT_BYTES)
    val original = editorBitmap(bytes)
    try {
        for (size in listOf(480, 360, 240, 160)) {
            val scale = minOf(1f, size.toFloat() / maxOf(original.width, original.height))
            val w = maxOf(1, (original.width * scale).toInt())
            val h = maxOf(1, (original.height * scale).toInt())
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(android.graphics.Color.WHITE)
                canvas.drawBitmap(original, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
                val result = ByteArrayOutputStream()
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 78, result))
                if (result.size() in 1..DAY_PHOTO_MAX) {
                    val jpeg = result.toByteArray()
                    return try { Base64.getEncoder().encodeToString(jpeg) } finally { jpeg.fill(0) }
                }
            } finally { bitmap.recycle() }
        }
    } finally { original.recycle() }
    throw MessengerFailure("Choose a smaller photo.")
}

internal fun pickMemory(context: Context, uri: Uri): String {
    require(canReadSharedUri(context, uri))
    val resolver = context.contentResolver
    require(safeMediaMime(resolver.getType(uri)).startsWith("image/"))
    val bytes = requireNotNull(resolver.openInputStream(uri)).use(::readBoundedMedia)
    return try { dayMemoryPreview(bytes) } finally { bytes.fill(0) }
}

private fun decodeMemory(encoded: String): ImageBitmap? {
    val bytes = Base64.getDecoder().decode(encoded)
    try {
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
        require(bytes.size <= DAY_PHOTO_MAX && info.outMimeType == "image/jpeg" &&
            info.outWidth in 1..480 && info.outHeight in 1..480)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    } finally { bytes.fill(0) }
}

@Composable
internal fun DayPhoto(encoded: String) {
    if (encoded.isEmpty()) return
    key(encoded) {
        val image by produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.Default) { runCatching { decodeMemory(encoded) }.getOrNull() }
        }
        image?.let { photo ->
            Image(photo, "Private memory", contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp).clip(RoundedCornerShape(18.dp)))
        }
    }
}

// App Lock dismisses the editor when the system photo picker takes over.
// Carry only routing information and a temporary URI across that boundary.
// Raw images, drafts and account data never go to the saved-state registry.
internal class DayPhotoReturn(val target: DayPhotoTarget, uri: Uri) {
    private var selected: Uri? = uri
    val available: Boolean get() = selected != null
    fun takeOnce() = selected.also { selected = null }
    override fun toString() = "DayPhotoReturn(private)"
}

internal class DayPicker : ViewModel() {
    private var pending: DayPhotoTarget? = null
    var result by mutableStateOf<DayPhotoReturn?>(null)
        private set

    fun clear() {
        pending = null
        result = null
    }
    override fun onCleared() = clear()

    fun open(activity: ComponentActivity, owner: String, store: String, id: String?, time: Long): Boolean {
        val request = DayPhotoTarget(owner, store, id, time, SystemClock.elapsedRealtime())
        clear()
        pending = request
        var launcher: ActivityResultLauncher<PickVisualMediaRequest>? = null
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                launcher?.unregister()
                if (pending === request) pending = null
            }
        }
        activity.lifecycle.addObserver(observer)
        return try {
            val key = "day-memory-" + UUID.randomUUID()
            launcher = activity.activityResultRegistry.register(key, ActivityResultContracts.PickVisualMedia()) { uri ->
                activity.lifecycle.removeObserver(observer)
                launcher?.unregister()
                if (pending === request) {
                    pending = null
                    if (uri != null && uri.scheme == "content" && request.accepts(owner, store, SystemClock.elapsedRealtime()))
                        result = DayPhotoReturn(request, uri)
                }
            }
            launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            viewModelScope.launch {
                delay(300_000L)
                if (pending === request || result?.target === request) clear()
            }
            true
        } catch (_: RuntimeException) {
            activity.lifecycle.removeObserver(observer)
            launcher?.unregister()
            clear()
            false
        }
    }
}

@Composable
internal fun dayPicker(): DayPicker? {
    val activity = LocalActivity.current as? ComponentActivity ?: return null
    return remember(activity) { ViewModelProvider(activity)[DayPicker::class.java] }
}

// Called only from the authenticated personal dashboard. A late picker result
// cannot create a memory, return to a chat or cross a sign-out by itself.
@Composable
internal fun DayMemoryReturn(inbox: InboxController, review: () -> Unit) {
    val picker = dayPicker() ?: return
    val choice = picker.result ?: return
    val store = inbox.repository.historyStoreId(inbox.owner)
    val open by rememberUpdatedState(review)
    LifecycleResumeEffect(choice, inbox.owner, store) {
        if (choice.target.accepts(inbox.owner, store, SystemClock.elapsedRealtime())) open() else picker.clear()
        onPauseOrDispose { }
    }
}

internal val LocalDayPicker = staticCompositionLocalOf<((String?, Long) -> Boolean)?> { null }

@Composable
internal fun DayMemoryChooser(initial: DayItem, draft: DayItem, change: (String) -> Unit) {
    DayPhoto(draft.photo)
    TogetherHint("A small copy stays in My Day on this phone. Removing it won’t delete the original. Photo memories can’t be shared in chats.")
    val route = LocalDayPicker.current
    if (route == null) {
        TogetherHint("Open My Day outside the chat to choose a photo.")
        return
    }
    var failed by remember { mutableStateOf(false) }
    val existing = initial.title.isNotBlank()
    val ready = if (existing) draft == initial else draft.title.isBlank() && draft.note.isBlank()
    if (!ready) TogetherHint("Save these changes before choosing a photo. You can add it by editing the saved memory.")
    else TogetherHint("Pick the photo first, then add your details after returning to Messenger.")
    OutlinedButton(enabled = ready, onClick = {
        failed = !route(if (existing) initial.id else null, draft.time)
    }) { Text(if (draft.photo.isEmpty()) "Choose a photo" else "Change photo") }
    if (draft.photo.isNotEmpty())
        TextButton(onClick = { change("") }) { Text("Remove photo") }
    if (failed) TogetherHint("Android could not open the photo picker.")
}
