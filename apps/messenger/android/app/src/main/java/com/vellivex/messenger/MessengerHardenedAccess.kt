package com.vellivex.messenger

import android.content.Context
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import org.json.JSONObject
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Receipt contents are signed by the entitlement service and bound to the exact Matrix account. */
internal object HardenedReceipt {
    const val SKU = "vellivex-messenger-hardened"
    const val MAX_LENGTH = 2048

    private data class Period(val issued: Long, val expiry: Long) {
        fun validAt(now: Long) = now >= issued && now < expiry
    }

    fun expiresAt(ticket: String, userId: String, publicKey: ByteArray, now: Long): Long? =
        verifiedPeriod(ticket, userId, publicKey)?.takeIf { it.validAt(now) }?.expiry

    // Only a refresh on the network worker may wait. Never advance the local
    // clock or relax the validity checks for offline access or PIN actions.
    fun awaitIssueTime(ticket: String, userId: String, publicKey: ByteArray, clock: () -> Long,
        pause: (Long) -> Unit = { Thread.sleep(it) }): Boolean {
        val period = verifiedPeriod(ticket, userId, publicKey) ?: return false
        val now = clock()
        if (period.validAt(now)) return true
        if (now <= 0L || now >= period.issued || period.issued - now > 2L) return false
        try {
            pause((period.issued - now) * 1000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return period.validAt(clock())
    }

    private fun verifiedPeriod(ticket: String, userId: String, publicKey: ByteArray): Period? = try {
        require(ticket.length in 1..MAX_LENGTH && matrixUserId(userId) == userId)
        val fields = ticket.split('.')
        require(fields.size == 3 && fields.first() == "VXH1")
        val payload = unpack(fields[1])
        val signature = unpack(fields[2])
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicKey)) as ECPublicKey
        val curve = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        require(key.params.order == curve.order && key.params.generator == curve.generator)
        val authenticated = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(key)
            update("VXH1.${fields[1]}".toByteArray(Charsets.US_ASCII))
        }.verify(signature)
        require(authenticated)
        val claims = payload.toString(Charsets.UTF_8).split('\n')
        require(claims.size == 4 && claims[0] == SKU && claims[1] == userId)
        fun timestamp(raw: String) = raw.toLong().also { require(it > 0 && it.toString() == raw) }
        val issued = timestamp(claims[2])
        val expiry = timestamp(claims[3])
        require(expiry > issued && expiry - issued <= 32L * 86400)
        Period(issued, expiry)
    } catch (_: Exception) { null }

    private fun unpack(text: String): ByteArray {
        val bytes = Base64.getUrlDecoder().decode(text)
        require(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == text)
        return bytes
    }
}

private fun readHardenedIssuer(context: Context): ByteArray? = try {
    context.assets.open("messenger-hardened-issuer.spki.b64").bufferedReader().use {
        Base64.getDecoder().decode(it.readText().trim())
    }
} catch (_: Exception) { null }

internal data class HardenedSubscriptionStatus(val state: String, val canManage: Boolean, val checkoutOpen: Boolean, val complimentary: Boolean)

