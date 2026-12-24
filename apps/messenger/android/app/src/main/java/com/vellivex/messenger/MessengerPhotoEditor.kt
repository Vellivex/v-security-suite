package com.vellivex.messenger

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.media.ExifInterface
import android.media.FaceDetector
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class PhotoTool { Blur, Cover, Crop, Rotate, Draw }
internal enum class PhotoInk(val argb: Int) {
    Red(0xffef3340.toInt()), Blue(0xff006cef.toInt()), White(0xffffffff.toInt()), Black(0xff000000.toInt()),
}
internal data class PhotoChange(val tool: PhotoTool, val left: Int, val top: Int, val right: Int, val bottom: Int,
    val points: List<Offset> = emptyList(), val ink: PhotoInk = PhotoInk.Red)

private const val MAX_STROKE_POINTS = 512

// The live overlay and the JPEG use the same image-space points. Long gestures
// shed intermediate samples but retain the beginning and the current endpoint.
internal fun extendPhotoStroke(points: List<Offset>, point: Offset): List<Offset> {
    if (!point.x.isFinite() || !point.y.isFinite() || points.lastOrNull() == point) return points
    val retained = if (points.size < MAX_STROKE_POINTS) points
        else points.filterIndexed { index, _ -> index % 2 == 0 || index == points.lastIndex }
    return retained + point
}

internal fun photoStroke(width: Int, height: Int, points: List<Offset>, ink: PhotoInk): PhotoChange? {
    if (width <= 0 || height <= 0 || points.size !in 2..MAX_STROKE_POINTS ||
        points.any { !it.x.isFinite() || !it.y.isFinite() }) return null
    val path = points.map { Offset(it.x.coerceIn(0f, width.toFloat()), it.y.coerceIn(0f, height.toFloat())) }
    if (path.all { it == path.first() }) return null
    return PhotoChange(PhotoTool.Draw, 0, 0, width, height, path, ink)
}

private fun penWidth(width: Int, height: Int) = max(2f, min(width, height) / 85f)

internal fun changeArea(tool: PhotoTool, width: Int, height: Int, x0: Float, y0: Float, x1: Float, y1: Float): PhotoChange? {
    if (tool == PhotoTool.Draw || tool == PhotoTool.Rotate) return null
    if (width <= 0 || height <= 0 || !listOf(x0, y0, x1, y1).all { it.isFinite() }) return null
    val l = min(x0, x1).toInt().coerceIn(0, width)
    val t = min(y0, y1).toInt().coerceIn(0, height)
    val r = ceil(max(x0, x1)).toInt().coerceIn(0, width)
    val b = ceil(max(y0, y1)).toInt().coerceIn(0, height)
    return if (r - l < 4 || b - t < 4) null else PhotoChange(tool, l, t, r, b)
}

internal fun editorBitmap(bytes: ByteArray): Bitmap {
    val meta = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, meta)
    require(meta.outWidth in 1..16384 && meta.outHeight in 1..16384 &&
        meta.outWidth.toLong() * meta.outHeight <= 64_000_000L)
    val sample = BitmapFactory.Options().apply {
        inSampleSize = 1
        inPreferredConfig = Bitmap.Config.ARGB_8888
        while (max(meta.outWidth, meta.outHeight) / inSampleSize > 1920) inSampleSize *= 2
    }
    val raw = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sample))
    val orientation = try {
        bytes.inputStream().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
    } catch (_: Exception) { 1 }
    if (orientation !in 2..8) return raw
    val rotate = Matrix().apply {
        when (orientation) {
            2 -> setScale(-1f, 1f)
            3 -> setRotate(180f)
            4 -> setScale(1f, -1f)
            5 -> { setRotate(90f); postScale(-1f, 1f) }
            6 -> setRotate(90f)
            7 -> { setRotate(-90f); postScale(-1f, 1f) }
            8 -> setRotate(-90f)
        }
    }
    return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, rotate, false).also {
        if (it !== raw) raw.recycle()
    }
}

