package com.vellivex.messenger

import java.io.StringReader
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.HttpsURLConnection
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

internal enum class WorldSource(val label: String, val feed: String, val prefix: String) {
    UK("GOV.UK Emergency Alerts", "https://www.gov.uk/alerts/feed.atom", "/alerts/"),
    Defence("UK Ministry of Defence", "https://www.gov.uk/government/organisations/ministry-of-defence.atom", "/government/"),
    UN("UN News", "https://news.un.org/feed/subscribe/en/news/topic/peace-and-security/feed/rss.xml", "/en/story/");

    fun accepts(url: String): Boolean = runCatching {
        val uri = URI(url)
        url.length in 20..900 && uri.scheme == "https" && uri.rawAuthority == URI(feed).host &&
            uri.host == uri.rawAuthority && uri.rawFragment == null && uri.rawQuery == null &&
            uri.rawPath.startsWith(prefix) && uri.normalize() == uri &&
            uri.rawPath.matches(Regex("/[0-9a-zA-Z_/.-]+"))
    }.getOrDefault(false)
}

internal enum class WorldSignal(val label: String) {
    Bulletin("UK alert bulletin"), Stopped("Sending stopped"), Test("Test notice"),
    Nuclear("Nuclear topic · report"), Conflict("Russia and NATO · report"),
    Revision("Correction or withdrawal")
}

internal data class WorldStory(val source: WorldSource, val title: String, val url: String,
    val at: Long, val signal: WorldSignal, val fingerprint: String) {
    val notify get() = signal !in setOf(WorldSignal.Stopped, WorldSignal.Test)
}

private val corrections = Regex("""\b(corrected|correction|withdrawn|retraction|retracted|cancelled|false alarm)\b""")
private val nuclear = Regex("""\b(nuclear|atomic)\b""")
private val nato = Regex("""\b(nato|north atlantic treaty organi[sz]ation|article 5)\b""")
private val combat = Regex("""\b(attack\w*|strik\w*|struck|detonat\w*|missile\w*|weapon\w*|warhead\w*|bomb\w*|inva\w*|conflict\w*|clash\w*|war|force\w*|combat|article 5)\b""")
private val russia = Regex("""\b(russia\w*|moscow|kremlin)\b""")
private val testAlert = Regex("""\b(test|testing|exercise|drill)\b""")

internal fun worldSignal(source: WorldSource, body: String): WorldSignal? {
    val text = body.lowercase()
    if (source == WorldSource.UK) return when {
        testAlert.containsMatchIn(text) -> WorldSignal.Test
        "stopped:" in text || "stopped sending" in text -> WorldSignal.Stopped
        corrections.containsMatchIn(text) -> WorldSignal.Revision
        else -> WorldSignal.Bulletin
    }
    // These are discovery labels. A title cannot establish that an attack happened.
    val risk = nuclear.containsMatchIn(text)
    val rivalry = nato.containsMatchIn(text) && russia.containsMatchIn(text)
    return when {
        !risk && !rivalry -> null
        corrections.containsMatchIn(text) -> WorldSignal.Revision
        !combat.containsMatchIn(text) -> null
        risk -> WorldSignal.Nuclear
        else -> WorldSignal.Conflict
    }
}

private const val FEED_LIMIT = 384 * 1024
private const val FEED_AGE = 7L * 86400000L
private val spacing = Regex("""[\s\p{Z}\p{Cc}\p{Cf}]+""")
private fun worldTime(s: String) = runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }
    .recoverCatching { ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()

internal fun readWorldFeed(source: WorldSource, bytes: ByteArray, now: Long): List<WorldStory> {
    require(bytes.size in 1..FEED_LIMIT)
    val xml = bytes.decodeToString(throwOnInvalidSequence = true)
    // Supply a character reader. XML encodings cannot reinterpret the UTF-8 preflight.
    require('\u0000' !in xml && !xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true))
    val result = arrayListOf<WorldStory>()
    val atom = source != WorldSource.UN
    val handler = object : DefaultHandler() {
        var depth = 0
        var item = 0
        var total = 0
        val fields = hashMapOf<String, String>()
        val body = StringBuilder()
        override fun resolveEntity(publicId: String?, systemId: String?): InputSource = error("External document")
        override fun startElement(uri: String, local: String, qName: String, attrs: Attributes) {
            require(++depth <= 24)
            if (depth == 1) require(local == if (atom) "feed" else "rss")
            if ((atom && depth == 2 && local == "entry") || (!atom && depth == 3 && local == "item")) {
                require(++total <= 500)
                fields.clear()
                item = depth
            } else if (item != 0 && depth == item + 1) {
                body.clear()
                if (atom && local == "link" && (attrs.getValue("rel") ?: "alternate") == "alternate")
                    fields["article"] = attrs.getValue("href").orEmpty()
            }
        }
        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (item != 0 && depth > item && body.length < 12000) body.append(ch, start, minOf(length, 12000 - body.length))
        }
        override fun endElement(uri: String, local: String, qName: String) {
            if (item != 0 && depth == item + 1) fields[local] = spacing.replace(body, " ").trim()
            if (depth == item) {
                story()?.let { result.add(it) }
                item = 0
            }
            depth--
        }
        private fun story(): WorldStory? {
            val url = if (atom) fields["article"] else fields["guid"] ?: fields["link"]
            if (url == null || !source.accepts(url)) return null
            val title = fields["title"]?.takeIf { it.length in 1..400 && '<' !in it && '>' !in it } ?: return null
            val at = listOf("updated", "pubDate", "published").mapNotNull { fields[it]?.let(::worldTime) }.maxOrNull()
                ?: return null
            if (at > now + 300000L || at < now - FEED_AGE) return null
            val content = listOf("title", "description", "summary", "content").mapNotNull { fields[it] }.joinToString(" ")
            val signal = worldSignal(source, content) ?: return null
            val digest = MessageDigest.getInstance("SHA-256").digest("$url|$at|$content".encodeToByteArray())
            return WorldStory(source, title, url, at, signal, java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest))
        }
    }
    SAXParserFactory.newInstance().apply {
        isNamespaceAware = true
        isValidating = false
    }.newSAXParser().parse(InputSource(StringReader(xml)), handler)
    require(handler.total > 0)
    return result.sortedByDescending { it.at }.distinctBy { it.url }.take(30)
}

internal fun fetchWorldFeed(source: WorldSource): List<WorldStory> {
    val http = URL(source.feed).openConnection() as HttpsURLConnection
    try {
        http.instanceFollowRedirects = false
        http.useCaches = false
        http.connectTimeout = 6000
        http.readTimeout = 7500
        http.setRequestProperty("Accept", "application/atom+xml, application/rss+xml, application/xml, text/xml")
        http.setRequestProperty("User-Agent", "VellivexFeedReader/1")
        check(http.responseCode == 200 && http.contentLengthLong <= FEED_LIMIT)
        val input = http.inputStream.use { stream ->
            val out = java.io.ByteArrayOutputStream()
            val block = ByteArray(8192)
            val started = System.nanoTime()
            while (true) {
                check(System.nanoTime() - started < 18000000000L)
                val n = stream.read(block)
                if (n == -1) break
                check(n > 0 && out.size() + n <= FEED_LIMIT)
                out.write(block, 0, n)
            }
            out.toByteArray()
        }
        return readWorldFeed(source, input, System.currentTimeMillis())
    } finally { http.disconnect() }
}
