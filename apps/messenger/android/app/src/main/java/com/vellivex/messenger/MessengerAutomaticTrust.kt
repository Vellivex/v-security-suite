// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import com.google.crypto.tink.subtle.Ed25519Verify
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.EventEncryptionInfo
import org.matrix.rustcomponents.sdk.ShieldState
import org.matrix.rustcomponents.sdk.UserIdentity
import uniffi.matrix_sdk_ui.TimelineEventShieldStateCode

internal fun automaticTrustRoom(peer: String) = "automatic-trust/" + protectedDigest(peer)

private fun matrixBytes(value: String, size: Int): ByteArray {
    require(value.length in ((size * 8 + 5) / 6)..((size + 2) / 3 * 4))
    val bytes = Base64.getDecoder().decode(value)
    require(bytes.size == size && (value == Base64.getEncoder().withoutPadding().encodeToString(bytes) ||
        value == Base64.getEncoder().encodeToString(bytes)))
    return bytes
}

private fun validMatrixKey(value: String?): Boolean = try {
    value != null && matrixBytes(value,32).any { it != 0.toByte() }
} catch (_: IllegalArgumentException) { false }

// Automatic first use is distinct from SAS verification. Neither a prior
// verification violation nor an earlier contact change can become first use.
internal fun automaticIdentityAccepted(identity: UserIdentity?, changed: Boolean = false,
    verifiedOnly: Boolean = false): Boolean =
    identity != null && automaticMasterAccepted(identity.masterKey(),identity.isVerified(),
        identity.wasPreviouslyVerified(),identity.hasVerificationViolation(),changed,verifiedOnly)

internal fun automaticMasterAccepted(master: String?, verified: Boolean, previouslyVerified: Boolean,
    violation: Boolean, changed: Boolean, verifiedOnly: Boolean = false): Boolean =
    !violation && !changed && (verified || (!verifiedOnly && !previouslyVerified)) && validMatrixKey(master)

// Matrix strict mode folds several problems into UNVERIFIED_IDENTITY. Normal
// mode distinguishes an unsigned device and a verification violation, so both
// independent SDK results must agree. Call only after the identity checks.
internal fun automaticShields(strict: ShieldState?, normal: ShieldState?, allowFirstContact: Boolean): Boolean =
    normal == ShieldState.None && (strict == ShieldState.None ||
        (allowFirstContact && strict is ShieldState.Red &&
            strict.code == TimelineEventShieldStateCode.UNVERIFIED_IDENTITY))

internal fun automaticOrigin(info: EventEncryptionInfo?, sender: String, allowFirstContact: Boolean): Boolean {
    if (info == null || matrixUserId(sender) != sender || info.senderId != sender) return false
    val device = info.senderDeviceId ?: return false
    return device.length in 1..256 && device.all { it.code in 33..126 } &&
        validMatrixKey(info.senderCurve25519Key) && !info.sessionId.isNullOrBlank() &&
        automaticShields(info.shieldStateStrict,info.shieldState,allowFirstContact)
}

// Matrix Canonical JSON (specification, Appendices, Signing JSON). Android
// JSONObject.toString() may escape '/' and does not guarantee sorted keys.
// Exclude signatures and unsigned only on the object being verified.
private fun compareCodePoints(a: String, b: String): Int {
    var i = 0
    while (i < a.length && i < b.length) {
        val left = a.codePointAt(i)
        val right = b.codePointAt(i)
        if (left != right) return left.compareTo(right)
        i += Character.charCount(left)
    }
    return a.length.compareTo(b.length)
}

private fun StringBuilder.matrixString(value: String) {
    append('"')
    for (c in value) when (c) {
        '"' -> append("\\\"")
        '\\' -> append("\\\\")
        '\b' -> append("\\b")
        '\t' -> append("\\t")
        '\n' -> append("\\n")
        '\u000c' -> append("\\f")
        '\r' -> append("\\r")
        else -> if (c.code < 32) append("\\u").append(c.code.toString(16).padStart(4,'0')) else append(c)
    }
    append('"')
}

