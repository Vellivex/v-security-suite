package com.vellivex.messenger

import java.net.URI
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerCreativeToolsTest {
    private val url = "https://news.example/quiet-evening?source=hidden#fragment"
    private val body = "Look $url"
    private val card = SitePreview(url, "A quiet evening", "Tomorrow in the park")
    private fun message() = JSONObject().put("msgtype", "m.text").put("body", body)
        .put(SITE_PREVIEW_FIELD, card.encode(body))

    @Test fun cardsBindToTheFirstActualLinkAndOriginalBody() {
        assertEquals(card, readSitePreview(message(), body))
        assertNull(readSitePreview(message(), "$body edited"))
        assertNull(readSitePreview(message().put("body", "https://other.example $body"), "https://other.example $body"))
        assertNull(readSitePreview(message().put("msgtype", "m.notice"), body))
        assertNull(readSitePreview(message().put(EXPIRY_FIELD, JSONObject()), body))
        assertNull(readSitePreview(message().put("m.relates_to", JSONObject()), body))
        assertFalse(card.validFor("||$body||"))
        assertFalse(card.validFor("https://news.example/different"))
        assertFalse(card.toString().contains("evening"))
    }

    @Test fun browserSuggestionsAndUserInputExcludeControlText() {
        assertEquals("Quiet evening", suggestedSiteTitle(URI(url), null))
        assertEquals("From the browser", suggestedSiteTitle(URI(url), " From the browser "))
        assertEquals("news.example", suggestedSiteTitle(URI("https://news.example/access-m3t?token=secret"), null))
        for (invalid in listOf("\u202ehello", "abc\u0000", "\udfff", "x\nz", "||hidden||", "x".repeat(113), "")) {
            assertFalse(card.copy(title = invalid).validFor(body))
        }
        assertFalse(card.copy(description = "x".repeat(241)).validFor(body))
        assertFalse(card.copy(title = " foo").validFor(body))
        assertTrue(card.copy(description = "").validFor(body))
    }

    @Test fun recordingTimeExcludesPausesAndResumesFromTheSamePoint() {
        val track = VoiceTimeline(100L)
        assertEquals(0L, track.duration(98L))
        track.pause(600L)
        assertTrue(track.paused)
        assertThrows(IllegalStateException::class.java) { track.pause(700L) }
        assertEquals(500L, track.duration(66_000L))
        track.resume(67_000L)
        assertFalse(track.paused)
        assertThrows(IllegalStateException::class.java) { track.resume(67_500L) }
        assertEquals(1500L, track.duration(68_000L))
        track.pause(68_100L)
        assertEquals(1600L, track.duration(100_000L))
    }

    @Test fun stickerBookPersistsAndUpdatesFavouriteReferences() {
        val custom = Sticker(MY_STICKERS, "See you soon", 2)
        val next = custom.copy(label = "See you later", design = 3)
        val first = chatStickers.first()
        val saved = StickerBook().save(null, custom).toggle(custom).toggle(first)
        assertEquals(saved, StickerBook.decode(saved.encode()))
        val edited = saved.save(custom, next)
        assertEquals(listOf(next), edited.choices(SAVED_STICKERS, "LATER "))
        assertEquals(listOf(next), edited.choices(MY_STICKERS, ""))
        assertEquals(listOf(next, first), edited.choices(SAVED_STICKERS, ""))
        assertEquals(StickerBook(), edited.remove(next).toggle(first))
        assertFalse(edited.toString().contains("later"))
        assertFalse(next.toString().contains("later"))
    }

    @Test fun stickerBooksRejectInvalidAndOverlargeRecords() {
        val template = Sticker(MY_STICKERS, "Yes", 3)
        fun reject(row: Sticker) {
            assertThrows(IllegalArgumentException::class.java) { StickerBook().save(null, row) }
        }
        listOf("", " ", "wow\u0000", "x\ny", "a".repeat(25), "\u202ehello").forEach { reject(template.copy(label = it)) }
        reject(template.copy(design = -1))
        reject(template.copy(pack = "Replies"))
        for (invalid in listOf("""{"version":1,"custom":[],"stars":[1,1]}""",
            """{"version":1,"custom":[],"stars":[24]}""", """{"version":1,"custom":[],"stars":[false]}""",
            """{"version":2,"custom":[],"stars":[]}""")) {
            assertThrows(IllegalArgumentException::class.java) { StickerBook.decode(invalid.encodeToByteArray()) }
        }
        val full = StickerBook(List(MAX_USER_STICKERS) { template.copy(label = "Number $it") })
        assertThrows(IllegalArgumentException::class.java) { full.save(null, template) }
        assertThrows(IllegalArgumentException::class.java) { full.toggle(template) }
        assertThrows(IllegalArgumentException::class.java) { full.save(full.mine[0], full.mine[1]) }
    }

    @Test fun offlineGifFavouritesRoundTripAlongsideAnExistingStickerBook() {
        val original = StickerBook(listOf(Sticker(MY_STICKERS, "Café soon", 3))).toggle(chatStickers.first())
        val legacy = StickerBook.decode(original.encode())
        val gif = matchingChatGifs("MOON night").single()
        val saved = legacy.toggleGif(gif)
        assertEquals(saved, StickerBook.decode(saved.encode()))
        assertEquals(listOf(gif), matchingChatGifs("sleep", SAVED_STICKERS, saved.savedGifs))
        assertEquals(listOf(gif), matchingChatGifs("sleep", "Greetings"))
        assertTrue(matchingChatGifs("sleep", "Cheers").isEmpty())
        assertEquals(legacy, saved.toggleGif(gif))
        assertEquals(legacy.mine, saved.choices(MY_STICKERS, "soon cafe"))
        assertEquals("So funny", saved.choices("Feelings", "laugh").single().label)
        assertTrue(saved.choices(SAVED_STICKERS, "Café").isEmpty())
        assertFalse(saved.toString().contains("goodnight"))
    }

    @Test fun favouriteKeysAreLimitedToUniqueShippedAssets() {
        for (invalid in listOf("""["hello","hello"]""", """["../hello"]""", """[2]""", "[]")) {
            val record = """{"version":2,"custom":[],"stars":[],"gifs":$invalid}"""
            assertThrows(IllegalArgumentException::class.java) { StickerBook.decode(record.encodeToByteArray()) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            StickerBook().toggleGif(reactionGifs.first().copy(file = "../other"))
        }
        for (query in listOf("wave", "grateful", "heart", "agree great", "negative",
                "joke", "toast", "amazed", "congratulations", "moon")) {
            assertEquals(1, matchingChatGifs(query).size)
        }
    }
}
