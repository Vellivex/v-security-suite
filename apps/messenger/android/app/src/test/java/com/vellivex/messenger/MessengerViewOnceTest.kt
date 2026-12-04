package com.vellivex.messenger

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerViewOnceTest {
    @Test fun changedRoomAndCancelledReaderCannotSpendTheAccountGrant() = runBlocking {
        var claims = 0
        assertFalse(claimForCurrentView({ false }, { claims++; true }))
        val reader = launch {
            claimForCurrentView({ cancel(); true }, { claims++; true })
        }
        reader.join()
        assertTrue(reader.isCancelled)
        assertEquals(0, claims)
        assertTrue(claimForCurrentView({ true }, { claims++; true }))
        assertEquals(1, claims)
    }

    @Test fun encryptedPayloadHidesNamesAndCaptionsFromOlderClientsAndSearch() {
        val original = "fictional private image"
        val meta = attachmentMetadata("private-filename.png", "image/png", original.length.toLong(), false, null)
        val sealed = MatrixMediaUpload.seal(original.encodeToByteArray())
        val content = viewOnceContent(meta, sealed.fileAt("mxc://example.test/opaque"), "E".repeat(43))
        assertEquals("m.text", content.getString("msgtype"))
        assertEquals(VIEW_ONCE_FALLBACK, content.getString("body"))
        assertFalse(content.has("file"))
        assertFalse(content.toString().contains(meta.name))
        val parsed = requireNotNull(parseViewOnce(content, "example.test"))
        assertEquals("View-once photo", parsed.meta.name)
        assertTrue(parsed.meta.viewOnce)
        val ticket = requireNotNull(parsed.ticket)
        val claim = ticket.claimFor("@a:example.test")
        assertEquals(claim.getString("token"), ticket.claimFor("@a:example.test").getString("token"))
        assertNotEquals(claim.getString("token"), ticket.claimFor("@b:example.test").getString("token"))
        assertEquals(setOf("action", "epoch", "token"), claim.keys().asSequence().toSet())
        assertFalse(claim.toString().contains("example.test"))
        assertArrayEquals(original.encodeToByteArray(), parsed.file.decrypt(sealed.bytes))
        assertNull(parseViewOnce(content, "other.test"))
        val msg = MessengerMessage("event", "peer", "", 0, false, MessengerDelivery.Received, parsed.meta)
        assertFalse(msg.canForward())
        assertTrue(searchChatMessages(listOf(msg), "peer").isEmpty())
        val payload = content.getJSONObject(VIEW_ONCE_FIELD)
        payload.put("mimetype", "text/plain")
        assertNull(parseViewOnce(content, "example.test"))
        payload.put("mimetype", "video/mp4").put("version", 3)
        assertNull(parseViewOnce(content, "example.test"))
        assertNull(parseViewOnce(JSONObject(), "example.test"))
    }

    @Test fun independentReadersCommitOnlyOneOpeningAndSurviveRestart() {
        val dir = Files.createTempDirectory("view-once-test").toFile()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val jobs = List(12) { Callable { ViewOnceReceipts(dir).consume("room", "event") } }
            assertEquals(1, pool.invokeAll(jobs).count { it.get() })
            val restarted = ViewOnceReceipts(dir)
            assertTrue(restarted.contains("room", "event"))
            assertFalse(restarted.consume("room", "event"))
            assertFalse(restarted.contains("other", "event"))
            assertTrue(restarted.consume("room", "another"))
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }
}
