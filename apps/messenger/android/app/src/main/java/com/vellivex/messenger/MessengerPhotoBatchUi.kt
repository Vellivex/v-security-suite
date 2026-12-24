package com.vellivex.messenger

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class BatchPhotoEdit(val index: Int, val photo: BatchPhoto) {
    // The batch owns this buffer. Cancelling leaves it intact. Applying an
    // edit replaces and wipes it, and closing Messenger clears the batch.
    val draft = MessengerMediaDraft("Photo.jpg", "image/jpeg", photo.jpeg)
}

@Composable
internal fun PhotoBatchReview(batch: PhotoBatch, online: Boolean, send: () -> Unit, close: () -> Unit,
    expiry: ChatExpiry? = null, setExpiry: ((ChatExpiry?) -> Unit)? = null, sharedDuration: ChatExpiry? = null) {
    val photos = batch.remaining
    if (photos.isEmpty()) return
    var requested by remember(batch) { mutableIntStateOf(0) }
    val index = requested.coerceIn(photos.indices)
    val incompatible = batch.viewOnce && expiry != null
    var confirm by remember(batch, expiry, batch.viewOnce) { mutableStateOf(false) }
    val photo = photos[index]
    var editing by remember(batch) { mutableStateOf<BatchPhotoEdit?>(null) }
    val edit = editing
    if (edit != null) {
        MessengerPhotoEditor(edit.draft,
            encode = { MessengerMediaDraft("Photo.jpg", "image/jpeg", encodeBatchPhoto(it)) },
            save = { output ->
                // A cancelled encoder can complete after Back or after a new selection.
                check(editing === edit && batch.applyEdit(edit.index, edit.photo, output.bytes))
                editing = null
            },
            close = { editing = null })
        return
    }
    val room = batch.selection.room
    val to = if (room.selfNotes) room.title else "${room.title} · ${room.peerId ?: "group"}"
    val count = if (photos.size == 1) "1 photo" else "${photos.size} photos"
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize().testTag("photo_batch_review").verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Photo ${index + 1} of ${photos.size}", style = MaterialTheme.typography.titleLarge)
        Text("To $to")
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            photos.forEachIndexed { position, item -> key(item) {
                val selected = position == index
                val image by produceState<ImageBitmap?>(null, item) {
                    value = withContext(Dispatchers.Default) {
                        val options = BitmapFactory.Options().apply { inSampleSize = 16 }
                        BitmapFactory.decodeByteArray(item.jpeg, 0, item.jpeg.size, options)?.asImageBitmap()
                    }
                }
                val tile = Modifier.size(56.dp).selectable(selected, role = Role.RadioButton, onClick = { requested = position })
                    .border(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                    .padding(4.dp)
                val thumbnail = image
                if (thumbnail == null) Text("${position + 1}", modifier = tile)
                else Image(thumbnail, "Photo ${position + 1}", modifier = tile, contentScale = ContentScale.Crop)
            } }
        }
        key(photo) {
            MessengerMediaPreview(attachmentMetadata("Photo.jpg", "image/jpeg", photo.jpeg.size.toLong(), false, null), photo.jpeg)
            TextButton(onClick = { editing = BatchPhotoEdit(index, photo) }) {
                Text("Edit photo ${index + 1}")
            }
            if (!batch.viewOnce) {
                var invalid by remember { mutableStateOf(false) }
                PrivateClipboardProvider {
                    OutlinedTextField(photo.caption, { invalid = !photo.updateCaption(it) },
                        modifier = Modifier.fillMaxWidth(), label = { Text("Caption for photo ${index + 1}") },
                        maxLines = 4, isError = invalid)
                }
                if (invalid) Text("Use up to 1,024 bytes without hidden text controls.")
            }
        }
        if (photos.size > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = index > 0, onClick = { batch.move(index, index - 1); requested = index - 1 }) { Text("Move left") }
            TextButton(onClick = { batch.discard(index); requested = minOf(index, batch.remaining.lastIndex) }) { Text("Remove") }
            TextButton(enabled = index < photos.lastIndex, onClick = { batch.move(index, index + 1); requested = index + 1 }) { Text("Move right") }
        }
        Text("Each photo sends as a separate still JPEG without the original filename or location tags.",
            style = MaterialTheme.typography.bodySmall)
        if (!batch.viewOnce && setExpiry != null) MediaTimerPicker(expiry, true, setExpiry, sharedDuration = sharedDuration)
        if (!room.selfNotes && (expiry == null || batch.viewOnce)) {
            val noCaptions = photos.all { it.caption.isEmpty() }
            Row(Modifier.fillMaxWidth().toggleable(batch.viewOnce, enabled = noCaptions, role = Role.Checkbox,
                onValueChange = { if (photos.all { item -> item.caption.isEmpty() }) batch.setOnce(it) }), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(batch.viewOnce, onCheckedChange = null, enabled = noCaptions)
                Text("View each photo once")
            }
            if (!noCaptions) Text("Remove all captions to use view once.", style = MaterialTheme.typography.bodySmall)
            if (incompatible) Text("A shared timer now applies. Clear View each photo once to review it, or discard these photos.")
            else if (batch.viewOnce) Text("Each recipient account can open each photo once within 30 days while online. Recipients can still capture a copy.",
                style = MaterialTheme.typography.bodySmall)
        }
        if (!online) Text("Connect and finish any current transfer before sending.")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = close) { Text("Discard") }
            Button(enabled = online && !incompatible, onClick = { confirm = true }) { Text("Send $count") }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("Send $count${if (batch.viewOnce) " for one viewing each" else ""}?") },
        text = { Text("To $to. " + (expiry?.let { "Each photo hides after ${it.label}. " } ?: "") +
            "Keep this chat open while sending. Closing it stops the remaining photos.") },
        confirmButton = { TextButton(enabled = online && !incompatible, onClick = { confirm = false; send() }) { Text("Send now") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Review") } })
}
