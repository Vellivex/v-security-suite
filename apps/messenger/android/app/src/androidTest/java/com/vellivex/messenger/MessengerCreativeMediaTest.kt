package com.vellivex.messenger

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerCreativeMediaTest {
    @Test fun aRotatedPhotoFlattensMultipleFreehandRectanglesInTheReviewedOrientation() {
        val original = Bitmap.createBitmap(128, 96, Bitmap.Config.ARGB_8888)
        original.eraseColor(Color.WHITE)
        for (x in 0 until 48) for (y in 48 until 96)
            original.setPixel(x, y, if ((x + y) % 2 == 0) Color.BLACK else Color.WHITE)
        val result = renderPhoto(original, listOf(
            PhotoChange(PhotoTool.Rotate, 0, 0, 0, 0),
            checkNotNull(changeArea(PhotoTool.Blur, 96, 128, 48f, 48f, 0f, 0f)),
            checkNotNull(changeArea(PhotoTool.Cover, 96, 128, 32f, 70f, 84f, 114f))))
        val edited = flattenedPhoto(result)
        val decoded = editorBitmap(edited.bytes)
        try {
            assertEquals(96, decoded.width)
            assertEquals(128, decoded.height)
            assertTrue(kotlin.math.abs(Color.red(decoded.getPixel(21, 21)) - Color.red(decoded.getPixel(22, 21))) < 12)
            assertTrue(Color.red(decoded.getPixel(56, 92)) < 10)
            assertTrue(Color.red(decoded.getPixel(85, 24)) > 240)
            assertEquals(Color.WHITE, original.getPixel(65, 66))
        } finally {
            edited.bytes.fill(0)
            decoded.recycle()
            result.recycle()
            original.recycle()
        }
    }

    @Test fun allBuiltInGifThumbnailsAreAnimatedOnSupportedAndroidVersions() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        for (gif in reactionGifs) {
            val artwork = gifArtwork(context, gif)
            assertTrue(artwork.intrinsicWidth > 0 && artwork.intrinsicHeight > 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                assertTrue(gif.file, artwork is android.graphics.drawable.AnimatedImageDrawable)
            }
        }
    }

    @Test fun coverAndCropAreFlattenedBeforeEncryption() {
        val original = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888)
        original.eraseColor(Color.WHITE)
        val edited = renderPhoto(original, listOf(PhotoChange(PhotoTool.Cover, 0, 0, 48, 64),
            PhotoChange(PhotoTool.Crop, 0, 0, 80, 64), PhotoChange(PhotoTool.Rotate, 0, 0, 0, 0)))
        val encoded = flattenedPhoto(edited)
        val copy = editorBitmap(encoded.bytes)
        try {
            assertEquals(Color.WHITE, original.getPixel(10, 10))
            assertEquals(64, copy.width)
            assertEquals(80, copy.height)
            assertTrue(Color.red(copy.getPixel(30, 24)) < 10)
            assertTrue(Color.red(copy.getPixel(30, 70)) > 240)
        } finally {
            original.recycle(); edited.recycle(); copy.recycle()
            encoded.bytes.fill(0)
        }
    }

    @Test fun bothStickerFormatsUseNativeInMemoryMedia() {
        for (animate in listOf(false, true)) {
            val sticker = stickerDraft(chatStickers.first(), animate)
            val frame = BitmapFactory.decodeByteArray(sticker.bytes, 0, sticker.bytes.size)
            try {
                assertNotNull(frame)
                assertEquals(if (animate) 192 else 512, frame?.width)
                assertEquals(if (animate) "image/gif" else "image/png", sticker.mime)
                assertTrue(sticker.bytes.size in 1..MAX_ATTACHMENT_BYTES)
            } finally { frame?.recycle(); sticker.bytes.fill(0) }
        }
    }

    @Test fun customStickerLabelsStayOutOfFilenames() {
        val mine = Sticker(MY_STICKERS, "Café / Tuesday", 5)
        for (animate in listOf(false, true)) {
            val file = stickerDraft(mine, animate)
            try {
                assertEquals(if (animate) "Sticker.gif" else "Sticker.png", file.name)
                val frame = BitmapFactory.decodeByteArray(file.bytes, 0, file.bytes.size)
                assertNotNull(frame)
                frame?.recycle()
            } finally { file.bytes.fill(0) }
        }
    }

    @Test fun multipleFilesAreReviewedOneAtATimeUntilReset() {
        val contents = SharedContent("caption", listOf(Uri.parse("content://photos/one"), Uri.parse("content://photos/two")))
        val state = MessengerPickerState()
        val first = RoutedShare("alice", "bob", contents)
        state.shares.routed = first
        val next = requireNotNull(first.next())
        assertEquals(1, next.index)
        assertEquals("content://photos/two", next.content.streams[next.index].toString())
        assertNull(next.next())
        state.clear()
        assertNull(state.shares.routed)
    }
}
