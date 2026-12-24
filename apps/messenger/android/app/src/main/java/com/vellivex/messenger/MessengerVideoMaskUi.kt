// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

private fun videoMaskAccess(context: Context, owner: String): Boolean = try {
    val account = MessengerErasure(context)
    account.permitsSessionAccess() && account.hardenedUntil(owner) != null
} catch (_: Exception) { false }

@Composable
internal fun VideoMaskButton(owner: String, enabled: Boolean, edit: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val active by produceState(false, owner) { value = withContext(Dispatchers.IO) { videoMaskAccess(context, owner) } }
    OutlinedButton(enabled = enabled && active, onClick = edit) { Text("Blur or cover part of the video") }
    if (!active) Text("Video masks require Hardened access.", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun MaskImage(image: Bitmap, cover: Boolean, enabled: Boolean, add: (VideoMask) -> Unit) {
    var start by remember(image, cover) { mutableStateOf(Offset.Zero) }
    var end by remember(image, cover) { mutableStateOf(Offset.Zero) }
    Box(Modifier.aspectRatio(image.width.toFloat() / image.height).testTag("video_mask_picture")
        .pointerInput(image, cover, enabled) {
            if (enabled) detectDragGestures(
                onDragStart = { start = it; end = it },
                onDragCancel = { end = start },
                onDragEnd = {
                    val sx = image.width.toFloat() / size.width
                    val sy = image.height.toFloat() / size.height
                    val box = changeArea(if (cover) PhotoTool.Cover else PhotoTool.Blur, image.width, image.height,
                        start.x * sx, start.y * sy, end.x * sx, end.y * sy)
                    end = start
                    if (box != null) add(VideoMask(box.left.toDouble() / image.width, box.top.toDouble() / image.height,
                        box.right.toDouble() / image.width, box.bottom.toDouble() / image.height, cover))
                },
                onDrag = { change, _ -> change.consume(); end = change.position },
            )
        }) {
        Image(image.asImageBitmap(), "Video frame to edit", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        Canvas(Modifier.fillMaxSize()) {
            if (start != end) {
                val origin = Offset(minOf(start.x, end.x), minOf(start.y, end.y))
                val area = Size(abs(start.x - end.x), abs(start.y - end.y))
                drawRect(Color.Black, origin, area, style = Stroke(4.dp.toPx()))
                drawRect(Color.White, origin, area, style = Stroke(2.dp.toPx()))
            }
        }
    }
}

// This editor owns no send action. It can hand back only a freshly rendered
// copy of the exact approved clip. Discarding or changing chats clears both.
@Composable
internal fun MessengerVideoMaskEditor(owner: String, approval: ApprovedVideo, discard: () -> Unit,
    replace: (ApprovedVideo) -> Boolean) = key(owner, approval) {
    val source = approval.draft
    val context = LocalContext.current.applicationContext
    val accept by rememberUpdatedState(replace)
    var info by remember { mutableStateOf<ClipInfo?>(null) }
    var cover by remember { mutableStateOf(false) }
    var following by remember { mutableStateOf(false) }
    var regions by remember { mutableStateOf<List<VideoMask>>(emptyList()) }
    var thumb by remember { mutableFloatStateOf(0f) }
    var position by remember { mutableFloatStateOf(0f) }
    var exporting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val progress = remember { MutableStateFlow(0) }
    val percent by progress.collectAsState()
    val clip = info
    val hasTrack = regions.any { it.movement == MaskMovement.Follow }
    val trackLimit = regions.count { it.movement == MaskMovement.Follow } >= MAX_FOLLOW_AREAS
    val hasFaces = regions.any { it.movement == MaskMovement.Faces }
    val time = ((clip?.durationUs ?: 0L) * position.toDouble()).toLong()
    var picture by remember(clip, regions, time) { mutableStateOf<Bitmap?>(null) }
    val visible = picture
    DisposableEffect(visible) {
        onDispose { if (visible?.isMutable == true) visible.eraseColor(android.graphics.Color.BLACK) }
    }
    LaunchedEffect(source) {
        try {
            info = withContext(Dispatchers.IO) {
                check(videoMaskAccess(context, owner))
                inspectMaskVideo(source)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "Check Hardened access and use a standard-colour video up to 5 minutes with AAC or no sound." }
    }
    LaunchedEffect(clip, time, regions) {
        if (clip == null) return@LaunchedEffect
        var frame: Bitmap? = null
        try {
            error = null
            withContext(Dispatchers.IO) {
                check(videoMaskAccess(context, owner))
                frame = maskVideoFrame(source, clip, regions, time)
            }
            picture = frame
            frame = null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "Couldn’t preview this frame. Move the slider or discard this video." }
        finally { frame?.recycle() }
    }
    LaunchedEffect(exporting) {
        if (!exporting || clip == null) return@LaunchedEffect
        var edited: MessengerMediaDraft? = null
        try {
            error = null
            progress.value = 0
            withContext(Dispatchers.IO) {
                check(videoMaskAccess(context, owner))
                edited = redactVideo(context, source, clip, regions) { progress.value = it }
                check(videoMaskAccess(context, owner))
            }
            ensureActive()
            check(accept(ApprovedVideo(checkNotNull(edited), approval.effect)))
            edited = null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "Couldn’t prepare a masked copy. Nothing was sent. Check Hardened access or try a shorter video." }
        finally { edited?.bytes?.fill(0); exporting = false }
    }
    BackHandler(onBack = discard)
    Column(Modifier.fillMaxSize().padding(14.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Hide details in a video", style = MaterialTheme.typography.titleLarge)
        Text("Drag over an area for a fixed mask, choose Follow to track it from the first frame, or detect faces in every frame.")
        Box(Modifier.fillMaxWidth().heightIn(min = 128.dp, max = 320.dp), contentAlignment = Alignment.Center) {
            if (visible != null) key(following) { MaskImage(visible, cover, !exporting && thumb == position &&
                regions.size < MAX_VIDEO_MASKS && (!following || !trackLimit)) { box ->
                regions = regions + if (following)
                    VideoMask(box.left,box.top,box.right,box.bottom,box.cover,MaskMovement.Follow)
                else box
            } }
            else if (error == null) CircularProgressIndicator()
        }
        if (clip != null) {
            val seconds = (thumb * clip.durationUs / 1_000_000).toInt()
            Text("Check frame at ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}  ·  ${regions.size} of $MAX_VIDEO_MASKS areas")
            Slider(value = thumb, onValueChange = { thumb = it }, enabled = !exporting && !hasTrack && !following,
                onValueChangeFinished = { position = thumb })
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(!cover, { cover = false }, { Text("Blur") }, enabled = !exporting)
                FilterChip(cover, { cover = true }, { Text("Cover") }, enabled = !exporting)
                TextButton(enabled = !exporting && regions.isNotEmpty(), onClick = { regions = regions.dropLast(1) }) { Text("Undo") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(following, onCheckedChange = { selected ->
                    following = selected
                    if (selected) { thumb = 0f; position = 0f }
                }, enabled = !exporting && (following || !trackLimit))
                Text("Follow the next area from the first frame")
            }
            OutlinedButton(onClick = {
                regions = regions + VideoMask(0.0,0.0,1.0,1.0,cover,MaskMovement.Faces)
            }, enabled = !exporting && !hasFaces && regions.size < MAX_VIDEO_MASKS) {
                Text(if (hasFaces) "Following detected faces" else if (cover) "Cover faces automatically" else "Blur faces automatically")
            }
            if (following || hasTrack) {
                Text("Select up to three distinct, detailed objects. A lost selection covers the rest of the clip. Review the finished video before sending.", style = MaterialTheme.typography.bodySmall)
            }
            if (hasFaces || following || hasTrack) {
                Text("Tracking can miss faces or follow the wrong object. Uncertain frames are covered. Use full cover for sensitive scenes.", style = MaterialTheme.typography.bodySmall)
            } else Text("Use Cover for sensitive details. Blur can leave clues. Sound stays as reviewed.", style = MaterialTheme.typography.bodySmall)
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (exporting) {
            Text(if (percent >= 100) "Fitting a smaller copy…" else "Applying masks…")
            LinearProgressIndicator(progress = { (percent % 100) / 100f }, modifier = Modifier.fillMaxWidth())
        } else Button(enabled = visible != null && thumb == position && regions.isNotEmpty(),
            onClick = { exporting = true }) { Text("Apply and review video") }
        TextButton(onClick = discard) { Text("Discard video") }
    }
}
