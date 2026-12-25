// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import com.google.crypto.tink.subtle.Ed25519Sign
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.matrix.rustcomponents.sdk.EventEncryptionInfo
import org.matrix.rustcomponents.sdk.ShieldState
import uniffi.matrix_sdk_ui.TimelineEventShieldStateCode

class MessengerAutomaticTrustTest {
    private val anna = "@anna:test"
    private val bob = "@bob:test"
    private val phone = "PHONE"
    private val key = protectedDigest("master")

    @Test fun noIdentityRegressionCanBecomeFirstUse() {
        assertTrue(automaticMasterAccepted(key,false,false,false,false))
        assertTrue(automaticMasterAccepted(key,true,true,false,false))
        assertFalse(automaticMasterAccepted(key,false,true,false,false))
        assertFalse(automaticMasterAccepted(key,true,true,true,false))
        assertFalse(automaticMasterAccepted(key,true,true,false,true))
        assertFalse(automaticMasterAccepted("invalid",false,false,false,false))
        assertFalse(automaticMasterAccepted(null,false,false,false,false))
        assertFalse(automaticIdentityAccepted(null))
    }

    @Test fun verifiedOnlyRequiresSdkTrustEvenForAStableFirstKey() {
        for (prior in listOf(true, false)) {
            assertFalse(automaticMasterAccepted(key, false, prior, false, false, verifiedOnly = true))
            assertTrue(automaticMasterAccepted(key, true, prior, false, false, verifiedOnly = true))
            assertFalse(automaticMasterAccepted(key, true, prior, false, true, verifiedOnly = true))
            assertFalse(automaticMasterAccepted(key, true, prior, true, false, verifiedOnly = true))
        }
        assertFalse(automaticMasterAccepted(null, true, true, false, false, verifiedOnly = true))
        assertFalse(automaticIdentityAccepted(null, verifiedOnly = true))
        assertTrue(automaticMasterAccepted(key, false, false, false, false))
    }

    @Test fun normalAndStrictShieldsMustBothPermitOrigin() {
        val clean = ShieldState.None
        val first = ShieldState.Red(TimelineEventShieldStateCode.UNVERIFIED_IDENTITY)
        assertTrue(automaticShields(clean,clean,false))
        assertTrue(automaticShields(first,clean,true))
        assertFalse(automaticShields(first,clean,false))
        assertFalse(automaticShields(first,null,true))
        assertFalse(automaticShields(null,clean,true))
        for (reason in TimelineEventShieldStateCode.entries) {
            val bad = ShieldState.Red(reason)
            assertFalse(automaticShields(first,bad,true))
            if (reason != TimelineEventShieldStateCode.UNVERIFIED_IDENTITY)
                assertFalse(automaticShields(bad,clean,true))
        }
        val event = EventEncryptionInfo(senderId = anna,senderDeviceId = phone,senderCurve25519Key = key,
            sessionId = "session",shieldStateStrict = first,shieldState = clean)
        assertTrue(automaticOrigin(event,anna,true))
        assertFalse(automaticOrigin(event,bob,true))
        assertFalse(automaticOrigin(event.copy(senderCurve25519Key = null),anna,true))
        assertFalse(automaticOrigin(event.copy(senderDeviceId = null),anna,true))
        assertFalse(automaticOrigin(event.copy(sessionId = null),anna,true))
    }

    @Test fun signedJsonUsesCodePointOrderShortestEscapesAndOnlyTopLevelExclusions() {
        val input = JSONObject().put("unsigned","remove").put("signatures","remove")
            .put("z","</test>\u0001\u000c\n").put("a",JSONArray().put(JSONObject.NULL).put(true).put(-10))
            .put("😀",2).put("\ue000",1).put("nested",JSONObject().put("unsigned","stay"))
        assertEquals("""{"a":[null,true,-10],"nested":{"unsigned":"stay"},"z":"</test>\u0001\f\n","":1,"😀":2}""",
            automaticSignedBytes(input).decodeToString())
        assertTrue(runCatching { automaticSignedBytes(JSONObject().put("n",1.25)) }.isFailure)
        assertTrue(runCatching { automaticSignedBytes(JSONObject().put("n",Long.MAX_VALUE)) }.isFailure)
        assertTrue(runCatching { automaticSignedBytes(JSONObject().put("n","\uD800")) }.isFailure)
    }

