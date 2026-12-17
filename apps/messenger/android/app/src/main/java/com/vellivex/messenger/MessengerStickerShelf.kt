package com.vellivex.messenger

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import kotlin.math.cos
import kotlin.math.sin

internal data class Sticker(val pack: String, val label: String, val design: Int) {
    override fun toString() = "Sticker()"
}
internal val chatStickers = listOf(
    "Replies" to listOf("Got it", "On my way", "Yep!", "Nope", "All good", "Thanks", "Be right back", "Sounds good"),
    "Feelings" to listOf("Love this", "Hugs", "Wow!", "Miss you", "Oops", "Sorry", "So funny", "Thinking of you"),
    "Cheers" to listOf("Well done!", "You got this", "Amazing", "Good luck", "Happy birthday", "Proud of you", "Let's go!", "We did it")
).flatMapIndexed { i, (name, labels) -> labels.mapIndexed { j, label -> Sticker(name, label, 8 * i + j) } }

private val palette = intArrayOf(0xff71eecc.toInt(), 0xffffb358.toInt(), 0xff99c6ff.toInt(),
    0xffff95b5.toInt(), 0xffc7affe.toInt(), 0xffffdf61.toInt())

private fun drawBadge(sticker: Sticker, bitmap: Bitmap, turn: Double = 0.0) {
    val canvas = Canvas(bitmap)
    bitmap.eraseColor(Color.TRANSPARENT)
    val n = sticker.design
    val ink = 0xff142440.toInt()
    val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    canvas.scale(bitmap.width / 256f, bitmap.height / 256f)
    canvas.translate(0f, (sin(turn) * 7).toFloat())
    canvas.rotate((cos(turn) * 4).toFloat() * if (n % 2 == 0) 1f else -1f, 128f, 128f)
    val shape = Path()
    val lobes = 8 + n % 6
    for (i in 0..180) {
        val angle = Math.PI * 2 * i / 180
        val radius = 100 + 8 * cos(lobes * angle + turn)
        val x = 128f + (radius * cos(angle)).toFloat()
        val y = 128f + (radius * sin(angle)).toFloat()
        if (i == 0) shape.moveTo(x, y) else shape.lineTo(x, y)
    }
    shape.close()
    brush.style = Paint.Style.STROKE
    brush.strokeWidth = 14f
    brush.color = Color.WHITE
    canvas.drawPath(shape, brush)
    brush.style = Paint.Style.FILL
    brush.color = palette[n % palette.size]
    canvas.drawPath(shape, brush)
    brush.color = ink
    val blink = turn in 2.2..2.7
    for (x in listOf(94f, 162f)) {
        if (blink || (n % 3 == 0 && x > 100)) {
            brush.strokeWidth = 7f
            canvas.drawLine(x - 8f, 87f, x + 8f, 87f, brush)
        } else canvas.drawOval(x - 7f, 74f, x + 7f, 96f, brush)
    }
    brush.style = Paint.Style.STROKE
    brush.strokeWidth = 6f
    when (n) {
        3, 11, 12, 13 -> canvas.drawArc(109f, 113f, 147f, 136f, 195f, 150f, false, brush)
        10 -> canvas.drawCircle(128f, 118f, 11f, brush)
        else -> canvas.drawArc(99f, 81f, 157f, 128f, 21f, 138f, false, brush)
    }
    brush.style = Paint.Style.FILL
    brush.color = ink
    canvas.drawRoundRect(16f, 143f, 240f, 195f, 22f, 22f, brush)
    brush.color = Color.WHITE
    brush.typeface = Typeface.DEFAULT_BOLD
    brush.textSize = 29f
    brush.textSize = minOf(29f, 29f * 198f / brush.measureText(sticker.label))
    brush.textAlign = Paint.Align.CENTER
    canvas.drawText(sticker.label, 128f, 169f - (brush.descent() + brush.ascent()) / 2f, brush)
}

internal fun stickerDraft(sticker: Sticker, animated: Boolean): MessengerMediaDraft {
    val edge = if (animated) 192 else 512
    val bitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
    return try {
        if (animated) {
            val bytes = stickerGif(edge, 10) { frame, pixels ->
                drawBadge(sticker, bitmap, frame * Math.PI / 5)
                bitmap.getPixels(pixels, 0, edge, 0, 0, edge, edge)
            }
            MessengerMediaDraft("${if (sticker.pack == MY_STICKERS) "Sticker" else sticker.label}.gif", "image/gif", bytes)
        } else {
            drawBadge(sticker, bitmap)
            val bytes = ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
            MessengerMediaDraft("${if (sticker.pack == MY_STICKERS) "Sticker" else sticker.label}.png", "image/png", bytes)
        }
    } finally { bitmap.recycle() }
}

@Composable
private fun BadgePreview(sticker: Sticker, modifier: Modifier) {
    val preview = remember(sticker) {
        Bitmap.createBitmap(180, 180, Bitmap.Config.ARGB_8888).also { drawBadge(sticker, it) }.asImageBitmap()
    }
    Image(preview, sticker.label, modifier = modifier)
}

