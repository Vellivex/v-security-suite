// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerPrivacyDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun messageAbsentUntilHeldAndRemovedOnRelease() {
        val hold = mutableStateOf(true)
        val secret = "synthetic private message"
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalHoldToRead provides hold.value) {
                    StyledChatText(secret)
                }
            }
        }
        compose.onNodeWithText(secret, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Hold to read").performTouchInput { click() }
        compose.onNodeWithText(secret, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Hold to read").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1500L)
        compose.onNodeWithText(secret).assertIsDisplayed()
        compose.onNodeWithText("Release to hide").performTouchInput { up() }
        compose.onNodeWithText(secret, useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { hold.value = false }
        compose.onNodeWithText(secret).assertIsDisplayed()
    }

    @Test fun holdOverridesNotificationPreviewsAndReplyUntilSwitchedOff() {
        val prefs = app.getSharedPreferences("message_alert_settings_privacyTest", Context.MODE_PRIVATE)
        val alerts = MessengerAlertPreferences(app, "privacyTest")
        try {
            assertTrue(prefs.edit().putBoolean("preview_unlocked", true).putBoolean("quick_replies", true).commit())
            assertTrue(alerts.previews && alerts.quickReplies)
            assertTrue(prefs.edit().putBoolean(HOLD_TO_READ, true).commit())
            assertFalse(alerts.previews)
            assertFalse(alerts.quickReplies)
            assertFalse(alerts.setQuickReplies(true))
            assertTrue(prefs.edit().remove(HOLD_TO_READ).commit())
            assertTrue(alerts.previews && alerts.quickReplies)
        } finally { prefs.edit().clear().commit() }
    }

    @Test fun checksAreReadableWithNoSubscriptionAndHoldRequiresAccess() {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MessengerPrivacyDashboard("@synthetic:test.invalid", false)
                }
            }
        }
        compose.onNodeWithText("Hold to read").assertIsNotEnabled()
        compose.onNodeWithText("Check screen and phone access").performScrollTo().performClick()
        compose.onNodeWithText("Screen capture").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Accessibility").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Clipboard").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Refresh checks").performScrollTo().performClick()
    }

    @Test fun copyIsSensitiveAndLockdownLeavesAnInterveningCopyAlone() {
        compose.setContent { Text("Clipboard test") }
        val clipboard = requireNotNull(app.getSystemService(ClipboardManager::class.java))
        compose.runOnIdle {
            val synthetic = "test-only-key"
            assertTrue(MessengerPrivateClipboard.copyRecovery(app, synthetic))
            assertEquals("Messenger", clipboard.primaryClipDescription?.label?.toString())
            val extras = requireNotNull(clipboard.primaryClipDescription?.extras)
            assertTrue(extras.getBoolean(PRIVATE_CLIP_SENSITIVE))
            assertFalse(extras.getString(PRIVATE_CLIP_MARKER).isNullOrBlank())
            val other = ClipData.newPlainText("test replacement", "test-only-replacement")
            clipboard.setPrimaryClip(other)
            MessengerPrivateClipboard.clearOwned(app)
            assertEquals("test replacement", clipboard.primaryClipDescription?.label?.toString())
            assertTrue(MessengerPrivateClipboard.copyRecovery(app, synthetic))
            MessengerPrivateClipboard.clearOwned(app)
            assertNull(clipboard.primaryClipDescription?.extras?.getString(PRIVATE_CLIP_MARKER))
        }
    }

    @Test fun textCopyDropsSourceMetadataAndRefusesAdditionalPayloads() {
        compose.setContent { Text("Private clipboard test") }
        val clipboard = requireNotNull(app.getSystemService(ClipboardManager::class.java))
        compose.runOnIdle {
            val text = "synthetic selection"
            val source = ClipData.newHtmlText("Private title", text, "<b>hidden HTML alternative</b>")
            source.description.extras = PersistableBundle().apply { putString("hidden.extra", "private") }
            try {
                assertTrue(MessengerPrivateClipboard.write(app, source))
                val copied = requireNotNull(clipboard.primaryClip)
                assertEquals("Messenger", copied.description.label.toString())
                assertEquals(text, copied.getItemAt(0).text.toString())
                assertNull(copied.getItemAt(0).htmlText)
                val extras = requireNotNull(copied.description.extras)
                assertTrue(extras.getBoolean(PRIVATE_CLIP_SENSITIVE))
                assertFalse(extras.containsKey("hidden.extra"))
                val token = requireNotNull(extras.getString(PRIVATE_CLIP_MARKER))
                assertNull(source.description.extras?.getString(PRIVATE_CLIP_MARKER))
                source.addItem(ClipData.Item("unrequested text"))
                assertFalse(MessengerPrivateClipboard.write(app, source))
                assertFalse(MessengerPrivateClipboard.write(app, ClipData.newIntent("test", Intent("test.invalid"))))
                assertEquals(token, clipboard.primaryClipDescription?.extras?.getString(PRIVATE_CLIP_MARKER))
            } finally { MessengerPrivateClipboard.clearOwned(app) }
        }
    }

    private fun sample(format: Bitmap.CompressFormat) = ByteArrayOutputStream().use { bytes ->
        val bitmap = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.GREEN)
            check(bitmap.compress(format, 100, bytes))
            bytes.toByteArray()
        } finally { bitmap.recycle() }
    }

    @Test fun disguisedJpegIsUprightAndContainsNoCameraOrLocationTags() {
        val file = File.createTempFile("privacy-synthetic", ".jpg", app.cacheDir)
        try {
            file.writeBytes(sample(Bitmap.CompressFormat.JPEG))
            ExifInterface(file.absolutePath).apply {
                setAttribute(ExifInterface.TAG_MODEL, "test-only-model")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE, "1/1,2/1,3/1")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            val original = file.readBytes()
            assertNotNull(ExifInterface(original.inputStream()).getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            val result = requireNotNull(privatePhotoDraft("photo.bin", "application/octet-stream", original))
            assertEquals("image/jpeg", result.mime)
            assertEquals("photo.jpg", result.name)
            val exif = ExifInterface(result.bytes.inputStream())
            assertNull(exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            assertNull(exif.getAttribute(ExifInterface.TAG_MODEL))
            val bitmap = requireNotNull(BitmapFactory.decodeByteArray(result.bytes, 0, result.bytes.size))
            try {
                assertEquals(32, bitmap.width)
                assertEquals(48, bitmap.height)
            } finally { bitmap.recycle() }
        } finally { file.delete() }
    }

    @Test fun pngTextAndTrailingDataRemovedAndBrokenImageCannotFallBackToOriginal() {
        val clean = sample(Bitmap.CompressFormat.PNG)
        val payload = "tEXtDescription\u0000private-test-text".encodeToByteArray()
        val extra = ByteArrayOutputStream().also { stream ->
            DataOutputStream(stream).use {
                it.writeInt(payload.size - 4)
                it.write(payload)
                it.writeInt(CRC32().apply { update(payload) }.value.toInt())
            }
        }.toByteArray()
        val dirty = clean.copyOfRange(0, 33) + extra + clean.copyOfRange(33, clean.size) + payload
        val result = requireNotNull(privatePhotoDraft("sample.png", "image/png", dirty))
        assertEquals("image/png", result.mime)
        assertEquals("sample.png", result.name)
        assertFalse(result.bytes.toString(Charsets.ISO_8859_1).contains("private-test-text"))
        assertArrayEquals(clean, result.bytes)
        assertTrue(runCatching { privatePhotoDraft("broken.png", "image/png", byteArrayOf(1, 2, 3)) }
            .exceptionOrNull() is MessengerFailure)
    }
}
