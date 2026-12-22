package com.vellivex.messenger

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ChatGif(val file: String, val label: String, val keywords: String, val category: String)

internal val reactionGifs = listOf(
    ChatGif("hello", "Hello", "hello hi hey wave greeting", "Greetings"),
    ChatGif("thanks", "Thank you", "thanks appreciate grateful", "Replies"),
    ChatGif("love", "Love it", "love heart favourite like", "Feelings"),
    ChatGif("yes", "Yes!", "yes okay ok agree great", "Replies"),
    ChatGif("no", "Nope", "no disagree negative", "Replies"),
    ChatGif("laugh", "Ha ha!", "laugh lol funny happy joke", "Feelings"),
    ChatGif("cheers", "Cheers!", "cheers party celebrate toast", "Cheers"),
    ChatGif("wow", "Wow!", "wow surprise amazed", "Feelings"),
    ChatGif("bravo", "Bravo!", "well done congratulations clap", "Cheers"),
    ChatGif("goodnight", "Good night", "bed sleep night moon", "Greetings"),
)

internal fun matchingChatGifs(query: String, category: String = "All", saved: Set<String> = emptySet()) =
    reactionGifs.filter {
        val include = when (category) {
            "All" -> true
            SAVED_STICKERS -> it.file in saved
            else -> it.category == category
        }
        include && reactionMatches("${it.label} ${it.keywords} ${it.category}", query)
    }

// Only fixed, shipped 160 × 112 assets may be loaded, independent of search text.
internal fun gifArtwork(context: Context, gif: ChatGif): Drawable {
    require(gif in reactionGifs)
    val path = "reaction-gifs/${gif.file}.gif"
    if (Build.VERSION.SDK_INT >= 28) {
        val source = ImageDecoder.createSource(context.assets, path)
        try {
            return ImageDecoder.decodeDrawable(source) { _, info, _ ->
                require(info.size.width == 160 && info.size.height == 112)
            }
        } catch (_: java.io.IOException) { /* Older decoders can still show a still frame. */ }
    }
    val frame = context.assets.open(path).use { requireNotNull(BitmapFactory.decodeStream(it)) }
    return BitmapDrawable(context.resources, frame)
}

@Composable
private fun GifArtwork(gif: ChatGif, animate: Boolean, modifier: Modifier) {
    val context = LocalContext.current.applicationContext
    val picture by produceState<Drawable?>(null, gif) {
        value = withContext(Dispatchers.IO) { gifArtwork(context, gif) }
    }
    val bounds = modifier.aspectRatio(160f / 112f).clip(MaterialTheme.shapes.medium)
    val image = picture
    if (image == null) Box(bounds)
    else ReactionArtwork(image, animate, bounds)
}

@Composable
internal fun MessengerGifPicker(repo: MatrixRepository, owner: String,
    selected: (ChatGif) -> Unit, close: () -> Unit) {
    var book by remember(owner) { mutableStateOf<StickerBook?>(null) }
    var failed by remember(owner) { mutableStateOf(false) }
    var busy by remember(owner) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(owner, repo) {
        book = repo.readStickers(owner)
        failed = book == null
    }
    GifGallery(book, failed, busy, toggle = { gif ->
        val old = book
        if (!busy && old != null) {
            busy = true
            scope.launch {
                try {
                    val updated = old.toggleGif(gif)
                    failed = !repo.saveStickers(owner, old, updated)
                    if (!failed) book = updated
                } finally { busy = false }
            }
        }
    }, selected = selected, close = close)
}

@Composable
internal fun GifGallery(book: StickerBook?, failed: Boolean, busy: Boolean,
    toggle: (ChatGif) -> Unit, selected: (ChatGif) -> Unit, close: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var pack by remember { mutableStateOf("All") }
    val canPlay = Build.VERSION.SDK_INT >= 28 && ValueAnimator.areAnimatorsEnabled()
    var animate by remember { mutableStateOf(canPlay) }
    val saved = book?.savedGifs.orEmpty()
    val matches = remember(query, pack, saved) { matchingChatGifs(query, pack, saved) }
    val feature = if (query.isBlank() && pack == "All") {
        matches.firstOrNull { it.file in saved } ?: matches.firstOrNull()
    } else null
    val grid = rememberLazyGridState()
    LaunchedEffect(query, pack) { grid.scrollToItem(0) }
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp).testTag("gif_gallery"),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = close, modifier = Modifier.weight(1f)) { Text("Back to attachments") }
            if (canPlay) TextButton(onClick = { animate = !animate }) {
                Text(if (animate) "Pause previews" else "Play previews")
            }
        }
        ReactionSearch("Search built-in GIFs", query) { query = it }
        ReactionPacks(listOf("All", SAVED_STICKERS) + reactionGifs.map { it.category }.distinct(), pack) { pack = it }
        if (failed) Text("Couldn’t save or open favourites. Reopen GIFs and try again.")
        if (matches.isEmpty()) {
            Text(if (pack == SAVED_STICKERS && query.isBlank()) "Star a GIF to keep it here on this phone."
                else "No matching GIFs. Try a different word.")
            TextButton(onClick = { query = ""; pack = "All" }) { Text("Show all GIFs") }
        }
        @Composable fun tile(gif: ChatGif, highlight: String?) {
            ReactionTile(gif.label, highlight, !busy, book != null, gif.file in saved,
                select = { selected(gif) }, toggle = { toggle(gif) }) { modifier ->
                GifArtwork(gif, animate && canPlay, modifier)
            }
        }
        LazyVerticalGrid(columns = GridCells.Adaptive(132.dp), state = grid,
            modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (feature != null) item(key = "featured", span = { GridItemSpan(maxLineSpan) }) {
                androidx.compose.runtime.key(feature.file) {
                    tile(feature, if (feature.file in saved) "FAVOURITE" else "FEATURED")
                }
            }
            items(matches.filter { it != feature }, key = { it.file }) { gif -> tile(gif, null) }
        }
    }
}
