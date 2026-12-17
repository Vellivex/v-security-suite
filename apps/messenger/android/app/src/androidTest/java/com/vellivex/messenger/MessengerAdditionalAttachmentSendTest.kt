package com.vellivex.messenger

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@SdkSuppress(minSdkVersion = 33)
@RunWith(AndroidJUnit4::class)
class MessengerAdditionalAttachmentSendTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun mediaAndFirstUsePermissionsReachPeerAfterOnePinUnlock() = runBlocking<Unit> {
        val fixture = localFixture()
        check(android.os.Build.HARDWARE in setOf("goldfish", "ranchu")) { "Use the virtual microphone fixture" }
        val pin = "536824"
        val lock = MessengerAppLockStore(context)
        check(!lock.enabled && !MessengerSessionStore(context, "default").exists()) { "Fresh synthetic device required" }
        val id = UUID.randomUUID().toString()
        val sender = (context.applicationContext as MessengerApplication).repository
        var peer = MatrixRepository(context, "media-send-$id")
        val resolver = context.contentResolver
        val rows = mutableListOf<Uri>()
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val photo = try {
            bitmap.eraseColor(android.graphics.Color.GREEN)
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally { bitmap.recycle() }
        val gif = Base64.decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==", Base64.DEFAULT)
        val video = context.noBackupFilesDir.resolve("media-open-fixture/video.mp4").readBytes()
        var enrolled = false
        try {
            fun addMedia(collection: Uri, name: String, mime: String, bytes: ByteArray) {
                val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }))
                rows += uri
                requireNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
                check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
            }
            val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
            addMedia(MediaStore.Images.Media.getContentUri(volume), "$id.png", "image/png", photo)
            addMedia(MediaStore.Images.Media.getContentUri(volume), "$id.gif", "image/gif", gif)
            addMedia(MediaStore.Video.Media.getContentUri(volume), "$id.mp4", "video/mp4", video)
            assertEquals("First-use gallery access must be reset for this test", PackageManager.PERMISSION_DENIED,
                context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES))
            for ((label, client) in listOf("sender" to sender, "reader" to peer)) {
                fixture.signIn(client, "$label-$id@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
                checkNotNull(withTimeoutOrNull(60_000) { client.state.first { it.recovery == MessengerRecovery.Ready } }) {
                    "$label timed out waiting for recovery readiness (last state ${client.state.value.recovery})"
                }
            }
            val room = directRoom(sender, peer)
            verifyPair(sender, peer, room)
            enrolled = lock.enroll(pin)
            assertTrue(enrolled)
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.onNodeWithTag("app_lock_pin").performTextReplacement(pin)
                compose.onNodeWithTag("app_lock_submit").performClick()
                compose.waitUntil(15_000) {
                    compose.onAllNodes(hasText("Write a message")).fetchSemanticsNodes().isNotEmpty()
                }

                suspend fun sendAndCheckPeer(stage: String, name: String, kind: MessengerAttachmentKind, expected: ByteArray? = null) {
                    expectUnlocked("Review attachment")
                    expectUnlocked(name, stage)
                    val send = hasText("Send attachment") and isEnabled()
                    compose.waitUntil("$stage waiting for Send to become enabled", 15_000) {
                        assertFalse("$stage requested the PIN before sending", hasTextNode("Messenger is locked"))
                        compose.onAllNodes(send).fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.onNode(send).performScrollTo().assertIsEnabled().performClick()
                    // The repository permits a 120 s upload, followed by the encrypted event send.
                    compose.waitUntil("$stage waiting for sender to finish", 150_000) {
                        assertFalse("$stage requested the PIN during sending", hasTextNode("Messenger is locked"))
                        val rejected = compose.onAllNodes(hasTestTag("attachment_notice")).fetchSemanticsNodes().isNotEmpty()
                        assertFalse("$stage showed an attachment error on the sender", rejected)
                        hasTextNode("Write a message")
                    }
                    val delivered = checkNotNull(withTimeoutOrNull(60_000) {
                        peer.state.first { state -> state.messages.any { !it.own && it.attachment?.name == name } }
                    }) { "$stage returned to chat on the sender, but the peer did not receive the attachment" }
                    val event = delivered.messages.single { !it.own && it.attachment?.name == name }
                    val attachment = requireNotNull(event.attachment)
                    assertEquals("$stage received the wrong attachment kind", kind, attachment.kind)
                    val received = requireNotNull(peer.readAttachment(room, event.id)) { "$stage could not decrypt or download the attachment" }
                    try {
                        if (expected != null) assertArrayEquals(expected, received)
                        else {
                            assertTrue("Empty recorded voice note", received.isNotEmpty())
                            assertTrue("Recorded voice note is unplayable", (inspectMessengerMediaDuration(received, attachment.mimeType) ?: 0) > 0)
                        }
                    } finally { received.fill(0) }
                    expectUnlocked("Write a message")
                }
                fun attach(action: String) {
                    expectUnlocked("Write a message")
                    compose.onNodeWithContentDescription("Attach media or file").performClick()
                    tap(action)
                }
                val gifQueries = listOf("wave", "grateful", "heart", "agree great", "negative",
                    "joke", "toast", "amazed", "congratulations", "moon")
                check(gifQueries.size == reactionGifs.size)
                for (query in gifQueries) {
                    val entry = matchingChatGifs(query).single()
                    attach("Search built-in GIFs")
                    expectUnlocked("Search built-in GIFs")
                    compose.onNode(hasSetTextAction()).performTextReplacement(query)
                    expectUnlocked(entry.label)
                    if (query != "wave") assertTrue(compose.onAllNodes(hasText("Hello")).fetchSemanticsNodes().isEmpty())
                    tap(entry.label)
                    val name = "${entry.file}.gif"
                    val original = context.assets.open("reaction-gifs/$name").use { it.readBytes() }
                    try { sendAndCheckPeer("Built-in GIF ${entry.label}", name, MessengerAttachmentKind.Gif, original) }
                    finally { original.fill(0) }
                }
                assertEquals("Built-in GIF search should not need gallery access", PackageManager.PERMISSION_DENIED,
                    context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES))

                attach("Photo")
                tap("Allow access to photos")
                allowInAndroid("gallery", "Allow all", "Allow full access", "Allow")
                tap("$id.png", "gallery photo")
                sendAndCheckPeer("Gallery photo", "$id.png", MessengerAttachmentKind.Image, photo)

                attach("GIF")
                expectUnlocked("Choose a GIF")
                tap("$id.gif", "gallery GIF")
                sendAndCheckPeer("Gallery GIF", "$id.gif", MessengerAttachmentKind.Gif, gif)

                instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.READ_MEDIA_VIDEO)
                attach("Short video")
                expectUnlocked("Choose a video")
                tap("$id.mp4", "gallery video")
                sendAndCheckPeer("Gallery video", "$id.mp4", MessengerAttachmentKind.Video, video)

                attach("Record voice note")
                assertEquals("First-use microphone permission must be reset for this test", PackageManager.PERMISSION_DENIED,
                    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
                tap("Allow microphone")
                allowInAndroid("microphone", "While using the app")
                tap("Record")
                expectUnlocked("Stop and review")
                delay(1_500) // Capture a decodable note from the emulator's private virtual input.
                tap("Stop and review")
                sendAndCheckPeer("Recorded voice note", "Voice note.m4a", MessengerAttachmentKind.Voice)
                val opened = mutableListOf<String>()
                for ((pick, name, original) in listOf(Triple("Photo", "$id.png", photo), Triple("Short video", "$id.mp4", video))) {
                    attach(pick)
                    tap(name)
                    tap("View once")
                    tap("Send attachment")
                    val kind = if (pick == "Photo") MessengerAttachmentKind.Image else MessengerAttachmentKind.Video
                    val event = requireNotNull(withTimeoutOrNull(60_000) {
                        peer.state.first { state -> state.messages.any { it.attachment?.viewOnce == true && it.attachment.kind == kind } }
                    }).messages.single { it.attachment?.viewOnce == true && it.attachment.kind == kind }
                    assertFalse(event.attachment!!.name.contains(id))
                    checkNotNull(withTimeoutOrNull(60_000) { sender.state.first { s -> s.messages.any { it.id == event.id && it.own } } })
                    assertTrue(sender.openViewOnce(room, event.id) == null)
                    assertTrue(peer.readAttachment(room, event.id) == null)
                    assertFalse(peer.forwardMessage(room, event.id, room))
                    val plaintext = requireNotNull(peer.openViewOnce(room, event.id))
                    try { assertArrayEquals(original, plaintext) } finally { plaintext.fill(0) }
                    assertTrue(peer.openViewOnce(room, event.id) == null)
                    opened += event.id
                    expectUnlocked("Write a message")
                }
                peer.close()
                peer = MatrixRepository(context, "media-send-$id")
                assertTrue(peer.restore())
                checkNotNull(withTimeoutOrNull(60_000) { peer.state.first { s -> s.rooms.any { it.id == room && it.peerVerified } } })
                assertTrue(peer.openRoom(room))
                checkNotNull(withTimeoutOrNull(60_000) {
                    peer.state.first { s -> opened.all { id -> s.messages.any { it.id == id && it.openedHere } } }
                })
                for (event in opened) assertTrue(peer.openViewOnce(room, event) == null)
                // A device whose local receipts are absent must still be refused by the live fixture's account ledger.
                peer.close()
                val store = MessengerSessionStore(context, "media-send-$id")
                val saved = requireNotNull(store.read())
                try {
                    val markers = requireNotNull(store.sdkDirectory(saved).listFiles { file -> file.name.startsWith("opened-") })
                    assertEquals(opened.size, markers.size)
                    markers.forEach { check(it.delete()) }
                } finally { saved.storeKey.fill(0) }
                peer = MatrixRepository(context, "media-send-$id")
                assertTrue(peer.restore())
                checkNotNull(withTimeoutOrNull(60_000) { peer.state.first { s -> s.rooms.any { it.id == room && it.peerVerified } } })
                assertTrue(peer.openRoom(room))
                checkNotNull(withTimeoutOrNull(60_000) {
                    peer.state.first { s -> opened.all { id -> s.messages.any { it.id == id && !it.openedHere } } }
                })
                for (event in opened) assertTrue(peer.openViewOnce(room, event) == null)
                assertTrue(peer.sendAttachment(room, "$id.png", "image/png", photo, viewOnce = true))
                expectUnlocked("Open once")
                tap("Open once")
                compose.waitUntil("private photo preview", 60_000) {
                    compose.onAllNodes(hasContentDescription("View-once photo")).fetchSemanticsNodes().isNotEmpty()
                }
                assertFalse(hasTextNode("Save a copy…"))
                tap("Close")
                expectUnlocked("Opened")
                assertFalse(hasTextNode("Open once"))
                assertTrue(lock.enabled)
            }
        } finally {
            rows.forEach { resolver.delete(it, null, null) }
            photo.fill(0)
            gif.fill(0)
            video.fill(0)
            if (enrolled) check(lock.disable(pin))
            try { sender.signOut() } finally {
                try { peer.close() } finally { MessengerSessionStore(context, "media-send-$id").clear() }
            }
        }
    }

    private fun hasTextNode(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun expectUnlocked(label: String, description: String = label) {
        compose.waitUntil("Waiting for $description", 15_000) { hasTextNode(label) || hasTextNode("Messenger is locked") }
        assertFalse("Messenger requested the PIN before showing $description", hasTextNode("Messenger is locked"))
    }

    private fun tap(label: String, description: String = label) {
        expectUnlocked(label, description)
        val node = compose.onNodeWithText(label)
        if (label == "Send attachment" || label == "View once") node.performScrollTo().assertIsDisplayed()
        node.performClick()
    }

    private fun allowInAndroid(permission: String, vararg labels: String) {
        val end = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < end) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root?.packageName?.toString()?.endsWith(".permissioncontroller") == true) {
                for (label in labels) {
                    if (root.findAccessibilityNodeInfosByText(label).any { button ->
                            val text = button.text?.toString() ?: return@any false
                            val matches = text.equals(label, ignoreCase = true) ||
                                (label == "Allow all" && text.startsWith("Allow all ", ignoreCase = true))
                            matches && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        }) return
                }
            }
            SystemClock.sleep(100)
        }
        throw AssertionError("Android did not offer $permission access in the permission controller")
    }
}