internal class MessengerHardenedAccess(context: Context, namespace: String = "default",
    private val now: () -> Long = { System.currentTimeMillis() / 1000L },
    issuer: (Context) -> ByteArray? = ::readHardenedIssuer) {
    private val app = context.applicationContext
    private val sessions = MessengerSessionStore(app, namespace)
    private val sessionDirectory = File(app.noBackupFilesDir, "messenger/$namespace")
    private val issuerKey: ByteArray? by lazy { issuer(app) }

    val issuerConfigured: Boolean get() = issuerKey != null

    fun accept(userId: String, ticket: String, requestStoreId: String? = null): Boolean = withSession(userId, requestStoreId) { path, key ->
        val text = ticket.trim()
        requireNotNull(HardenedReceipt.expiresAt(text, userId, checkNotNull(issuerKey), now()))
        val cipher = Cipher.getInstance(ALGORITHM).apply { init(Cipher.ENCRYPT_MODE, key); updateAAD(aad(userId)) }
        check(cipher.iv.size == 12)
        val bytes = cipher.iv + cipher.doFinal(text.toByteArray(Charsets.US_ASCII))
        val open = path.startWrite()
        try {
            open.write(bytes)
            open.fd.sync()
            path.finishWrite(open)
        } catch (e: Exception) {
            path.failWrite(open)
            throw e
        }
        expiry(path, key, userId) != null
    } == true

    fun validUntil(userId: String): Long? = withSession(userId) { path, key -> expiry(path, key, userId) }

    /** Serialize a local, irreversible PIN decision with receipt replacement and revocation. */
    fun <T> withValidReceipt(userId: String, action: () -> T): T? = synchronized(lock) {
        if (validUntil(userId) == null) null else action()
    }

    /** Only the signed-in user can request checkout. A transient backend failure keeps a
     * previously verified, unexpired offline receipt usable. */
    fun refresh(userId: String): HardenedSubscriptionStatus {
        check(issuerConfigured)
        val (response, requestStoreId) = post(userId, "status")
        val state = response.getString("state")
        when (state) {
            "active" -> {
                val ticket = response.getString("entitlement").trim()
                check(HardenedReceipt.awaitIssueTime(ticket, userId, checkNotNull(issuerKey), now))
                check(accept(userId, ticket, requestStoreId))
            }
            "available", "pending" -> {
                check(withSession(userId, requestStoreId) { file, _ -> file.delete(); !file.baseFile.exists() } == true)
            }
            "unavailable" -> Unit
            else -> error("Unrecognised Hardened access status")
        }
        return HardenedSubscriptionStatus(state, response.optBoolean("can_manage"), response.optBoolean("checkout_open"),
            state == "active" && response.optBoolean("complimentary"))
    }

    fun checkout(userId: String): String = providerLink(userId, "checkout", "checkout.stripe.com", "/c/pay/")

    fun manageSubscription(userId: String): String = providerLink(userId, "portal", "billing.stripe.com", "/p/session/")

    private fun providerLink(userId: String, route: String, host: String, pathPrefix: String): String {
        check(issuerConfigured)
        return post(userId, route).body.getString("url").also { raw ->
            val url = URI(raw)
            require(raw.length <= 4096 && url.scheme == "https" && url.rawAuthority == host &&
                url.rawPath.startsWith(pathPrefix) && url.rawPath.length > pathPrefix.length)
        }
    }

    fun authorizeTool(userId: String, email: String, flow: MessengerToolFlow) {
        check(validUntil(userId) != null)
        val body = JSONObject().put("email", email).put("flow", flow.id).put("browser", flow.browser)
            .put("audience", "https://${requireNotNull(flow.tool.host)}").put("path", flow.tool.path)
        val proof = post(userId, "web-access", body).body.getString("proof")
        authorizeMessengerTool(proof)
    }

    private data class Reply(val body: JSONObject, val storeId: String)

    private fun post(userId: String, route: String, body: JSONObject = JSONObject()): Reply {
        val session = checkNotNull(sessions.read())
        try {
            require(userId == session.session.userId)
            val base = MessengerEmailAuth(app).checkedBaseUrl(session.session.homeserverUrl)
            val conn = URI("$base/_synapse/client/vellivex/hardened/$route").toURL().openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
                conn.requestMethod = "POST"
                conn.connectTimeout = 10_000
                conn.readTimeout = 20_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Authorization", "Bearer ${session.session.accessToken}")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                check(conn.responseCode == 200)
                return conn.inputStream.use { input ->
                    val buffer = ByteArray(4097)
                    var size = 0
                    while (size < buffer.size) {
                        val n = input.read(buffer, size, buffer.size - size)
                        if (n < 0) break
                        size += n
                    }
                    require(size in 1..4096)
                    Reply(JSONObject(buffer.decodeToString(endIndex = size)), session.storeId)
                }
            } finally { conn.disconnect() }
        } finally { session.storeKey.fill(0) }
    }

    private fun expiry(path: AtomicFile, key: SecretKeySpec, userId: String): Long? {
        val encoded = path.openRead().use { input ->
            val size = input.channel.size()
            require(size in 29L..(HardenedReceipt.MAX_LENGTH + 28L))
            ByteArray(size.toInt()).also { DataInputStream(input).readFully(it) }
        }
        val plain = Cipher.getInstance(ALGORITHM).run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encoded, 0, 12))
            updateAAD(aad(userId))
            doFinal(encoded, 12, encoded.size - 12)
        }
        return try {
            HardenedReceipt.expiresAt(plain.toString(Charsets.US_ASCII), userId, checkNotNull(issuerKey), now())
        } finally { plain.fill(0) }
    }

    /** The SDK store secret is random and device-protected. Domain separation derives a key
     * specifically for this receipt. Session sign-out/erasure removes its storage directory. */
    private fun <T> withSession(userId: String, requestStoreId: String? = null, action: (AtomicFile, SecretKeySpec) -> T): T? = try {
        synchronized(lock) {
            val saved = sessions.read() ?: return@synchronized null
            try {
                if (requestStoreId != null && saved.storeId != requestStoreId) return@synchronized null
                if (saved.session.userId != userId || !sessions.hasSdkStore(saved)) return@synchronized null
                val dir = File(sessionDirectory, saved.storeId)
                val path = AtomicFile(File(dir, "hardened-receipt.gcm"))
                val derived = Mac.getInstance("HmacSHA256").run {
                    init(SecretKeySpec(saved.storeKey, "HmacSHA256"))
                    doFinal("Vellivex Hardened receipt storage v1".toByteArray(Charsets.UTF_8))
                }
                try {
                    val result = action(path, SecretKeySpec(derived, "AES"))
                    val current = sessions.read()
                    val same = try { current?.storeId == saved.storeId && current.session.userId == userId }
                        finally { current?.storeKey?.fill(0) }
                    if (!same) {
                        path.delete()
                        dir.delete() // Only succeeds if a concurrent sign-out already removed all other files.
                        null
                    } else result
                } finally { derived.fill(0) }
            } finally { saved.storeKey.fill(0) }
        }
    } catch (_: Exception) { null }

    private fun aad(userId: String) = "${HardenedReceipt.SKU}\n$userId".toByteArray(Charsets.UTF_8)
    private companion object { val lock = Any(); const val ALGORITHM = "AES/GCM/NoPadding" }
}