@Composable
private fun EditSticker(book: StickerBook, original: Sticker?, busy: Boolean, error: Boolean,
    save: (StickerBook) -> Unit, close: () -> Unit) {
    var label by remember(original) { mutableStateOf(original?.label.orEmpty()) }
    var design by remember(original) { mutableStateOf(original?.design ?: 0) }
    var removing by remember(original) { mutableStateOf(false) }
    val sticker = Sticker(MY_STICKERS, label.trim(), design)
    val allowed = validStickerText(sticker.label) && (sticker == original || sticker !in book.mine)
    AlertDialog(onDismissRequest = { if (!busy) close() },
        title = { Text(if (removing) "Remove sticker?" else if (original == null) "Create sticker" else "Edit sticker") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            BadgePreview(if (validStickerText(sticker.label)) sticker else sticker.copy(label = "Your text"),
                Modifier.fillMaxWidth(0.5f))
            if (!removing) {
                OutlinedTextField(label, { if (it.length <= 24) label = it }, label = { Text("Sticker text") },
                    singleLine = true, enabled = !busy, isError = label.isNotBlank() && !allowed)
                if (sticker != original && sticker in book.mine) Text("You already have this sticker.")
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(enabled = !busy, onClick = { design = (design + chatStickers.lastIndex) % chatStickers.size }) { Text("Previous") }
                    TextButton(enabled = !busy, onClick = { design = (design + 1) % chatStickers.size }) { Text("Next design") }
                }
                if (original != null) TextButton(enabled = !busy, onClick = { removing = true }) { Text("Remove from phone") }
                Text("Private to this phone until you send a copy. Signing out clears your sticker collection.")
            } else Text("Sent copies stay in chats.")
            if (error) Text("Unable to save. Reopen Stickers and try again.")
        } },
        confirmButton = { TextButton(enabled = !busy && (removing || allowed), onClick = {
            save(if (removing) book.remove(requireNotNull(original)) else book.save(original, sticker))
        }) { Text(if (removing) "Remove" else "Save sticker") } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cancel") } })
}

@Composable
internal fun MessengerStickerShelf(repo: MatrixRepository, owner: String, selected: (Sticker, Boolean) -> Unit, close: () -> Unit) {
    var book by remember(owner) { mutableStateOf<StickerBook?>(null) }
    var failed by remember(owner) { mutableStateOf(false) }
    var busy by remember(owner) { mutableStateOf(false) }
    var editing by remember(owner) { mutableStateOf(false) }
    var previous by remember(owner) { mutableStateOf<Sticker?>(null) }
    var pack by remember(owner) { mutableStateOf("All") }
    var query by remember(owner) { mutableStateOf("") }
    var animated by remember(owner) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(owner, repo) {
        book = repo.readStickers(owner)
        failed = book == null
    }
    val current = book ?: StickerBook()
    fun update(next: StickerBook) {
        if (busy || book == null) return
        busy = true
        scope.launch {
            try {
                failed = !repo.saveStickers(owner, current, next)
                if (!failed) {
                    book = next
                    if (editing) { query = ""; pack = MY_STICKERS; editing = false; previous = null }
                }
            } finally { busy = false }
        }
    }
    val choices = current.choices(pack, query)
    BackHandler(onBack = close)
    if (editing) EditSticker(current, previous, busy, failed, ::update) { editing = false; previous = null }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = close) { Text("Back") }
            Text("Animate as GIF", Modifier.weight(1f))
            Switch(checked = animated, onCheckedChange = { animated = it })
        }
        OutlinedTextField(query, { query = it.take(80) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("Search offline stickers") })
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(enabled = book != null && !busy && current.mine.size < MAX_USER_STICKERS,
                onClick = { previous = null; editing = true }) { Text("+ Create") }
            for (category in listOf("All", SAVED_STICKERS, MY_STICKERS) + chatStickers.map { it.pack }.distinct()) {
                TextButton(onClick = { pack = category }) { Text(if (category == pack) "✓ $category" else category) }
            }
        }
        if (failed) Text("Couldn’t access saved stickers. Reopen Stickers to try again.")
        if (choices.isEmpty()) Text(if (pack == SAVED_STICKERS) "Choose a star to add a favourite."
            else "No stickers found. Try another word or pack.")
        LazyVerticalGrid(columns = GridCells.Adaptive(110.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(choices, key = { if (it.pack == MY_STICKERS) chatStickers.size + current.mine.indexOf(it) else it.design }) { sticker ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    BadgePreview(sticker, Modifier.fillMaxWidth().clickable(enabled = !busy) { selected(sticker, animated) })
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        val starred = sticker in current.favourites
                        TextButton(enabled = !busy && book != null, onClick = { update(current.toggle(sticker)) },
                            modifier = Modifier.semantics { contentDescription = if (starred) "Unstar ${sticker.label}" else "Star ${sticker.label}" }) {
                            Text(if (starred) "★" else "☆")
                        }
                        if (sticker.pack == MY_STICKERS) TextButton(enabled = !busy, onClick = {
                            previous = sticker
                            editing = true
                        }) { Text("Edit") }
                    }
                }
            }
        }
    }
}
