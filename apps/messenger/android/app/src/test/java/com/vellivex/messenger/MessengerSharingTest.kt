package com.vellivex.messenger

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerSharingTest {
    @Test fun onlyBoundedTextOrExplicitAttachmentsCanEnterComposer() {
        assertNull(checkedShareText(" ", 0))
        assertEquals("", checkedShareText("", 1))
        assertNull(checkedShareText("untrusted\u202Etxt", 0))
        assertNull(checkedShareText("x".repeat(4097), 0))
        assertEquals(2048, checkedShareText("é".repeat(2048), 0)?.length)
        assertNull(checkedShareText("é".repeat(2049), 0))
        assertNull(checkedShareText("x".repeat(1025), 1))
        assertNull(checkedShareText("", MAX_SHARED_STREAMS + 1))
    }

    @Test fun onlyExternalAuthoritiesAreEligibleForExplicitReadGrants() {
        val id = "com.vellivex.messenger.alpha"
        assertFalse(checkedShareAuthority(id, id))
        assertFalse(checkedShareAuthority("$id.provider", id))
        assertFalse(checkedShareAuthority("10@photos", id))
        assertFalse(checkedShareAuthority("photos%2Fmore", id))
        assertTrue(checkedShareAuthority("com.android.providers.media.documents", id))
    }

    @Test fun handoffExpiresAndStaysBoundToTheAccountAndChat() {
        val inbox = MessengerShares()
        val share = SharedContent("Draft", emptyList(), 500L)
        val target = RoutedShare("alice", "chat", share)
        inbox.routed = target
        assertTrue(target.matches("alice", "chat", 501L))
        assertFalse(target.matches("bob", "chat", 501L))
        assertFalse(target.matches("alice", "elsewhere", 501L))
        assertFalse(target.matches("alice", "chat", 499L))
        assertFalse(target.matches("alice", "chat", 300_501L))
        assertNull(target.next())
        inbox.clear()
        assertNull(inbox.routed)
        assertNull(inbox.pending)
    }

    @Test fun photoSelectionCoversEveryPixelAndClipsAtBounds() {
        assertEquals(PhotoChange(PhotoTool.Cover, 0, 4, 40, 80),
            changeArea(PhotoTool.Cover, 40, 80, 50f, 4.3f, -20f, 91f))
        assertEquals(PhotoChange(PhotoTool.Crop, 1, 3, 21, 17),
            changeArea(PhotoTool.Crop, 80, 80, 1.2f, 3.1f, 20.2f, 16.2f))
        assertNull(changeArea(PhotoTool.Crop, 80, 80, 1f, 2f, 1f, 17f))
        assertNull(changeArea(PhotoTool.Blur, 80, 80, 1f, 2f, Float.NaN, 17f))
    }

    @Test fun linkCardDoesNotRevealSpoilersOrConfuseCredentialsAndHostnames() {
        assertEquals("example.org", localSiteUri("Look https://example.org/a?q=hello")?.host)
        for (unsafe in listOf("file:///private", "https://example.org:123/path", "http://example.org",
            "https://good.org@evil.example", "https://example.org\\@bad.invalid", "https://127.0.0.1",
            "https://localhost", "https://xn--test.example", "|| hidden https://example.org ||",
            "https://example.org/\u202eabc", "https://example.org/%xx")) assertNull(unsafe, localSiteUri(unsafe))
    }

    @Test fun broadcastTargetsRequireDistinctVerifiedJoinedDirectRecipients() {
        val original = MessengerRoom("one", "One", "alice", MessengerMembership.Joined, true, true)
        val bob = original.copy(id = "two", title = "Two", peerId = "bob")
        val invalid = listOf(original.copy(id = "duplicate"), bob.copy(id = "bob-again"), original.copy(id = "self", peerId = "me"),
            original.copy(id = "group", isGroup = true, peerId = null), original.copy(id = "unverified", peerId = "other", peerVerified = false),
            original.copy(id = "plain", peerId = "plain", encrypted = false),
            original.copy(id = "pending", peerId = "pending", membership = MessengerMembership.Invited))
        val state = MessengerState(userId = "me", rooms = listOf(original, bob) + invalid, selectedRoomId = original.id)
        assertEquals(listOf(bob), additionalRecipients(state, original.id))
        assertFalse(original.isAdditionalRecipient(original.id))
    }

    @Test fun animatedStickerEncodingIsBoundedAndDeterministic() {
        assertEquals(24, chatStickers.map { it.label }.distinct().size)
        assertEquals(3, chatStickers.map { it.pack }.distinct().size)
        fun fixture() = stickerGif(32, 4) { frame, pixels ->
            for (i in pixels.indices) pixels[i] = if (i % 4 == frame) 0xff1188aa.toInt() else 0
        }
        val gif = fixture()
        assertArrayEquals(gif, fixture())
        assertEquals("GIF89a", gif.copyOfRange(0, 6).decodeToString())
        assertEquals(0x3b, gif.last().toInt())
        assertTrue(gif.size <= MAX_ATTACHMENT_BYTES)
        assertThrows(IllegalArgumentException::class.java) { stickerGif(512, 4) { _, _ -> } }
        assertThrows(IllegalArgumentException::class.java) { stickerGif(1, 60) { _, _ -> } }
    }
}
