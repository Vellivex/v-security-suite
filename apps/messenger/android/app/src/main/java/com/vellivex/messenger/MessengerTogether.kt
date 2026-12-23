package com.vellivex.messenger

import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

// Normal chat texts. Old clients can read every prompt, result and response.
// Nothing here can send, open a URL, schedule a job or contact a game service.
internal enum class TogetherKind(val title: String, val answers: List<String> = emptyList(), val turns: Int = 0) {
    Arm("Arm wrestling", turns = 5),
    Range("Target range", turns = 8),
    Goal("Penalty shootout", turns = 5),
    Call("Catch up", listOf("Free now", "Later today", "Another day")),
    Meet("Meet up", listOf("Going", "Maybe", "Can’t make it")),
    Task("Team task", listOf("I’ll take it", "Done", "Reopened")),
    Decide("Quick decision", listOf("Yes", "No", "Let’s talk"));
    val game get() = turns != 0
}

internal fun roundKey() = UUID.randomUUID().toString().replace("-", "").take(16)

internal fun togetherLabel(text: String) = text.isNotBlank() && text == text.trim() && text.length <= 100 &&
    text.none { it.isISOControl() || it in "\u061c\u200e\u200f" || it in '\u2028'..'\u202e' ||
        it in '\u2066'..'\u2069' || it == '|' || it == '\uFFFD' }

// The result belongs to the message author. A name in a body is never a player ID.
internal data class TogetherCard(
    val kind: TogetherKind, val key: String, val response: Boolean = false, val value: String,
) {
    val score get() = value.toIntOrNull() ?: 0
    fun body(): String {
        val line = if (response) "Reply" else if (kind.game) "Challenge" else "Invitation"
        val detail = if (kind.game) "$value / " + kind.turns * 100 + " points" else value
        return kind.title + " · " + line + "\n" + detail + "\nVX1 " + key
    }
    override fun toString() = "TogetherCard(private)"
}

private val keyShape = Regex("[0-9a-f]{16}")
internal fun togetherCard(text: String): TogetherCard? {
    if (text.length !in 25..180 || "\nVX1 " !in text) return null
    val lines = text.split('\n', limit = 4)
    if (lines.size != 3 || !lines[2].startsWith("VX1 ")) return null
    val key = lines[2].drop(4)
    if (!keyShape.matches(key)) return null
    val kind = TogetherKind.entries.firstOrNull { it.title == lines[0].substringBefore(" · ") } ?: return null
    val reply = lines[0].endsWith(" · Reply")
    val value = if (kind.game) lines[1].substringBefore(" / ") else lines[1]
    if (kind.game) {
        val points = value.toIntOrNull() ?: return null
        if (points !in 0..kind.turns * 100 || points.toString() != value) return null
    } else if (reply) {
        if (value !in kind.answers) return null
    } else if (!togetherLabel(value)) return null
    return TogetherCard(kind, key, reply, value).takeIf { it.body() == text }
}

internal fun MessengerMessage.togetherVisible() = !waitingForRead && openWindowMillis == 0L &&
    expiresAt == null && attachment == null && callInvite == null && !callRecord &&
    groupCallEvent == null && groupRequest == null && poll == null && location == null &&
    !edited && !forwarded && !openedHere && !text.contains("||") &&
    (delivery == MessengerDelivery.Received || delivery == MessengerDelivery.Sent) &&
    sender.isNotBlank() && id.isNotBlank() && text.isNotBlank() && text.length <= 4096 &&
    messengerTransferName(text) == null

internal data class TogetherEntry(val message: MessengerMessage, val card: TogetherCard) {
    override fun toString() = "TogetherEntry(private)"
}
internal class TogetherThread(val start: TogetherEntry, val results: List<TogetherEntry>) {
    val card get() = start.card
    val leaders get() = results.filter { it.card.score == results.maxOfOrNull { row -> row.card.score } }
    val status get() = when {
        card.kind.game && results.size == 1 -> "First score posted"
        card.kind.game -> (if (leaders.size > 1) "Draw" else "Leading") + " · " + results.maxOf { it.card.score } + " pts"
        card.kind == TogetherKind.Task -> results.lastOrNull()?.card?.value ?: "Open"
        else -> results.size.toString() + if (results.size == 1) " answer" else " answers"
    }
    val mine get() = results.firstOrNull { it.message.own }
    fun contains(id: String) = start.message.id == id || results.any { it.message.id == id }
}

// Current live timeline, in display order. A second invitation with the same
// key makes a round ambiguous. Never merge it or trust a reply as a new root.
internal fun togetherThreads(messages: List<MessengerMessage>): List<TogetherThread> {
    val grouped = messages.mapNotNull { msg ->
        if ("\nVX1 " !in msg.text || !msg.togetherVisible()) null else togetherCard(msg.text)?.let { TogetherEntry(msg, it) }
    }.distinctBy { it.message.id }.groupBy { it.card.key }
    return grouped.values.mapNotNull { rows ->
        val root = rows.singleOrNull { !it.card.response } ?: return@mapNotNull null
        val kind = root.card.kind
        val answers = rows.dropWhile { it !== root }.filter { it.card.kind == kind }
        val results = if (kind.game) answers.distinctBy { it.message.sender }.sortedByDescending { it.card.score }
            else answers.drop(1).asReversed().distinctBy { it.message.sender }.asReversed()
        TogetherThread(root, results)
    }.asReversed()
}

internal data class Aim(val x: Float, val y: Float, val radius: Float)

