package com.vellivex.messenger

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.util.Base64
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 33)
class MessengerAttachmentGalleryTest {
    @get:Rule val photos = GrantPermissionRule.grant(Manifest.permission.READ_MEDIA_IMAGES)
    @get:Rule val compose = createComposeRule()

    @Test fun alreadyGrantedGifCanBeSelectedInsideTheVisibleMessengerWindow() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "gallery-${UUID.randomUUID()}.gif"
        val resolver = context.contentResolver
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val entry = requireNotNull(resolver.insert(images, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/gif")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        val showGallery = mutableStateOf(true)
        val disposed = AtomicBoolean()
        var contentMounted = false
        try {
            // A white pixel with a complete LZW end code, for the platform thumbnail decoder.
            val gif = Base64.decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAkwBADs=", Base64.DEFAULT)
            requireNotNull(resolver.openOutputStream(entry)).use { it.write(gif) }
            resolver.update(entry, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            val selected = AtomicReference<Uri?>()
            compose.setContent {
                MaterialTheme {
                    Column {
                        if (showGallery.value) {
                            DisposableEffect(Unit) { onDispose { disposed.set(true) } }
                            MessengerAttachmentGallery(MessengerPick.Gif, select = { uri ->
                                selected.set(uri)
                                showGallery.value = false
                            }, requestPermission = { error("Photo access already granted") })
                        } else Text("Review attachment")
                    }
                }
            }
            contentMounted = true
            // Exercise selection and dismissal both as soon as the filename is visible
            // and after the asynchronous thumbnail has replaced its placeholder.
            repeat(4) { pass ->
                if (pass != 0) compose.runOnIdle {
                    disposed.set(false)
                    selected.set(null)
                    showGallery.value = true
                }
                val tile = if (pass < 2) hasText(name) else hasText(name) and hasTestTag("gallery_thumbnail")
                compose.waitUntil(12_000) { compose.onAllNodes(tile).fetchSemanticsNodes().size == 1 }
                compose.onNodeWithText(name).assertIsDisplayed()
                val choose = pass % 2 == 0
                if (choose) compose.onNodeWithText(name).performClick()
                else compose.runOnIdle { showGallery.value = false }
                compose.onNodeWithText("Review attachment").assertIsDisplayed()
                compose.waitUntil(5_000) { disposed.get() }
                compose.onNodeWithText(name).assertDoesNotExist()
                if (choose) {
                    val picked = requireNotNull(selected.get())
                    assertEquals(ContentUris.parseId(entry), ContentUris.parseId(picked))
                    val attachment = readPickedMedia(context, picked, MessengerPick.Gif)
                    try { assertEquals(name, attachment.name); assertEquals("image/gif", attachment.mime) }
                    finally { attachment.bytes.fill(0) }
                } else assertNull(selected.get())
            }
        } finally {
            try {
                if (contentMounted && !disposed.get()) {
                    compose.runOnIdle { showGallery.value = false }
                    compose.waitUntil(5_000) { disposed.get() }
                }
            } finally { resolver.delete(entry, null, null) }
        }
    }
}
