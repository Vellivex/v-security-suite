package com.vellivex.messenger

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.AnimationDrawable
import android.graphics.drawable.BitmapDrawable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class Sticker(val pack: String, val label: String, val design: Int) {
    override fun toString() = "Sticker()"
}
internal val chatStickers = listOf(
    "Replies" to listOf("Got it", "On my way", "Yep!", "Nope", "All good", "Thanks", "Be right back", "Sounds good"),
    "Feelings" to listOf("Love this", "Hugs", "Wow!", "Miss you", "Oops", "Sorry", "So funny", "Thinking of you"),
    "Cheers" to listOf("Well done!", "You got this", "Amazing", "Good luck", "Happy birthday", "Proud of you", "Let's go!", "We did it")
).flatMapIndexed { i, (name, labels) -> labels.mapIndexed { j, label -> Sticker(name, label, 8 * i + j) } }

private val palette = intArrayOf(0xffa5e5ed.toInt(), 0xffffb358.toInt(), 0xff99c6ff.toInt(),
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

private val stickerFrames = Dispatchers.Default.limitedParallelism(2)

@Composable
private fun BadgePreview(sticker: Sticker, modifier: Modifier, animated: Boolean = false, speak: Boolean = true) {
    val bounds = modifier.aspectRatio(1f)
    val play = animated && ValueAnimator.areAnimatorsEnabled()
    val resources = LocalContext.current.resources
    // Paint the same ten positions as the exported GIF. Only visible tiles can
    // own a frame set. No private sticker text is written to an animation file.
    val motion by produceState<AnimationDrawable?>(null, sticker, play) {
        value = if (!play) null else withContext(stickerFrames) {
            val frames = AnimationDrawable()
            repeat(10) { index ->
                ensureActive()
                val bitmap = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
                drawBadge(sticker, bitmap, index * Math.PI / 5)
                frames.addFrame(BitmapDrawable(resources, bitmap), 100)
            }
            frames
        }
    }
    val frames = motion
    if (play && frames != null) {
        ReactionArtwork(frames, true, bounds)
        return
    }
    val preview = remember(sticker) {
        Bitmap.createBitmap(180, 180, Bitmap.Config.ARGB_8888).also { drawBadge(sticker, it) }.asImageBitmap()
    }
    Image(preview, if (speak) sticker.label else null, modifier = bounds)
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
    val choices = remember(current, pack, query) { current.choices(pack, query) }
    val feature = if (query.isBlank() && pack == "All") {
        current.favourites.firstOrNull() ?: choices.firstOrNull()
    } else null
    val grid = rememberLazyGridState()
    LaunchedEffect(pack, query) { grid.scrollToItem(0) }
    BackHandler(onBack = close)
    if (editing) EditSticker(current, previous, busy, failed, ::update) { editing = false; previous = null }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp).testTag("sticker_gallery"),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = close) { Text("Back") }
            Row(Modifier.weight(1f).toggleable(animated, role = Role.Switch, onValueChange = { animated = it }),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Animate as GIF", Modifier.weight(1f))
                Switch(checked = animated, onCheckedChange = null)
            }
            FilledTonalButton(enabled = book != null && !busy && current.mine.size < MAX_USER_STICKERS,
                onClick = { previous = null; editing = true }) { Text("+ Create") }
        }
        ReactionSearch("Search offline stickers", query) { query = it }
        ReactionPacks(listOf("All", SAVED_STICKERS, MY_STICKERS) + chatStickers.map { it.pack }.distinct(), pack) { pack = it }
        if (failed) Text("Couldn’t access saved stickers. Reopen Stickers to try again.")
        if (choices.isEmpty()) {
            Text(when {
                pack == SAVED_STICKERS && query.isBlank() -> "Choose a star to add a favourite."
                pack == MY_STICKERS && query.isBlank() -> "Create a sticker with your own words. It stays on this phone until you send it."
                else -> "No stickers found. Try another word or pack."
            })
            TextButton(onClick = { query = ""; pack = "All" }) { Text("Show all stickers") }
        }
        @Composable fun tile(sticker: Sticker, highlight: String?) {
            ReactionTile(sticker.label, highlight, !busy, book != null, sticker in current.favourites,
                select = { selected(sticker, animated) }, toggle = { update(current.toggle(sticker)) },
                edit = if (sticker.pack != MY_STICKERS) null else ({ previous = sticker; editing = true })) { modifier ->
                BadgePreview(sticker, modifier, animated, speak = false)
            }
        }
        LazyVerticalGrid(columns = GridCells.Adaptive(115.dp), state = grid, modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(9.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (feature != null) item(key = "featured", span = { GridItemSpan(maxLineSpan) }) {
                key(feature) { tile(feature, when {
                    feature in current.favourites -> "FAVOURITE"
                    feature.pack == MY_STICKERS -> "YOUR STICKER"
                    else -> "FEATURED"
                }) }
            }
            items(choices.filter { it != feature }, key = {
                if (it.pack == MY_STICKERS) chatStickers.size + current.mine.indexOf(it) else it.design
            }) { sticker -> key(sticker) { tile(sticker, null) } }
        }
    }
}