// Coordinates are normalised to a 3:2 board. Constant periods and a shared
// seed keep the courses independent of device speed, resolution and timezone.
internal fun challengeAim(kind: TogetherKind, key: String, turn: Int, ms: Long): Aim {
    val seed = key.hashCode() * 31 + turn * 7919
    val rng = java.util.Random(seed.toLong())
    fun swing(period: Float): Float {
        val phase = ((ms.coerceAtLeast(0) % period) / period + rng.nextFloat()) % 1f
        return 1f - abs(2f * phase - 1f)
    }
    return when (kind) {
        TogetherKind.Arm -> Aim(.08f + .84f * swing(1770f - 145f * turn), .8f, .14f)
        TogetherKind.Goal -> Aim(.19f + .62f * swing(2190f - 145f * turn), .43f, .105f)
        else -> Aim(.16f + .68f * rng.nextFloat(), .2f + .6f * rng.nextFloat(), .115f - turn * .004f)
    }
}

internal fun challengePoints(kind: TogetherKind, aim: Aim, x: Float, y: Float, ms: Long): Int {
    if (ms !in 0..4999 || !x.isFinite() || !y.isFinite() || x !in 0f..1f || y !in 0f..1f) return 0
    return when (kind) {
        TogetherKind.Arm -> (100f - abs(aim.x - .5f) * 300f).roundToInt().coerceIn(0, 100)
        TogetherKind.Range -> {
            val d = hypot(x - aim.x, (y - aim.y) / 1.5f) / aim.radius
            if (d > 1f) 0 else (100f - d * 65f - ms.coerceAtMost(3000) / 150f).roundToInt().coerceIn(0, 100)
        }
        TogetherKind.Goal -> {
            val edge = minOf(x - .1f, .9f - x, (y - .13f) / 1.5f, (.73f - y) / 1.5f)
            when {
                edge < 0f || abs(x - aim.x) <= aim.radius -> 0
                (x < .24f || x > .76f) && (y < .32f || y > .54f) -> 100
                else -> 65
            }
        }
        else -> 0
    }
}

internal fun localStamp(time: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm xxx", Locale.UK).withZone(zone).format(Instant.ofEpochMilli(time))

internal fun pounds(pence: Long) = "£" + (pence / 100) + "." + (pence % 100).toString().padStart(2, '0')
internal data class QuotePart(val label: String, val units: Int, val amount: Long) {
    val total get() = units * amount
    override fun toString() = "QuotePart(private)"
}

internal fun quotePart(label: String, count: String, price: String): QuotePart? {
    if (!togetherLabel(label.trim()) || !count.matches(Regex("[1-9][0-9]{0,3}")) ||
        !price.matches(Regex("[0-9]{1,6}(\\.[0-9]{1,2})?"))) return null
    val pennies = price.substringBefore('.').toLong() * 100 + price.substringAfter('.', "").padEnd(2, '0').toLong()
    return QuotePart(label.trim(), count.toInt(), pennies)
}

internal fun quoteText(items: List<QuotePart>): String? {
    if (items.size !in 1..8) return null
    return ("Estimate · GBP\n" + items.joinToString("\n") {
        it.label + " · " + it.units + " × " + pounds(it.amount) + " = " + pounds(it.total)
    } + "\nTotal " + pounds(items.sumOf { it.total }) + "\nPlease confirm the details or suggest changes.")
        .takeIf { it.encodeToByteArray().size <= 4096 }
}

private val trackingFields = setOf("gclid", "fbclid", "msclkid", "dclid", "mc_cid", "mc_eid", "igshid",
    "utm_source", "utm_medium", "utm_campaign", "utm_content", "utm_term", "utm_id", "utm_source_platform")
private val linkWord = Regex("""https?://[^\s<>"']{1,2048}""", RegexOption.IGNORE_CASE)

// Change only a URL whose entire query consists of recognised campaign fields.
// Preserve all ambiguous and mixed queries, user info, fragments and credentials.
internal fun cleanSharedText(text: String) = linkWord.replace(text) { match ->
    val word = match.value
    val url = word.trimEnd('.', ',', '!', ')', ']', ';')
    val uri = runCatching { URI(url) }.getOrNull()
    val fields = uri?.rawQuery?.split('&')
    if (uri?.host == null || uri.rawUserInfo != null || uri.rawFragment != null || fields.isNullOrEmpty() ||
        fields.any { '=' !in it || ';' in it || it.substringBefore('=').lowercase(Locale.ROOT) !in trackingFields } ||
        (match.range.first > 0 && !text[match.range.first - 1].isWhitespace()) ||
        (match.range.last + 1 < text.length && !text[match.range.last + 1].isWhitespace())) word
    else url.substringBefore('?') + word.drop(url.length)
}

private val contactMail = Regex("""[\p{L}0-9._%+\-]{1,64}@[\p{L}0-9.\-]{1,120}\.[\p{L}]{2,24}""")
private val contactNumber = Regex("""(?<!\w)\+?(?:[0-9][ ().\-]{0,3}){6,15}[0-9](?!\w)""")
internal fun maskContacts(text: String) =
    contactNumber.replace(contactMail.replace(text, "[email]"), "[number]")

internal fun readerText(text: String) = maskContacts(linkWord.replace(text, "[link]"))
    .replace(Regex("""[@#][^\s]{1,120}"""), "[handle]")

internal fun dataAmount(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> ((bytes + 1023) / 1024).toString() + " KiB"
    else -> String.format(Locale.UK, "%.1f MiB", bytes / 1048576.0)
}

internal fun suggestedContactName(): String {
    val colour = listOf("cobalt", "silver", "indigo", "azure", "slate", "jade", "amber", "mint", "opal", "coral").random()
    val thing = listOf("summit", "orbit", "harbour", "comet", "dune", "pine", "fern", "cloud", "lark", "cove").random()
    return colour + "_" + thing + "_" + roundKey().take(6)
}
