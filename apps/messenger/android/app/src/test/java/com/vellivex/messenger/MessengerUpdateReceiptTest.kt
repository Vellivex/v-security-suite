package com.vellivex.messenger

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessengerUpdateReceiptTest {
    @get:Rule val temp = TemporaryFolder()
    private val data = ByteArray(1_000_000) { it.toByte() }
    private val pin = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private fun release(n: Int, hash: String = pin) = MessengerUpdate(n, data.size.toLong(), hash)
    private fun apk() = temp.newFile().apply { writeBytes(data) }

    @Test fun sameVersionRequiresTheExactInstalledBytes() {
        val file = apk()
        assertTrue(rememberVerifiedRelease(temp.root, 59, file, release(59)))
        file.writeBytes(data.apply { this[23]++ })
        assertFalse(release(59).matchesApk(file))
        assertThrows(IllegalArgumentException::class.java) {
            rememberVerifiedRelease(temp.root, 59, file, release(60))
        }
        file.writeBytes(byteArrayOf(1))
        assertFalse(release(59).matchesApk(file))
    }

    @Test fun firstOfferDoesNotClaimTheOlderFileWasVerified() {
        val file = apk()
        assertFalse(rememberVerifiedRelease(temp.root, 59, file, release(60)))
        assertFalse(rememberVerifiedRelease(temp.root, 59, file, release(60)))
        assertTrue(rememberVerifiedRelease(temp.root, 60, file, release(61)))
        assertTrue(rememberVerifiedRelease(temp.root, 61, file, release(61)))
    }

    @Test fun replayReplacementAndMalformedReceiptStayBlocked() {
        val file = apk()
        fun reject(offer: MessengerUpdate) = assertThrows(IllegalArgumentException::class.java) {
            rememberVerifiedRelease(temp.root, 59, file, offer)
        }
        reject(release(58))
        rememberVerifiedRelease(temp.root, 59, file, release(62))
        reject(release(61))
        reject(release(62, "0".repeat(64)))
        reject(MessengerUpdate(62, 1_000_001, pin))
        reject(release(63, "bad"))
        File(temp.root, "messenger-alpha-receipt-v1").writeText("torn record")
        reject(release(63))
    }
}