/** Renders a flattened image, so a recipient cannot remove the masks or undo a crop. */
internal fun renderPhoto(original: Bitmap, changes: List<PhotoChange>): Bitmap {
    var bitmap = requireNotNull(original.copy(Bitmap.Config.ARGB_8888, true))
    for (change in changes) {
        val area = Rect(change.left, change.top, change.right, change.bottom)
        val canvas = Canvas(bitmap)
        when (change.tool) {
            PhotoTool.Draw -> {
                require(change.points.size in 2..MAX_STROKE_POINTS)
                val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = change.ink.argb
                    style = Paint.Style.STROKE
                    strokeWidth = penWidth(bitmap.width, bitmap.height)
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val path = android.graphics.Path()
                change.points.forEachIndexed { i, point ->
                    if (i == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
                }
                canvas.drawPath(path, pen)
            }
            PhotoTool.Cover -> canvas.drawRect(area, Paint().apply { color = android.graphics.Color.BLACK })
            PhotoTool.Blur -> {
                // Two-stage resampling softens only the selected pixels. Use Cover for sensitive details.
                val tiny = Bitmap.createBitmap((area.width() / 30).coerceIn(1, 12),
                    (area.height() / 30).coerceIn(1, 12), Bitmap.Config.ARGB_8888)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                val bounds = Rect(0, 0, tiny.width, tiny.height)
                Canvas(tiny).drawBitmap(bitmap, area, bounds, paint)
                canvas.drawRect(area, Paint().apply { color = android.graphics.Color.BLACK })
                canvas.drawBitmap(tiny, bounds, area, paint)
                tiny.recycle()
            }
            PhotoTool.Crop, PhotoTool.Rotate -> {
                val old = bitmap
                bitmap = if (change.tool == PhotoTool.Crop) Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888)
                    .also { Canvas(it).drawBitmap(old, area, Rect(0, 0, it.width, it.height), null) }
                else Bitmap.createBitmap(old.height, old.width, Bitmap.Config.ARGB_8888).also {
                    val target = Canvas(it)
                    target.translate(old.height.toFloat(), 0f)
                    target.rotate(90f)
                    target.drawBitmap(old, 0f, 0f, null)
                }
                old.recycle()
            }
        }
    }
    return bitmap
}

