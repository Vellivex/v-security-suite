package com.vellivex.messenger

import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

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
        if (fields.groupValues[2] !in allowedHosts) return null
        val port = fields.groupValues[3]
        if (port.isNotEmpty() && (port.toIntOrNull() ?: 0) !in 1..65535) return null
        valid += url
    }
    return JSONObject().put("urls", JSONArray(valid.toList())).put("username", name).put("credential", password)
}

private val turnAddress = Regex("""(turns?):([a-z0-9.-]{1,253}|\[::1\])(?::([0-9]{1,5}))?(?:\?transport=(udp|tcp))?""")
