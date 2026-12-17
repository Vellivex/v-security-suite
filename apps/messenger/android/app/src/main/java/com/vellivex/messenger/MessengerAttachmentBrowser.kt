package com.vellivex.messenger

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun attachmentRoots(context: Context): List<Uri> = context.contentResolver.persistedUriPermissions
    .filter { it.isReadPermission && !it.isWritePermission && DocumentsContract.isTreeUri(it.uri) }.map { it.uri }

internal fun forgetAttachmentRoot(context: Context, root: Uri): Boolean = try {
    context.contentResolver.releasePersistableUriPermission(root, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    true
} catch (_: SecurityException) { root !in attachmentRoots(context) }

private data class AttachmentNode(val root: Uri, val id: String, val name: String, val folder: Boolean) {
    val uri: Uri get() = DocumentsContract.buildDocumentUriUsingTree(root, id)
}

private fun listAttachmentNodes(context: Context, parent: AttachmentNode?, pick: MessengerPick): List<AttachmentNode> {
    val resolver = context.contentResolver
    if (parent == null) return attachmentRoots(context).map { root ->
        val id = DocumentsContract.getTreeDocumentId(root)
        val doc = DocumentsContract.buildDocumentUriUsingTree(root, id)
        val label = try {
            resolver.query(doc, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: RuntimeException) { null }
        AttachmentNode(root, id, safeMediaName(label ?: id.substringAfterLast(':')), true)
    }.sortedBy { it.name.lowercase() }
    val uri = DocumentsContract.buildChildDocumentsUriUsingTree(parent.root, parent.id)
    val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    val result = mutableListOf<AttachmentNode>()
    checkNotNull(resolver.query(uri, columns, null, null, null)).use { cursor ->
        while (cursor.moveToNext()) {
            val id = cursor.getString(0) ?: continue
            val name = safeMediaName(cursor.getString(1).orEmpty())
            val mime = cursor.getString(2).orEmpty()
            val folder = mime == Document.MIME_TYPE_DIR
            val matches = when (pick) {
                MessengerPick.Gif -> mime == "image/gif"
                MessengerPick.Photo -> mime.startsWith("image/")
                MessengerPick.Video -> mime.startsWith("video/")
                MessengerPick.File -> true
            }
            if (id != parent.id && (folder || matches)) result += AttachmentNode(parent.root, id, name, folder)
        }
    }
    return result.distinctBy { it.id }.sortedWith(compareByDescending<AttachmentNode> { it.folder }.thenBy { it.name.lowercase() })
}

@Composable
internal fun MessengerAttachmentBrowser(pick: MessengerPick, select: (Uri) -> Unit, addFolder: () -> Unit,
    androidPicker: () -> Unit, close: () -> Unit, requestPermission: () -> Unit,
    startInFolders: Boolean = false, permissionDenied: Boolean = false) {
    val context = LocalContext.current
    var folders by remember(pick) { mutableStateOf(startInFolders || pick == MessengerPick.File) }
    var path by remember(pick) { mutableStateOf(emptyList<AttachmentNode>()) }
    var revision by remember { mutableIntStateOf(0) }
    var nodes by remember { mutableStateOf<List<AttachmentNode>?>(null) }
    var error by remember { mutableStateOf(false) }
    fun back() { if (folders && path.isNotEmpty()) path = path.dropLast(1) else close() }
    BackHandler { back() }
    LaunchedEffect(folders, path, revision) {
        if (!folders) return@LaunchedEffect
        nodes = null
        error = false
        try { nodes = withContext(Dispatchers.IO) { listAttachmentNodes(context, path.lastOrNull(), pick) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
    }
    Column(Modifier.fillMaxSize().testTag("attachment_picker").padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(when (pick) {
            MessengerPick.File -> "Choose a file"
            MessengerPick.Photo -> "Choose a photo"
            MessengerPick.Video -> "Choose a video"
            MessengerPick.Gif -> "Choose a GIF"
        }, style = MaterialTheme.typography.titleLarge)
        if (pick != MessengerPick.File) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!folders, { folders = false }, label = { Text("Gallery") })
            FilterChip(folders, { folders = true }, label = { Text("Folders") })
        }
        if (folders) {
            if (path.isNotEmpty()) Text(path.joinToString(" / ") { it.name })
            when {
                error -> { Text("Couldn’t open this folder."); TextButton(onClick = { revision++ }) { Text("Try again") } }
                nodes == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                nodes?.isEmpty() == true -> Text(if (path.isEmpty())
                    "Add a folder once to choose its files inside Messenger. Android may ask you to unlock Messenger after granting access."
                    else "This folder has no matching files.")
            }
            LazyColumn(Modifier.weight(1f)) {
                items(nodes.orEmpty(), key = { it.uri.toString() }) { entry ->
                    Row(Modifier.fillMaxWidth()) {
                        TextButton(modifier = Modifier.weight(1f), onClick = {
                            if (entry.folder) {
                                if (path.none { it.id == entry.id && it.root == entry.root }) path = path + entry
                            } else select(entry.uri)
                        }) { Text(entry.name) }
                        if (path.isEmpty()) TextButton(onClick = {
                            if (!forgetAttachmentRoot(context, entry.root)) error = true
                            revision++
                        }) { Text("Forget") }
                    }
                }
            }
            if (path.isEmpty()) OutlinedButton(onClick = addFolder) { Text("Add a folder") }
        } else Column(Modifier.weight(1f).fillMaxWidth()) { MessengerAttachmentGallery(pick, select, requestPermission, permissionDenied) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = ::back) { Text(if (path.isNotEmpty() && folders) "Back" else "Cancel") }
            TextButton(onClick = androidPicker) { Text("Android file picker") }
        }
    }
}