    private val encode = Base64.getEncoder().withoutPadding()
    private class Signing {
        val pair = Ed25519Sign.KeyPair.newKeyPair()
        val public = Base64.getEncoder().withoutPadding().encodeToString(pair.publicKey)
        fun record(user: String, usage: String) = JSONObject().put("user_id",user)
            .put("usage",JSONArray().put(usage)).put("keys",JSONObject().put("ed25519:$public",public))
    }

    private fun Signing.sign(record: JSONObject, user: String, id: String = public) {
        val signed = Ed25519Sign(pair.privateKey).sign(automaticSignedBytes(record))
        if (!record.has("signatures")) record.put("signatures",JSONObject().put(user,JSONObject()))
        record.getJSONObject("signatures").getJSONObject(user).put("ed25519:$id",encode.encodeToString(signed))
    }

    private fun createDirectory(): JSONObject {
        val masters = JSONObject()
        val signers = JSONObject()
        val devices = JSONObject()
        for (user in listOf(anna,bob)) {
            val master = Signing()
            val signer = Signing()
            val device = Signing()
            masters.put(user,master.record(user,"master"))
            val signed = signer.record(user,"self_signing")
            master.sign(signed,user)
            signers.put(user,signed)
            val d = JSONObject().put("device_id",phone).put("user_id",user)
                .put("algorithms",JSONArray().put("m.olm.v1.curve25519-aes-sha2").put("m.megolm.v1.aes-sha2"))
                .put("keys",JSONObject().put("ed25519:$phone",device.public)
                    .put("curve25519:$phone",protectedDigest("curve:$user").trimEnd('=')))
            signer.sign(d,user)
            device.sign(d,user,phone)
            d.put("unsigned",JSONObject().put("device_display_name","Synthetic"))
            devices.put(user,JSONObject().put(phone,d))
        }
        return JSONObject().put("device_keys",devices).put("self_signing_keys",signers).put("master_keys",masters)
    }

    @Test fun signedDirectoryAcceptsOnlyCurrentCrossSignedDeviceAndItsSelfSignature() {
        val directory = createDirectory()
        for (user in listOf(anna,bob)) requireAutomaticDeviceSignatures(user,directory)
        fun rejected(change: (JSONObject,JSONObject,JSONObject) -> Unit) {
            val copy = JSONObject(directory.toString())
            val devices = copy.getJSONObject("device_keys").getJSONObject(anna)
            val signer = copy.getJSONObject("self_signing_keys").getJSONObject(anna)
            change(devices,devices.getJSONObject(phone),signer)
            assertTrue(runCatching { requireAutomaticDeviceSignatures(anna,copy) }.isFailure)
        }
        rejected { _,d,_ -> d.getJSONObject("keys").put("curve25519:$phone",key) }
        rejected { _,d,_ -> d.getJSONObject("signatures").getJSONObject(anna).remove("ed25519:$phone") }
        rejected { _,d,_ -> d.put("signatures",JSONObject()) }
        rejected { _,_,s -> s.put("signatures",JSONObject()) }
        rejected { devices,d,_ -> devices.put("second",d) }
        rejected { _,d,_ -> d.put("user_id",bob) }
        rejected { _,d,_ -> d.put("device_id","other") }
    }

    @Test fun deviceAndMasterArePinnedAcrossRoomIds() {
        val directory = createDirectory()
        fun pair(room: String, master: String = key) = checkedProtectedPair(anna,phone,bob,room,master,directory)
        val first = pair("!group:test")
        val direct = pair("!dm:test")
        assertNotNull(first.continuity)
        assertEquals(first.continuity,direct.continuity)
        assertNotEquals(first.tag,direct.tag)
        assertNotEquals(first.continuity,pair("!group:test","new master").continuity)
        directory.getJSONObject("device_keys").getJSONObject(bob).getJSONObject(phone)
            .getJSONObject("keys").put("curve25519:$phone",protectedDigest("different device"))
        assertNotEquals(first.continuity,pair("!group:test").continuity)
        assertNotEquals(automaticTrustRoom(anna),automaticTrustRoom(bob))
    }
}
