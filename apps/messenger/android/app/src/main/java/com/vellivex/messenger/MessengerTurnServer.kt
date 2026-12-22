package com.vellivex.messenger

import java.net.URI
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

// Exact authorised Stockholm host. Never include it in unauthenticated requests.
// The trial is separately metered and time limited by the relay firewall.
private const val TRIAL_HOST_SHA256 = "df0c6f26b374260a62b70623e35e23ba636fa5b17928d90c28db211e812c11c3"
private const val TRIAL_END = 1_798_761_600L

internal fun authorisedTrialTurn(url: String, homeserver: URI, now: Long, pin: String = TRIAL_HOST_SHA256): Boolean {
    if (now !in 1_797_897_600L until TRIAL_END || homeserver != URI("https://messenger.vellivex.com")) return false
    val host = Regex("""turn:(ec2-[0-9-]{7,15}\.eu-north-1\.compute\.amazonaws\.com):3478\?transport=(udp|tcp)""")
        .matchEntire(url)?.groupValues?.get(1) ?: return false
    val hash = MessageDigest.getInstance("SHA-256").digest(host.encodeToByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    return hash == pin
}

// Only the authenticated homeserver supplies these credentials. They stay in the local call.
internal fun callTurnServer(response: JSONObject, homeserver: URI, localFixture: Boolean,
    nowSeconds: Long = System.currentTimeMillis() / 1000): JSONObject? {
    val loopback = localFixture && homeserver.host in setOf("127.0.0.1", "[::1]")
    if (homeserver.scheme != "https" && !loopback) return null
    val ttl = response.opt("ttl") as? Number ?: return null
    if (ttl !is Int && ttl !is Long || ttl.toLong() !in 60..3600) return null
    val name = response.opt("username") as? String ?: return null
    val password = response.opt("password") as? String ?: return null
    if (name.length !in 3..256 || !name.all { it.code in 33..126 } ||
        password.length !in 16..256 || !password.all { it.code in 33..126 }) return null
    // Synapse's shared-secret mode puts the expiry first. A static username and password
    // cannot be distinguished by the response's advertised TTL alone.
    if (':' !in name) return null
    val expiry = name.substringBefore(':').toLongOrNull() ?: return null
    if (expiry !in (nowSeconds + 15)..(nowSeconds + ttl.toLong() + 90)) return null
    val urls = response.optJSONArray("uris") ?: return null
    if (urls.length() !in 1..8) return null
    val allowedHosts = if (loopback) setOf("127.0.0.1", "[::1]")
        else setOf(homeserver.host, "turn.vellivex.com")
    val valid = linkedSetOf<String>()
    for (i in 0 until urls.length()) {
        val url = urls.opt(i) as? String ?: return null
        val fields = turnAddress.matchEntire(url) ?: return null
        if (fields.groupValues[2] !in allowedHosts && !authorisedTrialTurn(url, homeserver, nowSeconds)) return null
        val port = fields.groupValues[3]
        if (port.isNotEmpty() && (port.toIntOrNull() ?: 0) !in 1..65535) return null
        valid += url
    }
    return JSONObject().put("urls", JSONArray(valid.toList())).put("username", name).put("credential", password)
}

private val turnAddress = Regex("""(turns?):([a-z0-9.-]{1,253}|\[::1\])(?::([0-9]{1,5}))?(?:\?transport=(udp|tcp))?""")
