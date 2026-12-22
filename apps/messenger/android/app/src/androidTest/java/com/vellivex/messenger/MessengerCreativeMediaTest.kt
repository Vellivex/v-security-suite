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
