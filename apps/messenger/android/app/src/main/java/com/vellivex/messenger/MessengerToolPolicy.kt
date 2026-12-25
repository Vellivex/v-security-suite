package com.vellivex.messenger

import java.net.URI

private const val SITE = "www.vellivex.com"
private const val BROKER = "call.vellivex.com"
private const val CHALLENGE = "challenges.cloudflare.com"
private val scannerResources = setOf(
    "/offline/cipher/relay", "/apps/vault/crypto.js", "/apps/cipher/protocol.js", "/apps/cipher/qr.js",
    "/apps/cipher/vendor/qrcodegen.js", "/apps/cipher/vendor/jsqr.js",
)

/** List only reviewed entry points. An offline Cipher Vault never runs on the online relay. */
internal enum class HardenedTool(val title: String, val host: String? = null, val path: String = "/") {
    CipherScanner("V Cipher · live QR scanner", SITE, "/apps/cipher/relay"),
    Vault("VVault · passphrase text encryption"),
    Relay("VRelay · share VVault ciphertext"),
    Guard("VGuard · scan this phone and manage the firewall"),
    Mail("VMail · disposable inbox", SITE, "/apps/mail"),
    Number("VNumber · public SMS inboxes", SITE, "/apps/sms"),
    Call("Vellivex Call", BROKER, "/call.html"),
    Phone("VPhone", "vphone.vellivex.com"),
    Decoy("VDecoy", "vdecoy.vellivex.com"),
    Key("VKey", "vkey.vellivex.com"),
    PrivatePhone("VPhone Private", "private.vellivex.com");

    val entryUrl: String get() = "https://${requireNotNull(host)}$path"
    val usesVaultFiles: Boolean get() = this == Vault || this == Relay

    private fun uri(url: String): URI? = try {
        URI(url).takeIf { it.scheme == "https" && it.rawUserInfo == null && it.host != null &&
            (it.rawAuthority == it.host || it.rawAuthority == "${it.host}:443") }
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
            if (host != SITE) return false
            // The scanner, public SMS and disposable inbox share an origin. Keep their
            // private API requests separate and never load the offline Vault document.
            val path = uri.rawPath
            if ('%' in path || ';' in path || "//" in path || uri.normalize().rawPath != path) return false
            val route = path.trimEnd('/')
            if (route.startsWith("/api/mail/") || route == "/api/mail") return this == Mail
            if (route == "/api/public-sms" || route == "/api/public-sms-extra") return this == Number
            if (route.startsWith("/offline/") || route.startsWith("/apps/"))
                return route == this.path || this == CipherScanner && route in scannerResources
        }
        if (uri.host == CHALLENGE) return this == Mail
        if (uri.host == BROKER && uri.host != host) return uri.rawPath in setOf("/access", "/access-ui.js", "/access.css") ||
            uri.rawPath.startsWith("/api/app-access/") && uri.normalize().rawPath == uri.rawPath &&
                '%' !in uri.rawPath && ';' !in uri.rawPath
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
