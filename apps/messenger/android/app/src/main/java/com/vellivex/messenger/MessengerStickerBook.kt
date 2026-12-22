package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

// Artwork stays on this phone. Sending a sticker produces only a flattened image.
internal const val MY_STICKERS = "My stickers"
internal const val SAVED_STICKERS = "Favourites"
internal const val MAX_USER_STICKERS = 128

internal fun validStickerText(text: String) = text.length in 1..24 && text == text.trim() &&
    text.any { !it.isWhitespace() } && text.encodeToByteArray().decodeToString() == text &&
    text.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() ||
        it == '\u2028' || it == '\u2029' }

internal data class StickerBook(
    val mine: List<Sticker> = emptyList(),
    val favourites: Set<Sticker> = emptySet(),
    val savedGifs: Set<String> = emptySet(),
) {
    init {
        require(mine.size <= MAX_USER_STICKERS && mine.distinct().size == mine.size)
        require(mine.all { it.pack == MY_STICKERS && validStickerText(it.label) && it.design in chatStickers.indices })
        require((chatStickers + mine).containsAll(favourites))
        require(savedGifs.size <= reactionGifs.size && savedGifs.all { file -> reactionGifs.any { it.file == file } })
    }
    override fun toString() = "StickerBook()"
    fun toggleGif(gif: ChatGif): StickerBook {
        require(gif in reactionGifs)
        return copy(savedGifs = if (gif.file in savedGifs) savedGifs - gif.file else savedGifs + gif.file)
    }
    fun toggle(sticker: Sticker) = copy(favourites =
        if (sticker in favourites) favourites - sticker else favourites + sticker)
    fun remove(sticker: Sticker): StickerBook {
        require(sticker in mine)
        return copy(mine = mine - sticker, favourites = favourites - sticker)
    }
    fun save(previous: Sticker?, next: Sticker): StickerBook {
        if (previous == null) return copy(mine = mine + next)
        require(previous in mine)
        return copy(mine = mine.map { if (it == previous) next else it },
            favourites = favourites.mapTo(linkedSetOf()) { if (it == previous) next else it })
    }
    fun choices(category: String, search: String): List<Sticker> {
        val source = when (category) {
            SAVED_STICKERS -> favourites.toList()
            "All" -> mine + chatStickers
            MY_STICKERS -> mine
            else -> chatStickers.filter { it.pack == category }
        }
        return source.filter {
            val tags = if (it.pack == MY_STICKERS) "" else stickerSearchTags[it.label].orEmpty()
            reactionMatches("${it.label} ${it.pack} $tags", search)
        }
    }
    fun encode(): ByteArray {
        val all = chatStickers + mine
        val custom = JSONArray()
        mine.forEach { custom.put(JSONObject().put("label", it.label).put("design", it.design)) }
        // Keep v1 for sticker-only books. The encrypted account record stores
        // only the fixed asset keys, never the GIF data or search queries.
        return JSONObject().put("version", if (savedGifs.isEmpty()) 1 else 2).put("custom", custom)
            .put("stars", JSONArray(favourites.map { all.indexOf(it) })).apply {
                if (savedGifs.isNotEmpty()) put("gifs", JSONArray(savedGifs.toList()))
            }.toString().encodeToByteArray()
    }
    companion object {
        fun decode(bytes: ByteArray): StickerBook {
            val item = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            val gifs: Set<String> = when (item.opt("version")) {
                1 -> {
                    require(item.length() == 3)
                    emptySet()
                }
                2 -> {
                    require(item.length() == 4)
                    val rows = item.getJSONArray("gifs")
                    require(rows.length() in 1..reactionGifs.size)
                    List(rows.length()) { index ->
                        val file = rows.opt(index)
                        require(file is String)
                        file
                    }.toSet().also { require(it.size == rows.length()) }
                }
                else -> throw IllegalArgumentException("Unsupported sticker book.")
            }
            val custom = item.getJSONArray("custom")
            val stars = item.getJSONArray("stars")
            require(custom.length() <= MAX_USER_STICKERS && stars.length() <= chatStickers.size + custom.length())
            val mine = List(custom.length()) { i ->
                val obj = custom.getJSONObject(i)
                val label = obj.opt("label")
                val design = obj.opt("design")
                require(label is String && design is Int && obj.length() == 2)
                Sticker(MY_STICKERS, label, design)
            }
            val all = chatStickers + mine
            val favourites = List(stars.length()) { i ->
                val index = stars.opt(i)
                require(index is Int && index in all.indices)
                all[index]
            }.toSet()
            require(favourites.size == stars.length())
            return StickerBook(mine, favourites, gifs)
        }
    }
}
