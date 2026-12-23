// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerProtectedMediaTest {
    private val server = "test.invalid"
    private val bytes = ByteArray(96) { it.toByte() }
    private val upload = MatrixMediaUpload.seal(bytes)
    private val expiry = requireNotNull(ChatExpiry.fromMillis(30_000))
    private fun file() = upload.fileAt("mxc://$server/synthetic")
    private fun meta(mime: String = "image/jpeg", voice: Boolean = false, name: String = "sample") =
        attachmentMetadata(name, mime, bytes.size.toLong(), voice, if (voice) 700 else null)
    private fun ordinary() = mediaContent(meta(), "caption", file())
    private fun once(m: MessengerAttachment = meta()) = viewOnceContent(m, file(), "A".repeat(43))
    private fun timed() = timedMediaContent(meta(), "caption", file(), expiry, server)
    private fun read(event: JSONObject, now: Long = 2000L) = parseProtectedMedia(event, 1000, server, now)
    private fun reject(event: JSONObject) {
        assertTrue(isProtectedMediaContent(event))
        assertNull(read(event))
    }

    @Test fun privateInnerMessageSupportsAllAttachmentKindsAndOrdinaryReceipts() {
        val types = listOf(meta(), meta("image/gif"), meta("video/mp4"), meta("audio/ogg"),
            meta("audio/mp4", true), meta("application/octet-stream"), meta("text/plain"), meta("application/pdf"))
        for (m in types) {
            val event = JSONObject(mediaContent(m, "caption", file()).toString())
            assertTrue(isProtectedMediaContent(event))
            val parsed = requireNotNull(read(event))
            assertNull(parsed.expiresAt)
            assertNull(parsed.media.ticket)
            assertFalse(parsed.profile || parsed.forwarded)
            assertEquals(m, parsed.media.meta)
            assertEquals("caption", parsed.media.caption)
            assertArrayEquals(bytes, parsed.media.file.decrypt(upload.bytes))
            assertTrue(isOrdinaryDeliveryMedia(event, server))
        }
        assertEquals("", requireNotNull(read(mediaContent(meta(), "", file()))).media.caption)
    }

    @Test fun separateCopiesAndForwardsHaveIndependentKeysAndVerifyBeforeDecryption() {
        val other = MatrixMediaUpload.seal(bytes)
        val first = ordinary()
        val forwarded = mediaContent(meta(), "caption", other.fileAt("mxc://$server/other")).put(FORWARDED_FIELD, true)
        assertNotEquals(first.getJSONObject("file").getJSONObject("key").getString("k"),
            forwarded.getJSONObject("file").getJSONObject("key").getString("k"))
        assertFalse(bytes.contentEquals(upload.bytes) || bytes.contentEquals(other.bytes))
        assertFalse(upload.bytes.contentEquals(other.bytes))
        val parsed = requireNotNull(read(forwarded))
        assertTrue(parsed.forwarded)
        assertTrue(forwarded.has(FORWARDED_FIELD))
        assertFalse(isOrdinaryDeliveryMedia(forwarded, server))
        assertArrayEquals(bytes, parsed.media.file.decrypt(other.bytes))
        for (bad in listOf(upload.bytes, other.bytes.copyOf(10), other.bytes + 1,
            other.bytes.clone().also { it[0] = it[0].inc() })) {
            assertThrows(IllegalStateException::class.java) { parsed.media.file.decrypt(bad) }
        }
    }

    @Test fun onlyTheSentProfilePhotoFormatCanBeAProfileAndTextIsSeparate() {
        val photo = mediaContent(meta(name = "profile.jpg"), "profile", file()).put(PROFILE_SHARE_FIELD, true)
        val parsed = requireNotNull(read(photo))
        assertTrue(parsed.profile)
        assertFalse(parsed.forwarded)
        assertFalse(isOrdinaryDeliveryMedia(photo, server))
        reject(ordinary().put(PROFILE_SHARE_FIELD, true))
        reject(photo.put(FORWARDED_FIELD, true))
        reject(mediaContent(meta("image/png", name = "profile.jpg"), "label", file()).put(PROFILE_SHARE_FIELD, true))
        reject(ordinary().put(FORWARDED_FIELD, "true"))
        reject(ordinary().put(PROFILE_SHARE_FIELD, false))
        for (text in listOf(JSONObject().put("msgtype", "m.text").put("body", "profile"),
            timedTextContent("profile", expiry))) {
            text.put(PROFILE_SHARE_FIELD, true)
            assertFalse(isProtectedMediaContent(text))
            assertNull(read(text))
        }
    }

    @Test fun disappearingPhotosVoiceAndPrivateDocumentsNeverBecomePermanent() {
        for (m in listOf(meta(), meta("image/gif"), meta("video/mp4"), meta("audio/mp4", true),
            meta("text/plain"), meta("application/pdf"))) {
            val event = JSONObject(timedMediaContent(m, "caption", file(), expiry, server, forwarded = true).toString())
            assertTrue(isProtectedMediaContent(event))
            val parsed = requireNotNull(read(event, 30_999))
            assertTrue(parsed.forwarded)
            assertEquals(31_000L, parsed.expiresAt)
            assertEquals(m, parsed.media.meta)
            assertArrayEquals(bytes, parsed.media.file.decrypt(upload.bytes))
            assertNull(read(event, 31_000))
            assertNull(parseProtectedMedia(event, Long.MAX_VALUE, server, 0))
        }
        reject(timed().apply { getJSONObject(EXPIRY_FIELD).remove("media") })
        reject(timed().apply { getJSONObject(EXPIRY_FIELD).put("version", 1) })
        reject(timed().apply { getJSONObject(EXPIRY_FIELD).getJSONObject("media").put("m.mentions", JSONObject()) })
        reject(timed().put("file", file()))
        reject(timed().put(VIEW_ONCE_FIELD, once().getJSONObject(VIEW_ONCE_FIELD)))
    }

    @Test fun viewOnceKeepsOnlyTheTicketAndMediaWithoutCaptionsOrForwarding() {
        for (m in listOf(meta(), meta("video/mp4").copy(durationMillis = 1234))) {
            val event = JSONObject(once(m).toString())
            assertTrue(isProtectedMediaContent(event))
            val parsed = requireNotNull(read(event))
            assertTrue(parsed.media.meta.viewOnce)
            assertEquals("", parsed.media.caption)
            assertNotNull(parsed.media.ticket)
            assertEquals(m.durationMillis, parsed.media.meta.durationMillis)
            assertArrayEquals(bytes, parsed.media.file.decrypt(upload.bytes))
            assertFalse(parsed.forwarded || parsed.profile)
        }
        for (key in listOf("filename", "file", "m.mentions", FORWARDED_FIELD, PROFILE_SHARE_FIELD, EXPIRY_FIELD))
            reject(once().put(key, true))
        for ((key, value) in listOf("size" to "1", "size" to 1.5, "size" to 0, "duration" to "10",
            "duration" to 0, "mimetype" to "IMAGE/PNG", "mimetype" to "audio/mp4", "extra" to true,
            "seed" to "invalid", "epoch" to "invalid", "version" to 1)) {
            reject(once().apply { getJSONObject(VIEW_ONCE_FIELD).put(key, value) })
        }
    }

    @Test fun malformedFilesAndPlaintextPreviewUrlsAreRejectedOnEveryPath() {
        val mutations = listOf<(JSONObject) -> Unit>(
            { it.put("url", "mxc://foreign.invalid/id") }, { it.put("url", "mxc://$server/../file") },
            { it.put("url", "https://$server/id") }, { it.put("thumbnail_url", "mxc://$server/other") },
            { it.put("v", "v1") }, { it.put("iv", "A".repeat(21) + "B") },
            { it.getJSONObject("key").put("ext", "true") }, { it.getJSONObject("key").put("alg", "other") },
            { it.getJSONObject("key").put("k", "short") }, { it.getJSONObject("key").put("extra", true) },
            { it.getJSONObject("hashes").put("sha256", "A".repeat(42) + "B") }, { it.remove("hashes") },
        )
        for (mutate in mutations) {
            reject(ordinary().apply { mutate(getJSONObject("file")) })
            reject(timed().apply { mutate(getJSONObject(EXPIRY_FIELD).getJSONObject("media").getJSONObject("file")) })
            reject(once().apply { mutate(getJSONObject(VIEW_ONCE_FIELD).getJSONObject("file")) })
        }
        for (key in listOf("url", "thumbnail_url", "thumbnail_file", "m.mentions", "m.relates_to")) {
            reject(ordinary().put(key, "mxc://$server/other"))
            reject(ordinary().apply { getJSONObject("info").put(key, "mxc://$server/other") })
        }
        reject(JSONObject().put("msgtype", "m.image").put("body", "unprotected URL").put("url", "mxc://$server/id"))
        reject(JSONObject().put("msgtype", "m.text").put("body", "caption").put("file", file()))
    }

    @Test fun sizeCaptionAndVoiceMetadataAreStrictlyBounded() {
        for (n in listOf(0, -1, "1", 1.5, MAX_ATTACHMENT_BYTES + 1)) {
            reject(ordinary().apply { getJSONObject("info").put("size", n) })
            reject(once().apply { getJSONObject(VIEW_ONCE_FIELD).put("size", n) })
        }
        assertNotNull(read(ordinary().apply { getJSONObject("info").put("size", MAX_ATTACHMENT_BYTES) }))
        assertNotNull(read(ordinary().put("body", "é".repeat(512))))
        reject(ordinary().put("body", "é".repeat(513)))
        reject(ordinary().put("filename", "../private.jpg"))
        reject(ordinary().put("msgtype", "m.video"))
        reject(mediaContent(meta("audio/ogg", true), "", file()).apply {
            getJSONObject("org.matrix.msc1767.audio").put("duration", 999)
        })
        assertNull(parseProtectedMedia(ordinary(), 0, server, 0))
        assertNull(parseProtectedMedia(ordinary(), 1, server, -1))
    }
}