private fun StringBuilder.matrixValue(value: Any, depth: Int) {
    require(depth <= 16 && length <= 65_536)
    when {
        value === JSONObject.NULL -> append("null")
        value is Boolean -> append(value)
        value is String -> matrixString(value)
        value is Int || value is Long -> {
            val number = (value as Number).toLong()
            require(number in -9_007_199_254_740_991L..9_007_199_254_740_991L)
            append(number)
        }
        value is JSONArray -> {
            append('[')
            for (i in 0 until value.length()) {
                if (i != 0) append(',')
                matrixValue(value.get(i),depth + 1)
            }
            append(']')
        }
        value is JSONObject -> {
            append('{')
            val keys = value.keys().asSequence().filterNot {
                depth == 0 && (it == "signatures" || it == "unsigned")
            }.sortedWith(::compareCodePoints)
            for ((index,key) in keys.withIndex()) {
                if (index != 0) append(',')
                matrixString(key)
                append(':')
                matrixValue(value.get(key),depth + 1)
            }
            append('}')
        }
        else -> error("Unsupported signed JSON")
    }
}

internal fun automaticSignedBytes(record: JSONObject): ByteArray =
    buildString { matrixValue(record,0) }.encodeToByteArray(throwOnInvalidSequence = true)
        .also { require(it.size <= 65_536) }

private fun signingKey(record: JSONObject, user: String, usage: String): String {
    require(record.get("user_id") == user)
    val purposes = record.getJSONArray("usage")
    require(purposes.length() == 1 && purposes.get(0) == usage)
    val keys = record.getJSONObject("keys")
    require(keys.length() == 1)
    val name = keys.keys().next()
    val key = keys.get(name) as String
    require(validMatrixKey(key) && name == "ed25519:" + key.trimEnd('='))
    return key
}

private fun verifyMatrixSignature(record: JSONObject, user: String, keyId: String, key: String,
    bytes: ByteArray = automaticSignedBytes(record)) {
    val signatures = record.getJSONObject("signatures").getJSONObject(user)
    val signature = matrixBytes(signatures.get("ed25519:$keyId") as String,64)
    Ed25519Verify(matrixBytes(key,32)).verify(signature,bytes)
}

// The caller separately matches every master key against the SDK contact
// fingerprint and requires the own account to be verified. Validate the public
// master -> self-signing -> device chain, plus the device's own signature.
// A /keys/query response alone cannot authorize a new master or replacement.
internal fun requireAutomaticDeviceSignatures(user: String, reply: JSONObject) {
    require(matrixUserId(user) == user)
    val master = signingKey(reply.getJSONObject("master_keys").getJSONObject(user),user,"master")
    val signer = reply.getJSONObject("self_signing_keys").getJSONObject(user)
    val selfSigning = signingKey(signer,user,"self_signing")
    require(master.trimEnd('=') != selfSigning.trimEnd('='))
    verifyMatrixSignature(signer,user,master.trimEnd('='),master)
    val devices = reply.getJSONObject("device_keys").getJSONObject(user)
    require(devices.length() == 1)
    val id = devices.keys().next()
    require(id.length in 1..256 && id.all { it.code in 33..126 } && id != selfSigning.trimEnd('='))
    val device = devices.getJSONObject(id)
    require(device.get("user_id") == user && device.get("device_id") == id &&
        (!device.has("dehydrated") || device.get("dehydrated") == false))
    val algorithms = device.getJSONArray("algorithms")
    val names = (0 until algorithms.length()).map { algorithms.get(it) as String }
    require("m.olm.v1.curve25519-aes-sha2" in names && "m.megolm.v1.aes-sha2" in names)
    val keys = device.getJSONObject("keys")
    val signing = keys.get("ed25519:$id") as String
    val curve = keys.get("curve25519:$id") as String
    require(validMatrixKey(signing) && validMatrixKey(curve) &&
        signing.trimEnd('=') != selfSigning.trimEnd('=') && signing.trimEnd('=') != master.trimEnd('='))
    val bytes = automaticSignedBytes(device)
    verifyMatrixSignature(device,user,selfSigning.trimEnd('='),selfSigning,bytes)
    verifyMatrixSignature(device,user,id,signing,bytes)
}
