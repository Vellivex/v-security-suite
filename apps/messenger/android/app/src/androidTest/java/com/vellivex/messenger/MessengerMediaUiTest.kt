package com.vellivex.messenger

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerMediaUiTest {
    @get:Rule val compose = createComposeRule()

    private val room = MessengerRoom("!media:test.invalid", "Fixture contact", "@bob:test.invalid",
        MessengerMembership.Joined, true, true)
    private val sample = MessengerMessage("\$media", "@bob:test.invalid", "A caption", 1_800_000_000_000L, false,
        MessengerDelivery.Received, MessengerAttachment(MessengerAttachmentKind.File, "notes.txt", "text/plain", 512))
    private val state = MessengerState(userId = "@alice:test.invalid", connection = MessengerConnection.Synced,
        recovery = MessengerRecovery.Ready, rooms = listOf(room), selectedRoomId = room.id, messages = listOf(sample))

    @Test fun filteringAndStarringAGifNeverSelectsItForSending() {
        val book = androidx.compose.runtime.mutableStateOf(StickerBook())
        var reviewed: ChatGif? = null
        compose.setContent { VxTheme {
            GifGallery(book.value, false, false, toggle = { book.value = book.value.toggleGif(it) },
                selected = { reviewed = it }, close = {})
        } }
        compose.onNodeWithTag("gif_gallery").assertIsDisplayed()
        compose.onNodeWithText("Search built-in GIFs").performTextReplacement("moon sleep")
        compose.onNodeWithContentDescription("Star Good night").performClick()
        compose.runOnIdle {
            assertNull(reviewed)
            assertEquals(setOf("goodnight"), book.value.savedGifs)
        }
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithText("Favourites").performClick()
        compose.onNodeWithText("Hello").assertDoesNotExist()
        compose.onNodeWithContentDescription("Unstar Good night").assertIsDisplayed()
        compose.onNodeWithText("Good night").performClick()
        compose.runOnIdle { assertEquals("goodnight", reviewed?.file) }
    }

    @Test fun renderingDoesNotOpenOrSaveUntilTapped() {
        val events = mutableListOf<String>()
        val media = ChatMediaActions({ events += "attach" }, { events += "open ${it.id}" }, { events += "save ${it.id}" })
        compose.setContent { MaterialTheme { Chat(state, {}, { _, _ -> }, {}, {}, {}, media = media) } }
        compose.onNodeWithText("notes.txt").assertIsDisplayed()
        compose.onNodeWithText("A caption").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<String>(), events) }
        compose.onNodeWithText("Open").performClick()
        compose.onNodeWithText("Save a copy…").performClick()
        compose.onNodeWithContentDescription("Attach media or file").performClick()
        compose.runOnIdle { assertEquals(listOf("open ${sample.id}", "save ${sample.id}", "attach"), events) }
    }

    @Test fun savedOfflineSessionCanOpenNearbyDuringRestoreWithoutResettingAccount() {
        var nearbyOpens = 0
        val offline = MessengerState(hasSavedSession = true, connection = MessengerConnection.Offline)
        compose.setContent { MaterialTheme {
            SavedSessionScreen(offline, busy = true, restore = { error("Unexpected restore") }, reset = { error("Unexpected reset") },
                nearby = { nearbyOpens++ })
        } }
        compose.onNodeWithText("Nearby text without internet").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, nearbyOpens) }
    }

    @Test fun privateTextPreviewRendersInAppAndOmitsFormatControls() {
        val bytes = "Private\u202e notes".toByteArray()
        val attachment = MessengerAttachment(MessengerAttachmentKind.File, "notes.txt", "text/plain", bytes.size.toLong())
        compose.setContent { MaterialTheme { MessengerMediaPreview(attachment, bytes) } }
        compose.waitUntil(5_000) {
            runCatching { compose.onNodeWithText("Private notes").assertIsDisplayed() }.isSuccess
        }
        compose.onNodeWithText("Private notes").assertIsDisplayed()
    }

    @Test fun fullDocumentPagesAndTimerStayInsideTheApp() {
        val bytes = ("Row,1\n".repeat(256) + "Last row").toByteArray()
        val attachment = MessengerAttachment(MessengerAttachmentKind.File, "rows.csv", "text/csv", bytes.size.toLong())
        var timer: ChatExpiry? = null
        compose.setContent { MaterialTheme {
            androidx.compose.foundation.layout.Column {
                MessengerMediaPreview(attachment, bytes) {
                    MediaTimerPicker(null, true, { timer = it }, document = true, sharedDuration = ChatExpiry.fromMillis(37_000L))
                }
            }
        } }
        compose.waitUntil(5_000) {
            runCatching { compose.onNodeWithText("Page 1 of 2").assertIsDisplayed() }.isSuccess
        }
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Last row").assertIsDisplayed()
        compose.onNodeWithText("Hide media after 37 seconds").performClick()
        compose.runOnIdle { assertNull(timer) }
        compose.onNodeWithText("Off").assertDoesNotExist()
        compose.onNodeWithText("1 hour").assertDoesNotExist()
        compose.onNodeWithText("Use shared timer · 37 seconds").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(37_000L, timer?.millis) }
        compose.onNodeWithText("Save a copy…").assertDoesNotExist()
        compose.onNodeWithText("Previous").performClick()
        compose.onNodeWithText("Page 1 of 2").assertIsDisplayed()
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 30)
    @Test fun isolatedPdfPreviewHasTwoRasterPagesAndRejectsInvalidInput() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = java.io.ByteArrayOutputStream()
        val pdf = android.graphics.pdf.PdfDocument()
        try {
            for (number in 1..2) {
                val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(140, 180, number).create())
                page.canvas.drawColor(if (number == 1) android.graphics.Color.RED else android.graphics.Color.BLUE)
                pdf.finishPage(page)
            }
            pdf.writeTo(output)
        } finally {
            pdf.close()
        }
        val bytes = output.toByteArray()
        val meta = MessengerAttachment(MessengerAttachmentKind.File, "two.pdf", "application/pdf", bytes.size.toLong())
        kotlinx.coroutines.runBlocking {
            val page = checkNotNull(privatePdfPage(context, meta, bytes, 0))
            assertEquals(2, page.count)
            assertEquals(android.graphics.Color.RED, page.bitmap.getPixel(40, 40))
            page.bitmap.recycle()
            assertNull(privatePdfPage(context, meta, bytes, 2))
            val invalid = ByteArray(bytes.size)
            "%PDF-1.5".encodeToByteArray().copyInto(invalid)
            assertNull(privatePdfPage(context, meta, invalid, 0))
            assertNull(privatePdfPage(context, meta.copy(size = meta.size + 1), bytes, 0))
        }
        compose.setContent { MaterialTheme {
            androidx.compose.foundation.layout.Column {
                MessengerMediaPreview(meta, bytes) {
                    MediaTimerPicker(null, true, {}, document = true, newDocument = true)
                }
            }
        } }
        fun waitForPage(number: Int) {
            compose.waitUntil(12_000) {
                runCatching { compose.onNodeWithContentDescription("PDF page $number").assertIsDisplayed() }.isSuccess
            }
        }
        waitForPage(1)
        compose.onNodeWithText("Next").performClick()
        waitForPage(2)
        compose.onNodeWithText("Media timer · Off").assertExists()
    }

    @Test fun invalidTextTailCannotOfferADisappearingDocument() {
        val bytes = ("a".repeat(8193) + "\u0000").encodeToByteArray()
        val attachment = MessengerAttachment(MessengerAttachmentKind.File, "notes.txt", "text/plain", bytes.size.toLong())
        compose.setContent { MaterialTheme {
            MessengerMediaPreview(attachment, bytes) {
                MediaTimerPicker(null, true, { error("Should never select a timer") }, document = true)
            }
        } }
        compose.waitUntil(5_000) {
            runCatching { compose.onNodeWithText("A private preview is unavailable for this file.").assertIsDisplayed() }.isSuccess
        }
        compose.onNodeWithText("Media timer · Off").assertDoesNotExist()
    }

    @Test fun timedDocumentInChatOnlyOffersToOpen() {
        val timed = sample.copy(timestampMillis = System.currentTimeMillis(), expiresAt = System.currentTimeMillis() + 60_000L)
        val events = mutableListOf<String>()
        val media = ChatMediaActions({}, { events += it.id }, { error("Timed documents cannot be exported") })
        compose.setContent { MaterialTheme { Chat(state.copy(messages = listOf(timed)), {}, { _, _ -> }, {}, {}, {}, media = media) } }
        compose.onNodeWithText("Open").performClick()
        compose.onNodeWithText("Save a copy…").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(timed.id), events) }
    }

    @Test fun mobilePolicyPersistsOnlyTheSelectedDownloadChoice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val previous = mediaPolicy(context)
        try {
            setMediaPolicy(context, MobileMediaPolicy.Ask)
            compose.setContent { MaterialTheme { MessengerMediaSettings {} } }
            compose.onNodeWithText("Wi-Fi only").performClick()
            compose.runOnIdle { assertEquals(MobileMediaPolicy.WifiOnly, mediaPolicy(context)) }
            compose.onNodeWithText("Allow mobile data").performClick()
            compose.runOnIdle { assertEquals(MobileMediaPolicy.Allow, mediaPolicy(context)) }
        } finally { setMediaPolicy(context, previous) }
    }

    @Test fun replyRequiresExplicitSendAndReactionRequiresExplicitSelection() {
        var reply: Pair<String, String>? = null
        var reaction: Triple<String, String, Boolean>? = null
        val actions = MessengerChatActions(
            reply = { id, body, accepted -> reply = id to body; accepted() },
            react = { id, emoji, active -> reaction = Triple(id, emoji, active) },
        )
        compose.setContent { MaterialTheme { Chat(state, {}, { _, _ -> }, {}, {}, {}, actions = actions) } }
        compose.onNodeWithContentDescription("Message actions").performClick()
        compose.onNodeWithText("Reply").performClick()
        compose.onNodeWithText("Reply to notes.txt").assertIsDisplayed()
        compose.onNodeWithText("Write a message").performTextInput("Thank you")
        compose.runOnIdle { assertNull(reply) }
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.runOnIdle { assertEquals(sample.id to "Thank you", reply) }
        compose.onNodeWithContentDescription("Message actions").performClick()
        compose.onNodeWithText("React").performClick()
        compose.runOnIdle { assertNull(reaction) }
        compose.onNodeWithContentDescription("Add 👍 reaction").performClick()
        compose.runOnIdle { assertEquals(Triple(sample.id, "👍", true), reaction) }
    }
}
