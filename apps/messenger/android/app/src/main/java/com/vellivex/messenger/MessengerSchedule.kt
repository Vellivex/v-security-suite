package com.vellivex.messenger

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal const val SCHEDULE_LIMIT = 64
private const val SCHEDULE_MAX_AGE = 24L * 60 * 60 * 1000

internal enum class OutboxStatus { Pending, Held, Unconfirmed }

/** Never expose a draft or its destination via logs, scheduler inputs or notifications. */
internal data class ScheduledText(
    val id: UUID,
    val room: String,
    val whenMillis: Long,
    val body: String,
    val audience: String,
    val expiry: ChatExpiry?,
    val defaultDuration: Long,
    val status: OutboxStatus = OutboxStatus.Pending,
    val sharedTimerId: String? = null,
) {
    override fun toString() = "ScheduledText(redacted)"

    fun canReschedule(now: Long) = status == OutboxStatus.Pending && now - whenMillis < SCHEDULE_MAX_AGE

    fun action(now: Long, sameAudience: Boolean, timer: Long?, sharedId: String? = null): ScheduleAction = when {
        status != OutboxStatus.Pending -> ScheduleAction.Stop
        now < whenMillis -> ScheduleAction.Wait
        now - whenMillis >= SCHEDULE_MAX_AGE || !sameAudience || timer != defaultDuration || sharedId != sharedTimerId -> ScheduleAction.Hold
        else -> ScheduleAction.Send
    }
}

internal enum class ScheduleAction { Stop, Wait, Hold, Send }

/** Under the delivery gate, only the ID in the encrypted queue authorises a worker to send.
 * Enqueue first so a crash leaves either the original or the replacement runnable, never both. */
internal fun replaceScheduledTime(
    items: List<ScheduledText>, expected: ScheduledText, whenMillis: Long, now: Long,
    enqueue: (ScheduledText) -> Unit, save: (List<ScheduledText>) -> Unit,
): Boolean {
    val current = items.singleOrNull { it.id == expected.id } ?: return false
    if (current != expected || !current.canReschedule(now) || whenMillis <= now || whenMillis == current.whenMillis)
        return false
    val replacement = current.copy(id = UUID.randomUUID(), whenMillis = whenMillis)
    check(items.none { it.id == replacement.id })
    enqueue(replacement)
    save(items.map { if (it.id == current.id) replacement else it })
    return true
}

internal fun packScheduled(items: List<ScheduledText>): ByteArray {
    require(items.size <= SCHEDULE_LIMIT)
    val rows = JSONArray()
    items.forEach { item ->
        rows.put(JSONObject().put("id", item.id.toString()).put("room", item.room)
            .put("time", item.whenMillis).put("text", item.body).put("audience", item.audience)
            .put("expiry", item.expiry?.millis ?: 0L).put("default", item.defaultDuration)
            .put("status", item.status.name).put("sharedTimerId", item.sharedTimerId))
    }
    return rows.toString().encodeToByteArray()
}

internal fun unpackScheduled(bytes: ByteArray): List<ScheduledText> {
    val rows = JSONArray(bytes.decodeToString())
    require(rows.length() <= SCHEDULE_LIMIT)
    val unique = hashSetOf<UUID>()
    return List(rows.length()) { index ->
        val row = rows.getJSONObject(index)
        val millis = row.getLong("expiry")
        ScheduledText(UUID.fromString(row.getString("id")).also { require(unique.add(it)) },
            row.getString("room").also { require(it.isNotBlank()) },
            row.getLong("time").also { require(it > 0) },
            row.getString("text").also { require(it.isNotBlank() && it.encodeToByteArray().size <= 4096) },
            row.getString("audience").also { require(it.isNotBlank()) },
            if (millis == 0L) null else requireNotNull(ChatExpiry.fromMillis(millis)),
            row.getLong("default"),
            OutboxStatus.valueOf(row.getString("status")),
            (row.opt("sharedTimerId") as? String)?.also { require(validPollEventId(it)) })
    }
}

/** Reject ambiguous local times during a clock change instead of silently picking an offset. */
internal fun scheduledInstant(date: String, time: String, zone: java.time.ZoneId): java.time.Instant? {
    if (date.length != 10 || time.length != 5) return null
    return try {
        val local = java.time.LocalDateTime.parse("${date}T$time")
        val offset = zone.rules.getValidOffsets(local).singleOrNull() ?: return null
        local.toInstant(offset)
    } catch (_: java.time.DateTimeException) { null }
}
