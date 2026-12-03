package com.vellivex.messenger

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.util.Base64
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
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
        try {
            val gif = Base64.decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==", Base64.DEFAULT)
            requireNotNull(resolver.openOutputStream(entry)).use { it.write(gif) }
            resolver.update(entry, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            val selected = AtomicReference<Uri?>()
            compose.setContent { MaterialTheme { Column {
                MessengerAttachmentGallery(MessengerPick.Gif, selected::set, requestPermission = { error("Photo access already granted") })
            } } }
            compose.waitUntil(12_000) { compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(name).performClick()
            val picked = requireNotNull(selected.get())
            assertEquals(ContentUris.parseId(entry), ContentUris.parseId(picked))
            val attachment = readPickedMedia(context, picked, MessengerPick.Gif)
            try { assertEquals(name, attachment.name); assertEquals("image/gif", attachment.mime) }
            finally { attachment.bytes.fill(0) }
        } finally { resolver.delete(entry, null, null) }
    }
}
