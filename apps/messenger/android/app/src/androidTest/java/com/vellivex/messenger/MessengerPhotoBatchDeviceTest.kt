package com.vellivex.messenger

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerPhotoBatchDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val target = PhotoSelection("@alice:test.invalid",
        MessengerRoom("!photos:test.invalid", "Bob", "@bob:test.invalid", MessengerMembership.Joined, true, true))

    private fun jpeg(colour: Int): ByteArray {
        val source = Bitmap.createBitmap(60, 40, Bitmap.Config.ARGB_8888)
        return try {
            source.eraseColor(colour)
            val bytes = ByteArrayOutputStream()
            check(source.compress(Bitmap.CompressFormat.JPEG, 92, bytes))
            bytes.toByteArray()
        } finally { source.recycle() }
    }

    @Test fun preparesAnOrientedJpegWithoutOriginalLocationAndModel() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val sample = File.createTempFile("synthetic-batch-", ".jpg", cache)
        try {
            sample.writeBytes(jpeg(Color.RED))
            ExifInterface(sample.absolutePath).apply {
                setAttribute(ExifInterface.TAG_MODEL, "synthetic-test-model")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE, "1/1,2/1,3/1")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            val original = sample.readBytes()
            assertNotNull(ExifInterface(original.inputStream()).getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            val result = prepareBatchPhoto(original)
            val image = requireNotNull(BitmapFactory.decodeByteArray(result, 0, result.size))
            try {
                assertEquals(40, image.width)
                assertEquals(60, image.height)
                assertTrue(result.size in 1..BATCH_JPEG_LIMIT)
                val tags = ExifInterface(result.inputStream())
                assertNull(tags.getAttribute(ExifInterface.TAG_MODEL))
                assertNull(tags.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            } finally { image.recycle(); original.fill(0); result.fill(0) }
        } finally { sample.delete() }
    }

    @Test fun rejectsExcessAndDuplicatePickerResultsAndClearsOnLogout() {
        val routing = MessengerPickerState()
        val uris = List(MAX_SHARED_STREAMS + 1) { Uri.parse("content://fixture/$it") }
        for (bad in listOf(uris, listOf(uris.first(), uris.first()))) {
            routing.photos.start(target)
            routing.photos.finish(bad)
            assertTrue(requireNotNull(routing.photos.result).uris.isEmpty())
        }
        routing.photos.start(target)
        routing.photos.finish(uris.take(2))
        assertEquals(uris.take(2), routing.photos.result?.uris)
        routing.clear()
        assertNull(routing.photos.result)
        routing.photos.start(target)
        routing.clear()
        routing.photos.finish(uris.take(2))
        assertNull(routing.photos.result)
    }

    @Test fun mediaTimerRequiresSelectionAndExcludesViewOnce() {
        val batch = PhotoBatch(target, listOf(BatchPhoto(jpeg(Color.RED)), BatchPhoto(jpeg(Color.BLUE))))
        val expiry = mutableStateOf<ChatExpiry?>(null)
        var sent: ChatExpiry? = null
        compose.setContent { MaterialTheme {
            PhotoBatchReview(batch, online = true, send = { sent = expiry.value }, close = {},
                expiry = expiry.value, setExpiry = { expiry.value = it })
        } }
        compose.onNodeWithText("Media timer · Off").performScrollTo().performClick()
        compose.onNodeWithText("30 seconds").performScrollTo().performClick()
        compose.onNodeWithText("Hide media after 30 seconds").assertExists()
        compose.onNodeWithText("View each photo once").assertDoesNotExist()
        compose.onNodeWithText("Send 2 photos").performScrollTo().performClick()
        compose.runOnIdle { assertNull(sent) }
        compose.onNodeWithText("Send now").performClick()
        compose.runOnIdle { assertEquals(30_000L, sent?.millis); batch.clear() }
    }

    @Test fun changingTheSharedTimerCancelsConfirmationWithoutDowngradingViewOnce() {
        val batch = PhotoBatch(target, listOf(BatchPhoto(jpeg(Color.GREEN))))
        val shared = mutableStateOf<ChatExpiry?>(null)
        var sends = 0
        compose.setContent { MaterialTheme {
            PhotoBatchReview(batch, online = true, send = { sends++ }, close = {},
                expiry = shared.value, sharedDuration = shared.value, setExpiry = {})
        } }
        compose.onNodeWithText("View each photo once").performScrollTo().performClick()
        compose.onNodeWithText("Send 1 photo").performScrollTo().performClick()
        compose.onNodeWithText("Send now").assertExists()
        compose.runOnIdle { shared.value = ChatExpiry.Hour }
        compose.onNodeWithText("Send now").assertDoesNotExist()
        compose.onNode(hasText("Send 1 photo") and isEnabled()).assertDoesNotExist()
        compose.runOnIdle { assertTrue(batch.viewOnce); assertEquals(0, sends) }
        compose.onNodeWithText("View each photo once").performScrollTo().performClick()
        compose.onNodeWithText("Hide media after 1 hour").assertExists()
        compose.onNodeWithText("View each photo once").assertDoesNotExist()
        compose.runOnIdle { assertFalse(batch.viewOnce); assertEquals(0, sends); batch.clear() }
    }

    @Test fun editingABatchPreservesTheOtherImageAndRequiresSeparateSendConfirmation() {
        val first = BatchPhoto(jpeg(Color.RED)).apply { updateCaption("Red") }
        val second = BatchPhoto(jpeg(Color.BLUE))
        val otherBytes = second.jpeg.copyOf()
        val batch = PhotoBatch(target, listOf(first, second))
        var sends = 0
        compose.setContent { MaterialTheme {
            PhotoBatchReview(batch, online = true, send = { sends++ }, close = {},
                expiry = ChatExpiry.Hour, setExpiry = { error("The photo editor cannot change expiry") })
        } }
        fun tapReady(label: String) {
            val enabled = hasText(label) and isEnabled()
            compose.waitUntil(10_000) { compose.onAllNodes(enabled).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(enabled).performScrollTo().performClick()
        }
        tapReady("Edit photo 1")
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertSame(first, batch.remaining.first()); assertEquals(0, sends) }
        tapReady("Edit photo 1")
        tapReady("Rotate")
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("Undo") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Apply edits").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Edit photo 1")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Hide media after 1 hour").assertExists()
        compose.runOnIdle {
            val updated = batch.remaining.first()
            assertNotSame(first, updated)
            assertEquals("Red", updated.caption)
            assertTrue(first.jpeg.all { it == 0.toByte() })
            assertSame(second, batch.remaining.last())
            assertArrayEquals(otherBytes, second.jpeg)
            val image = editorBitmap(updated.jpeg)
            try {
                assertEquals(40, image.width)
                assertEquals(60, image.height)
                assertTrue(updated.jpeg.size in 1..BATCH_JPEG_LIMIT)
            } finally { image.recycle() }
            assertEquals(0, sends)
        }
        tapReady("Send 2 photos")
        compose.runOnIdle { assertEquals(0, sends) }
        compose.onNodeWithText("Send now").performClick()
        compose.runOnIdle { assertEquals(1, sends); batch.clear(); otherBytes.fill(0) }
    }

    @Test fun drawnMarksAreFlattenedIntoTheReviewedJpegAndUndoLeavesTheSourceIntact() {
        val source = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.WHITE)
        try {
            val mark = requireNotNull(photoStroke(640, 480,
                listOf(Offset(20f, 240f), Offset(600f, 240f)), PhotoInk.Black))
            val edited = renderPhoto(source, listOf(mark))
            val encoded = try { encodeBatchPhoto(edited) } finally { edited.recycle() }
            val raster = editorBitmap(encoded)
            try {
                assertTrue(Color.red(raster.getPixel(320, 240)) < 64)
                assertTrue(Color.red(raster.getPixel(320, 16)) > 192)
                assertNull(ExifInterface(encoded.inputStream()).getAttribute(ExifInterface.TAG_GPS_LATITUDE))
                assertEquals(Color.WHITE, source.getPixel(320, 240))
            } finally { raster.recycle(); encoded.fill(0) }
            val undone = renderPhoto(source, emptyList())
            try { assertEquals(Color.WHITE, undone.getPixel(320, 240)) } finally { undone.recycle() }
        } finally { source.recycle() }
    }

    @Test fun reviewMovesTheCaptionWithItsImageAndRequiresConfirmation() {
        val batch = PhotoBatch(target, listOf(BatchPhoto(jpeg(Color.RED)), BatchPhoto(jpeg(Color.BLUE))))
        var sends = 0
        compose.setContent { MaterialTheme { PhotoBatchReview(batch, online = true, send = { sends++ }, close = {}) } }
        compose.onNodeWithText("Caption for photo 1").performScrollTo().performTextInput("red")
        compose.onNodeWithText("Move right").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("", "red"), batch.remaining.map { it.caption })
            assertEquals(0, sends)
        }
        compose.onNodeWithText("Send 2 photos").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, sends) }
        compose.onNodeWithText("Send now").performClick()
        compose.runOnIdle { assertEquals(1, sends); batch.clear() }
    }
}
