package com.vellivex.messenger

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PAGE_SIZE = 18
private val previewDispatcher = Dispatchers.IO.limitedParallelism(3)
private enum class GalleryAccess { None, Selected, Full }
private data class GalleryItem(val id: Long, val uri: Uri, val name: String)
private data class GalleryPage(val entries: List<GalleryItem>, val more: Boolean)

internal fun galleryPermissions(video: Boolean): Array<String> {
    if (Build.VERSION.SDK_INT < 33) return arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    val type = if (video) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_MEDIA_IMAGES
    return if (Build.VERSION.SDK_INT >= 34) arrayOf(type, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        else arrayOf(type)
}

private fun galleryAccess(context: Context, permissions: Array<String>): GalleryAccess {
    fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    return when {
        granted(permissions.first()) -> GalleryAccess.Full
        permissions.size > 1 && granted(permissions[1]) -> GalleryAccess.Selected
        else -> GalleryAccess.None
    }
}

private fun galleryPage(context: Context, pick: MessengerPick, before: Long?): GalleryPage {
    val video = pick == MessengerPick.Video
    val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
    val where = mutableListOf<String>()
    val args = mutableListOf<String>()
    if (before != null) {
        where += "${MediaStore.MediaColumns._ID} < ?"
        args += before.toString()
    }
    if (pick == MessengerPick.Gif) {
        where += "${MediaStore.MediaColumns.MIME_TYPE} = ?"
        args += "image/gif"
    }
    val query = Bundle().apply {
        putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.MediaColumns._ID))
        putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
        putInt(ContentResolver.QUERY_ARG_LIMIT, PAGE_SIZE + 1)
        if (where.isNotEmpty()) {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, where.joinToString(" AND "))
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args.toTypedArray())
        }
    }
    val entries = mutableListOf<GalleryItem>()
    return checkNotNull(context.contentResolver.query(collection, columns, query, null)).use { cursor ->
        while (entries.size < PAGE_SIZE && cursor.moveToNext()) {
            val id = cursor.getLong(0)
            entries += GalleryItem(id, ContentUris.withAppendedId(collection, id),
                safeMediaName(cursor.getString(1) ?: pick.label))
        }
        GalleryPage(entries, cursor.moveToNext())
    }
}

@Suppress("DEPRECATION")
private fun thumbnail(context: Context, item: GalleryItem, video: Boolean, signal: CancellationSignal): Bitmap? =
    if (Build.VERSION.SDK_INT >= 29) context.contentResolver.loadThumbnail(item.uri, Size(180, 180), signal)
    else if (video) MediaStore.Video.Thumbnails.getThumbnail(context.contentResolver, item.id, MediaStore.Video.Thumbnails.MICRO_KIND, null)
    else MediaStore.Images.Thumbnails.getThumbnail(context.contentResolver, item.id, MediaStore.Images.Thumbnails.MICRO_KIND, null)

// Each page has at most 18 small previews. Keep them in the picker's composition
// so removing a page never tears down a separate lazy subcomposition per tile.
@Composable
private fun GalleryGrid(entries: List<GalleryItem>, pick: MessengerPick, select: (Uri) -> Unit) {
    Layout(
        modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
        content = {
            for (item in entries) key(item.uri) { GalleryTile(item, pick, select) }
        }
    ) { tiles, constraints ->
        val gap = 6.dp.roundToPx()
        val minimum = 84.dp.roundToPx()
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else maxOf(minimum, constraints.minWidth)
        val columns = ((width + gap) / (minimum + gap)).coerceAtLeast(1)
        val available = width - gap * (columns - 1)
        val cell = available / columns
        val extra = available % columns
        val children = tiles.mapIndexed { index, tile ->
            tile.measure(Constraints.fixedWidth(cell + if (index % columns < extra) 1 else 0))
        }
        val rowHeight = children.maxOfOrNull { it.height } ?: 0
        val rows = (children.size + columns - 1) / columns
        val height = (rows * (rowHeight + gap) - gap).coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(width, height) {
            children.forEachIndexed { index, child ->
                val column = index % columns
                child.placeRelative(column * (cell + gap) + minOf(column, extra), (index / columns) * (rowHeight + gap))
            }
        }
    }
}

@Composable
private fun GalleryTile(item: GalleryItem, pick: MessengerPick, select: (Uri) -> Unit) {
    val context = LocalContext.current
    val signal = remember(item.uri) { CancellationSignal() }
    DisposableEffect(signal) { onDispose { signal.cancel() } }
    val preview by produceState<Bitmap?>(null, signal) {
        value = withContext(previewDispatcher) {
            try { thumbnail(context, item, pick == MessengerPick.Video, signal) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }
    val bitmap = preview
    Column(Modifier.clickable(role = Role.Button) { select(item.uri) }
        .testTag(if (bitmap == null) "gallery_tile" else "gallery_thumbnail").padding(3.dp)) {
        Box(Modifier.fillMaxWidth().height(70.dp), contentAlignment = Alignment.Center) {
            if (bitmap != null) Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(pick.label, style = MaterialTheme.typography.labelSmall)
        }
        Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
internal fun MessengerAttachmentGallery(pick: MessengerPick, select: (Uri) -> Unit, requestPermission: () -> Unit,
    permissionDenied: Boolean = false) {
    if (pick == MessengerPick.File) return
    val context = LocalContext.current
    val video = pick == MessengerPick.Video
    val permissions = remember(video) { galleryPermissions(video) }
    var access by remember(pick) { mutableStateOf(galleryAccess(context, permissions)) }
    var revision by remember(pick) { mutableIntStateOf(0) }
    var started by remember(pick) { mutableStateOf(false) }
    val positions = remember(pick, revision) { mutableStateListOf<Long>() }
    val before = positions.lastOrNull()
    LifecycleResumeEffect(pick) {
        started = true
        access = galleryAccess(context, permissions)
        revision++
        onPauseOrDispose { started = false }
    }
    if (!started) return
    val mediaName = if (video) "videos" else "photos"
    if (access != GalleryAccess.Full) {
        if (access == GalleryAccess.None) {
            Text(if (permissionDenied) "To see your $mediaName here, allow access in Android’s permissions for Messenger."
                else "Allow Messenger to show your $mediaName here.")
        }
        TextButton(onClick = requestPermission) {
            Text(if (access == GalleryAccess.Selected) "Choose more $mediaName" else "Allow access to $mediaName")
        }
    }
    if (access == GalleryAccess.None) return

    key(pick, revision, before) {
        var page by remember { mutableStateOf<GalleryPage?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            try { page = withContext(Dispatchers.IO) { galleryPage(context, pick, before) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
        val current = page
        if (failed) {
            Text("Android could not read this gallery.")
            TextButton(onClick = { access = galleryAccess(context, permissions); revision++ }) { Text("Try again") }
        } else if (current == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            if (current.entries.isEmpty()) Text(when (pick) {
                MessengerPick.Gif -> "No GIFs are available in this selection."
                MessengerPick.Video -> "No videos are available in this selection."
                else -> "No photos are available in this selection."
            })
            else GalleryGrid(current.entries, pick, select)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (positions.isNotEmpty()) TextButton(onClick = { positions.removeAt(positions.lastIndex) }) { Text("Previous") }
                if (current.more) TextButton(onClick = { positions.add(current.entries.last().id) }) { Text("More") }
            }
        }
    }
}
