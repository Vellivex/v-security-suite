package com.vellivex.messenger

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.Closeable
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.UUID
import javax.net.ssl.*
import javax.security.auth.x500.X500Principal

internal fun nearbyFingerprint(cert: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02X".format(it) }

/** TLS proves possession of both private keys. People authenticate the displayed certificate fingerprints in person. */
internal class NearbyIdentity private constructor(
    private val alias: String, val fingerprint: String, val context: SSLContext
) : Closeable {
    override fun close() = synchronized(active) {
        if (active.remove(alias)) runCatching { store().deleteEntry(alias) }
        Unit
    }

    companion object {
        private const val prefix = "vellivex_nearby_session_"
        private val active = mutableSetOf<String>()
        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        fun create(): NearbyIdentity = synchronized(active) {
            val keys = store()
            keys.aliases().toList().filter { it.startsWith(prefix) && it !in active }.forEach(keys::deleteEntry)
            val alias = prefix + UUID.randomUUID()
            try {
                val now = System.currentTimeMillis()
                val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    // Conscrypt hashes the TLS transcript before asking the non-exportable key to sign it.
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(X500Principal("CN=Vellivex Nearby"))
                    .setCertificateSerialNumber(BigInteger(128, SecureRandom()).add(BigInteger.ONE))
                    .setCertificateNotBefore(Date(now - 86_400_000L))
                    .setCertificateNotAfter(Date(now + 7 * 86_400_000L)).build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(spec); generateKeyPair()
                }
                val cert = keys.getCertificate(alias) as X509Certificate
                val key = keys.getKey(alias, null) as PrivateKey
                val manager = object : X509ExtendedKeyManager() {
                    fun accepts(type: String?) = type?.substringBefore('_') == "EC"
                    override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = if (accepts(type)) arrayOf(alias) else null
                    override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = getClientAliases(type, issuers)
                    override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
                        alias.takeIf { types?.any(::accepts) == true }
                    override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) = alias.takeIf { accepts(type) }
                    override fun chooseEngineClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) =
                        chooseClientAlias(types, issuers, null)
                    override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) =
                        chooseServerAlias(type, issuers, null)
                    override fun getCertificateChain(name: String?) = if (name == alias) arrayOf(cert) else null
                    override fun getPrivateKey(name: String?) = if (name == alias) key else null
                }
                val tls = SSLContext.getInstance("TLS")
                tls.init(arrayOf<KeyManager>(manager), arrayOf<TrustManager>(NearbyCertificates), SecureRandom())
                active.add(alias)
                NearbyIdentity(alias, nearbyFingerprint(cert), tls)
            } catch (failure: Exception) {
                keys.deleteEntry(alias)
                throw failure
            }
        }
    }
}

private object NearbyCertificates : X509TrustManager {
    private fun check(chain: Array<out X509Certificate>?) {
        val cert = chain?.singleOrNull() ?: throw CertificateException("Expected one nearby certificate")
        val key = cert.publicKey as? ECPublicKey ?: throw CertificateException("Expected an EC key")
        if (key.params.curve.field.fieldSize != 256 || cert.issuerX500Principal != cert.subjectX500Principal) {
            throw CertificateException("Unsupported nearby certificate")
        }
        cert.checkValidity()
        cert.verify(key)
    }
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private const val relayApplicationProtocol = "vellivex-nearby-relay/1"

internal fun secureNearbySocket(socket: SSLSocket, server: Boolean, advertiseRelay: Boolean = true): Boolean {
    socket.useClientMode = !server
    if (server) socket.needClientAuth = true
    socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
    val allowed = setOf("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384")
    socket.enabledCipherSuites = socket.supportedCipherSuites.filter { it in allowed }.toTypedArray()
    // ALPN is inside the authenticated TLS handshake. Legacy clients and older Android versions keep direct text.
    val offered = if (advertiseRelay && Build.VERSION.SDK_INT >= 29) {
        try {
            socket.sslParameters = socket.sslParameters.apply { applicationProtocols = arrayOf(relayApplicationProtocol) }
            true
        } catch (_: UnsupportedOperationException) { false }
    } else false
    socket.soTimeout = 12_000
    socket.startHandshake()
    socket.soTimeout = 0
    return if (offered && Build.VERSION.SDK_INT >= 29) {
        try { socket.applicationProtocol == relayApplicationProtocol } catch (_: UnsupportedOperationException) { false }
    } else false
}
