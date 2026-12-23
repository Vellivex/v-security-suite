// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerProtectedMediaDeviceTest {
    @Test fun automaticSessionKeepsMediaMetadataAndKeysInsideAuthenticatedMessages() {
        val (sender, receiver) = pairedAutomaticSessions("@left:test", "@right:test", "!chat:test")
        val now = 1_800_000_001_000L
        val caption = "Private caption"
        val bytes = ByteArray(96) { it.toByte() }
        val types = listOf("image/jpeg", "image/gif", "video/mp4", "audio/ogg", "audio/mp4",
            "application/octet-stream", "application/pdf", "image/png", "image/jpeg")
        for ((index, mime) in types.withIndex()) {
            val media = MatrixMediaUpload.seal(bytes)
            val file = media.fileAt("mxc://test/private-file-$index")
            val name = if (index == 8) "profile.jpg" else "private-file-$index"
            val meta = attachmentMetadata(name, mime, bytes.size.toLong(), index == 4, if (index == 4) 450 else null)
            val expiry = if (index == 6) now + ChatExpiry.Hour.millis else Long.MAX_VALUE
            val content = when (index) {
                1 -> mediaContent(meta, caption, file).put(FORWARDED_FIELD, true)
                6 -> timedMediaContent(meta, caption, file, ChatExpiry.Hour, "test")
                7 -> viewOnceContent(meta, file, "A".repeat(43))
                8 -> mediaContent(meta, caption, file).put(PROFILE_SHARE_FIELD, true)
                else -> mediaContent(meta, caption, file)
            }
            val sealed = sender.seal(content, now, expiry)
            val wire = sealed.content()
            for (privateValue in listOf(caption, name, mime, file.getString("url"), file.getJSONObject("key").getString("k"),
                file.getJSONObject("hashes").getString("sha256"))) assertFalse(wire.contains(privateValue))
            assertFalse(isProtectedMediaContent(JSONObject(wire)))
            sender.delivered(sealed)
            val event = AutomaticEvent(requireNotNull(AutomaticPacket.read(JSONObject(wire))), "$" + index, now,
                Long.MAX_VALUE, false)
            receiver.ingest(listOf(event), now)
            val clear = requireNotNull(receiver.clear(event, now))
            val opened = requireNotNull(parseProtectedMedia(clear, now, "test", now))
            assertEquals(meta.kind, opened.media.meta.kind)
            assertEquals(index == 1, opened.forwarded)
            assertEquals(index == 7, opened.media.meta.viewOnce)
            assertEquals(index == 8, opened.profile)
            assertArrayEquals(bytes, opened.media.file.decrypt(media.bytes))
            if (index == 6) {
                assertEquals(expiry, opened.expiresAt)
                assertNull(receiver.clear(event, expiry))
            }
        }
    }
}
