package com.vellivex.messenger

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

internal data class ChatGif(val file: String, val label: String, val keywords: String)

internal val reactionGifs = listOf(
    ChatGif("hello", "Hello", "hello hi hey wave greeting"),
    ChatGif("thanks", "Thank you", "thanks appreciate grateful"),
    ChatGif("love", "Love it", "love heart favourite like"),
    ChatGif("yes", "Yes!", "yes okay ok agree great"),
    ChatGif("no", "Nope", "no disagree negative"),
    ChatGif("laugh", "Ha ha!", "laugh lol funny happy joke"),
    ChatGif("cheers", "Cheers!", "cheers party celebrate toast"),
    ChatGif("wow", "Wow!", "wow surprise amazed"),
    ChatGif("bravo", "Bravo!", "well done congratulations clap"),
    ChatGif("goodnight", "Good night", "bed sleep night moon"),
)

internal fun matchingChatGifs(query: String) = reactionGifs.filter {
    ("${it.label} ${it.keywords}").contains(query.trim(), ignoreCase = true)
}

@Composable
internal fun MessengerGifPicker(selected: (ChatGif) -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    val items = remember(query) { matchingChatGifs(query) }
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = close) { Text("Back to attachments") }
        OutlinedTextField(query, { query = it.take(80) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("Search built-in GIFs") })
        if (items.isEmpty()) Text("No matching GIFs. Try a different word.")
        LazyVerticalGrid(columns = GridCells.Adaptive(120.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items, key = { it.file }) { gif ->
                val frame = remember(gif.file) { context.assets.open("reaction-gifs/${gif.file}.gif").use {
                    BitmapFactory.decodeStream(it)?.asImageBitmap()
                } }
                Column(Modifier.clickable { selected(gif) }.padding(4.dp)) {
                    if (frame != null) Image(frame, contentDescription = null, modifier = Modifier.fillMaxWidth())
                    Text(gif.label)
                }
            }
        }
    }
}
