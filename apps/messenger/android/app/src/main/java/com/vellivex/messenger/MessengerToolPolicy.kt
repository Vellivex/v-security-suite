package com.vellivex.messenger

import java.net.URI

private const val SITE = "www.vellivex.com"
private const val BROKER = "call.vellivex.com"
private const val CHALLENGE = "challenges.cloudflare.com"

/** List only reviewed entry points. An offline Cipher Vault never runs on the online relay. */
internal enum class HardenedTool(val title: String, val host: String? = null, val path: String = "/") {
    CipherScanner("V Cipher · live QR scanner", SITE, "/apps/cipher/relay"),
    Vault("VVault · passphrase text encryption"),
    Relay("VRelay · share VVault ciphertext"),
    Guard("VGuard · Android app network controls"),
    Mail("VMail · disposable inbox", SITE, "/apps/mail"),
    Number("VNumber · public SMS inboxes", SITE, "/apps/sms"),
    Call("Vellivex Call", BROKER, "/call.html"),
    Phone("VPhone", "vphone.vellivex.com"),
    Decoy("VDecoy", "vdecoy.vellivex.com"),
    Key("VKey", "vkey.vellivex.com"),
    PrivatePhone("VPhone Private", "private.vellivex.com");

    val entryUrl: String get() = "https://${requireNotNull(host)}$path"

    private fun uri(url: String): URI? = try {
        URI(url).takeIf { it.scheme == "https" && it.rawUserInfo == null && it.host != null &&
            it.port in setOf(-1, 443) }
    } catch (_: IllegalArgumentException) { null } catch (_: java.net.URISyntaxException) { null }

    fun isToolDocument(url: String): Boolean {
        val uri = uri(url) ?: return false
        if (uri.host != host) return false
        val route = uri.rawPath.ifEmpty { "/" }
        return route == path || host == SITE && route == "$path/" ||
            this in setOf(Phone, Decoy) && route == "/index.html" ||
            this == PrivatePhone && route in setOf("/live", "/live/")
    }

    fun allowsDocument(url: String): Boolean {
        val uri = uri(url) ?: return false
        return host != null && (isToolDocument(url) || uri.host == BROKER && uri.rawPath == "/access" ||
            uri.host == host && uri.rawPath in setOf("/__access/start", "/__access/finish", "/__access/return"))
    }

    fun allowsResource(url: String): Boolean {
        val uri = uri(url) ?: return false
        if (host == null) return false
        if (uri.host == SITE) {
            val route = uri.normalize().path.trimEnd('/')
            if (route in setOf("/apps/cipher/vault", "/offline/cipher/vault")) return false
        }
        if (uri.host == CHALLENGE) return this == Mail
        if (uri.host == BROKER && uri.host != host) return uri.rawPath in setOf("/access", "/access-ui.js", "/access.css") ||
            uri.rawPath.startsWith("/api/app-access/")
        return uri.host == host
    }

    fun allowsFrame(url: String): Boolean =
        this == Mail && uri(url)?.host == CHALLENGE

    fun allowsMediaOrigin(origin: String, document: String): Boolean =
        uri(origin)?.let { it.host == host && it.rawQuery == null && it.rawFragment == null && it.rawPath in setOf("", "/") } == true &&
            isToolDocument(document)

    val audioCapture: Boolean get() = this == Call || this == Decoy
    val videoCapture: Boolean get() = this == CipherScanner
}
