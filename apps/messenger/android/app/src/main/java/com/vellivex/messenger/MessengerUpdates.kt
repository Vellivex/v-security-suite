package com.vellivex.messenger

import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray

private const val PROJECT = "Vellivex/v-security-suite"
private const val RELEASE_LIST = "https://api.github.com/repos/$PROJECT/releases?per_page=20"
private const val MAX_METADATA = 512 * 1024
private val alphaTag = Regex("messenger-v0[.]1[.]0-alpha([1-9][0-9]{0,5})")
private val sha256 = Regex("sha256:[0-9a-f]{64}")

internal fun allowAlphaUpdates(appId: String, debug: Boolean): Boolean =
    !debug && appId == "com.vellivex.messenger.alpha"

internal class MessengerUpdate(val number: Int, val bytes: Long, val digest: String) {
    val tag get() = "messenger-v0.1.0-alpha$number"
    val file get() = "Vellivex-Messenger-0.1.0-alpha$number-universal.apk"
    val url get() = "https://github.com/$PROJECT/releases/download/$tag/$file"
    val notes get() = "https://github.com/$PROJECT/releases/tag/$tag"
}

// A release check is an invitation to the standard Android update flow. Never
// accept a redirect, HTML, a supplied external download URL or a silent install.
internal fun latestMessengerUpdate(body: String): MessengerUpdate {
    require(body.length <= MAX_METADATA)
    val list = JSONArray(body)
    require(list.length() in 1..20)
    val matching = (0 until list.length()).map { list.getJSONObject(it) }.mapNotNull { item ->
        val number = alphaTag.matchEntire(item.optString("tag_name"))?.groupValues?.get(1)?.toInt()
        if (number == null || item.opt("draft") != false || item.opt("prerelease") != true) null
        else number to item
    }
    val (version, release) = matching.maxBy { it.first }
    require(matching.count { it.first == version } == 1)
    // Older alpha metadata can appear in the release list. Never offer a
    // future binary if GitHub cannot confirm its tag and assets are locked.
    if (version > 56) require(release.opt("immutable") == true)
    require(release.getJSONObject("author").getString("login") == "github-actions[bot]")
    val assets = release.getJSONArray("assets")
    require(assets.length() == 1)
    val asset = assets.getJSONObject(0)
    val checksum = asset.getString("digest")
    require(sha256.matches(checksum))
    val rawSize = asset.get("size")
    require(rawSize is Int || rawSize is Long)
    val bytes = (rawSize as Number).toLong()
    require(bytes in 1_000_000L..500_000_000L)
    val update = MessengerUpdate(version, bytes, checksum.removePrefix("sha256:"))
    require(asset.optString("state") == "uploaded" &&
        asset.getJSONObject("uploader").getString("login") == "github-actions[bot]" &&
        asset.getString("name") == update.file && asset.getString("browser_download_url") == update.url &&
        release.getString("html_url") == update.notes)
    return update
}

internal fun updateCheckDue(now: Long, previous: Long): Boolean =
    now > 0 && (previous <= 0 || now < previous || now - previous >= 86_400_000L)

internal fun readMessengerReleases(): MessengerUpdate {
    val connection = URL(RELEASE_LIST).openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 7_000
        connection.readTimeout = 7_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
        require(connection.responseCode == 200)
        require(connection.contentLengthLong <= MAX_METADATA)
        return connection.inputStream.use { input ->
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                require(bytes.size() + count <= MAX_METADATA)
                bytes.write(buffer, 0, count)
            }
            latestMessengerUpdate(bytes.toByteArray().decodeToString(throwOnInvalidSequence = true))
        }
    } finally { connection.disconnect() }
}
