package com.vellivex.messenger

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerCipherRelayTest {
    private fun encoded(size: Int) = Base64.encodeToString(ByteArray(size), Base64.NO_WRAP)
    private val envelope get() = JSONObject().put("type", "VCMESSAGE2").put("id", "0".repeat(32))
        .put("from", encoded(32)).put("to", encoded(32)).put("iv", encoded(12)).put("wrapped", encoded(384))
        .put("cipher", encoded(40)).put("signature", encoded(64)).toString()

    @Test fun acceptsOnlyPublicTransfersAndReassemblesOutOfOrder() {
        val value = envelope
        assertTrue(MessengerCipherRelay.isPackage(value))
        assertFalse(MessengerCipherRelay.isPackage(value.replace("\"VCMESSAGE2\"", "\"VCVAULT2\"")))
        assertFalse(MessengerCipherRelay.isPackage(value.replaceFirst("{", "{\"private\":true,")))
        assertFalse(MessengerCipherRelay.isPackage(value.replaceFirst("{", "{\"id\":\"hidden\",")))
        assertFalse(MessengerCipherRelay.isPackage(value + " private note"))
        assertFalse(MessengerCipherRelay.isPackage("arbitrary cleartext"))
        val item = MessengerCipherRelay.inspect(value)
        assertFalse(item.isCard)
        val collector = MessengerCipherRelay.Collector()
        val received = item.frames.reversed().mapIndexed { i, s -> collector.add(s, i.toLong()) }.last()
        assertEquals(item.text, received?.text)
        val damaged = item.frames.map { it.replace(it.split('|')[1], "0".repeat(64)) }
        val test = MessengerCipherRelay.Collector()
        assertTrue(runCatching { damaged.forEach { test.add(it, 0) } }.isFailure)
    }

    @Test fun offlineReceiptSurvivesReopenAndIsRemovedWithSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "hardened-" + UUID.randomUUID()
        val sessions = MessengerSessionStore(context, namespace)
        val issuer = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val user = "@fixture:example.test"
        fun access() = MessengerHardenedAccess(context, namespace) { issuer.public.encoded }
        val now = System.currentTimeMillis() / 1000L
        val claims = "${HardenedReceipt.SKU}\n$user\n$now\n${now + 3600}"
        val b64 = java.util.Base64.getUrlEncoder().withoutPadding()
        val prefix = "VXH1." + b64.encodeToString(claims.encodeToByteArray())
        val bytes = Signature.getInstance("SHA256withECDSA").apply { initSign(issuer.private); update(prefix.encodeToByteArray()) }.sign()
        val ticket = prefix + "." + b64.encodeToString(bytes)
        val session = sessions.newSession(Session(accessToken = "test", refreshToken = null, userId = user,
            deviceId = "QA", homeserverUrl = "https://example.test", oauthData = null, slidingSyncVersion = SlidingSyncVersion.NATIVE))
        try {
            sessions.write(session)
            val dir = sessions.sdkDirectory(session)
            dir.resolve("matrix-sdk-crypto.sqlite3").writeBytes(byteArrayOf(1))
            assertFalse(access().accept(user, ticket, "different-session"))
            assertNull(access().validUntil(user))
            assertTrue(access().accept(user, ticket, session.storeId))
            assertFalse(access().accept(user, ticket, "different-session"))
            assertEquals(now + 3600, access().validUntil(user))
            assertNull(access().validUntil("@other:example.test"))
            val cache = dir.resolve("hardened-receipt.gcm")
            val sealed = cache.readBytes()
            assertFalse(sealed.decodeToString().contains("VXH1."))
            sealed[sealed.lastIndex] = (sealed.last().toInt() xor 1).toByte()
            cache.writeBytes(sealed)
            assertNull(access().validUntil(user))
            assertTrue(access().accept(user, ticket))
            sessions.clear()
            assertFalse(cache.exists())
            assertNull(access().validUntil(user))
        } finally {
            session.storeKey.fill(0)
            sessions.clear()
        }
    }
}