private fun faceMasks(photo: Bitmap): List<PhotoChange> {
    if (photo.width < 8 || photo.height < 8) return emptyList()
    val width = (min(photo.width, 640) / 2) * 2
    val height = (photo.height.toLong() * width / photo.width).toInt().coerceAtLeast(2)
    val source = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
    try {
        Canvas(source).drawBitmap(photo, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
        val found = arrayOfNulls<FaceDetector.Face>(12)
        val count = FaceDetector(width, height, found.size).findFaces(source, found)
        val scale = photo.width.toFloat() / width
        return found.take(count).filterNotNull().mapNotNull { face ->
            val eyes = PointF().also { face.getMidPoint(it) }
            val span = face.eyesDistance() * scale
            changeArea(PhotoTool.Blur, photo.width, photo.height,
                eyes.x * scale - span * 1.5f, eyes.y * scale - span * 1.65f,
                eyes.x * scale + span * 1.5f, eyes.y * scale + span * 2.1f)
        }
    } finally { source.recycle() }
}

internal fun flattenedPhoto(image: Bitmap): MessengerMediaDraft {
    val bytes = ByteArrayOutputStream().use {
        check(image.compress(Bitmap.CompressFormat.JPEG, 92, it))
        it.toByteArray()
    }
    require(bytes.size in 1..MAX_ATTACHMENT_BYTES)
    return MessengerMediaDraft("Edited photo.jpg", "image/jpeg", bytes)
}

@Composable
internal fun MessengerPhotoEditor(draft: MessengerMediaDraft, save: (MessengerMediaDraft) -> Unit,
    close: () -> Unit, encode: (Bitmap) -> MessengerMediaDraft = ::flattenedPhoto) {
    var source by remember(draft) { mutableStateOf<Bitmap?>(null) }
    var preview by remember(draft) { mutableStateOf<Bitmap?>(null) }
    var changes by remember(draft) { mutableStateOf<List<PhotoChange>>(emptyList()) }
    var tool by remember { mutableStateOf(PhotoTool.Blur) }
    var ink by remember { mutableStateOf(PhotoInk.Red) }
    var working by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun update(next: List<PhotoChange>) {
        val original = source ?: return
        if (working) return
        if (next.size > 40) { notice = "Save this edit before adding more changes."; return }
        working = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.Default) { renderPhoto(original, next) }
                changes = next
                preview = result
                notice = null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { notice = "Could not apply the edit." }
            finally { working = false }
        }
    }
    LaunchedEffect(draft) {
        try {
            val result = withContext(Dispatchers.Default) { editorBitmap(draft.bytes) }
            source = result
            preview = result
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { notice = "This image could not be edited." }
        finally { working = false }
    }
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Drag over a face or any area to ${tool.name.lowercase()}. Check every face. Use Cover to hide sensitive details.")
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            preview?.let { image ->
                var start by remember(image, tool) { mutableStateOf(Offset.Zero) }
                var end by remember(image, tool) { mutableStateOf(Offset.Zero) }
                var line by remember(image, tool, ink) { mutableStateOf<List<Offset>>(emptyList()) }
                Box(Modifier.aspectRatio(image.width.toFloat() / image.height).pointerInput(image, tool, ink, working) {
                    fun imagePoint(p: Offset) = Offset(
                        (p.x * image.width / size.width).coerceIn(0f, image.width.toFloat()),
                        (p.y * image.height / size.height).coerceIn(0f, image.height.toFloat()))
                    if (!working) detectDragGestures(
                        onDragStart = {
                            start = it
                            end = it
                            if (tool == PhotoTool.Draw) line = listOf(imagePoint(it))
                        },
                        onDragCancel = { end = start; line = emptyList() },
                        onDragEnd = {
                            val x = image.width.toFloat() / size.width
                            val y = image.height.toFloat() / size.height
                            val region = if (tool == PhotoTool.Draw) photoStroke(image.width, image.height, line, ink)
                                else changeArea(tool, image.width, image.height, start.x * x, start.y * y, end.x * x, end.y * y)
                            line = emptyList()
                            end = start
                            if (region != null) update(changes + region)
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            end = change.position
                            if (tool == PhotoTool.Draw) line = extendPhotoStroke(line, imagePoint(end))
                        },
                    )
                }) {
                    Image(image.asImageBitmap(), "Photo to edit", Modifier.fillMaxSize())
                    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                        if (tool == PhotoTool.Draw) {
                            val sx = size.width / image.width
                            val sy = size.height / image.height
                            val width = penWidth(image.width, image.height) * min(sx, sy)
                            fun scaled(p: Offset) = Offset(p.x * sx, p.y * sy)
                            for (i in 1 until line.size) drawLine(Color(ink.argb), scaled(line[i - 1]),
                                scaled(line[i]), strokeWidth = width, cap = StrokeCap.Round)
                        } else if (end != start) drawRect(Color.White, Offset(min(start.x, end.x), min(start.y, end.y)),
                            Size(kotlin.math.abs(end.x - start.x), kotlin.math.abs(end.y - start.y)), style = Stroke(3.dp.toPx()))
                    }
                }
            }
        }
        if (working) Text("Preparing image…") else notice?.let { Text(it) }
        if (tool == PhotoTool.Draw) Row(Modifier.horizontalScroll(rememberScrollState())) {
            for (colour in PhotoInk.entries) {
                TextButton(enabled = !working, onClick = { ink = colour }) {
                    Text(if (ink == colour) "✓ ${colour.name}" else colour.name)
                }
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            for (choice in listOf(PhotoTool.Blur, PhotoTool.Cover, PhotoTool.Crop, PhotoTool.Draw)) {
                TextButton(enabled = !working, onClick = { tool = choice }) {
                    Text(if (tool == choice) "✓ ${choice.name}" else choice.name)
                }
            }
            TextButton(enabled = !working && preview != null, onClick = {
                update(changes + PhotoChange(PhotoTool.Rotate, 0, 0, 0, 0))
            }) { Text("Rotate") }
            TextButton(enabled = !working && preview != null, onClick = {
                val image = preview ?: return@TextButton
                working = true
                scope.launch {
                    val masks = try { withContext(Dispatchers.Default) { faceMasks(image) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { emptyList() }
                    working = false
                    if (masks.isEmpty()) notice = "No faces detected. Drag over faces to blur them."
                    else update(changes + masks)
                }
            }) { Text("Blur faces") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = close) { Text("Cancel") }
            TextButton(enabled = !working && changes.isNotEmpty(), onClick = { update(changes.dropLast(1)) }) { Text("Undo") }
            Button(enabled = !working && preview != null && changes.isNotEmpty(), onClick = {
                val result = preview ?: return@Button
                working = true
                scope.launch {
                    var encoded: MessengerMediaDraft? = null
                    try {
                        withContext(Dispatchers.Default) { encoded = encode(result) }
                        save(requireNotNull(encoded))
                        encoded = null
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { notice = "The image could not be saved. Try cropping it first." }
                    finally { encoded?.bytes?.fill(0); working = false }
                }
            }) { Text("Apply edits") }
        }
    }
}
