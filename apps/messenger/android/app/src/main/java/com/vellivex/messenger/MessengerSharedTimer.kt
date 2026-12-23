package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

// Only the reference goes in Matrix room state. The duration is inside an encrypted notice.
// A real "Off" event is required. An absent reference must never undo a timer we already saw.
internal const val SHARED_TIMER_STATE = "com.vellivex.room_defaults.v1"
internal const val SHARED_TIMER_FIELD = "com.vellivex.text_timer.v1"
private const val SHARED_TIMER_BODY = "Conversation settings updated"

internal fun earlierTextTimer(personal: ChatExpiry?, shared: ChatExpiry?): ChatExpiry? =
    if (shared != null && (personal == null || shared.millis < personal.millis)) shared else personal

internal data class SharedTextTimer(val reference: String, val sentAt: Long, val duration: ChatExpiry?) {
    init { require(validPollEventId(reference) && sentAt > 0) }
    override fun toString() = "SharedTextTimer(redacted)"
}

internal fun sharedTimerNotice(room: String, duration: ChatExpiry?) = JSONObject()
    .put("msgtype", "m.notice").put("body", SHARED_TIMER_BODY)
    .put(SHARED_TIMER_FIELD, JSONObject().put("room", room).put("duration_ms", duration?.millis ?: 0L))

internal fun sharedTimerReference(event: JSONObject, room: String, creator: String): String {
    require(event.opt("type") == SHARED_TIMER_STATE && event.opt("state_key") == "" &&
        event.opt("sender") == creator && (!event.has("room_id") || event.opt("room_id") == room))
    return requireNotNull(event.getJSONObject("content").opt("reference") as? String).also { require(validPollEventId(it)) }
}

internal fun readSharedTimer(room: String, reference: String, sentAt: Long, content: JSONObject): SharedTextTimer {
    require(content.opt("msgtype") == "m.notice" && content.opt("body") == SHARED_TIMER_BODY &&
        content.keys().asSequence().all { it in setOf("msgtype", "body", SHARED_TIMER_FIELD, "m.mentions") })
    val value = content.getJSONObject(SHARED_TIMER_FIELD)
    require(value.length() == 2 && value.opt("room") == room)
    val millis = value.opt("duration_ms")
    require(millis is Long || millis is Int)
    val duration = (millis as Number).toLong()
    return SharedTextTimer(reference, sentAt,
        if (duration == 0L) null else requireNotNull(ChatExpiry.fromMillis(duration)))
}

internal fun checkedTimerUpdate(previous: SharedTextTimer?, next: SharedTextTimer?): SharedTextTimer? {
    require(previous == null || previous == next || (next != null && next.sentAt > previous.sentAt))
    return next
}

internal fun packSharedTimers(values: Map<String, SharedTextTimer>): JSONObject = JSONObject().apply {
    for ((room, setting) in values) put(room, JSONObject().put("id", setting.reference)
        .put("time", setting.sentAt).put("duration", setting.duration?.millis ?: 0L))
}

internal fun unpackSharedTimers(policy: JSONObject): Map<String, SharedTextTimer> {
    if (!policy.has("sharedTimers")) return emptyMap()
    val map = policy.getJSONObject("sharedTimers")
    return map.keys().asSequence().associateWith { room ->
        val value = map.getJSONObject(room)
        require(room.isNotBlank() && value.opt("id") is String &&
            (value.opt("time") is Long || value.opt("time") is Int) &&
            (value.opt("duration") is Long || value.opt("duration") is Int))
        val duration = value.getLong("duration")
        SharedTextTimer(value.getString("id"), value.getLong("time"),
            if (duration == 0L) null else requireNotNull(ChatExpiry.fromMillis(duration)))
    }
}

// Matrix can omit unsigned.replaces_state from a state read. New writers also
// retain the preceding public state ID. Neither ID authenticates a duration.
private const val PREVIOUS_TIMER_STATE = "com.vellivex.previous_state"

internal fun sharedTimerState(reference: String, previousState: String?) = JSONObject().apply {
    require(validPollEventId(reference))
    put("reference", reference)
    if (previousState != null) {
        require(validPollEventId(previousState))
        put(PREVIOUS_TIMER_STATE, previousState)
    }
}

private fun JSONObject.timerId(key: String): String? {
    if (!has(key)) return null
    return requireNotNull(opt(key) as? String).also { require(validPollEventId(it)) }
}

internal data class SharedTimerHead(val id: String, val missing: String? = null, val from: Long = 0L) {
    init {
        require(validPollEventId(id))
        require(if (missing == null) from == 0L else validPollEventId(missing) && missing != id && from > 0L)
    }
    override fun toString() = "SharedTimerHead(private)"
}

internal class TimerHistoryUnavailable : Exception()

private class TimerLink(val state: String?, val previous: String?, val setting: SharedTextTimer)

// Hold a bounded batch in memory between attempts. A missing predecessor
// never means Off. A group member lacking earlier keys can use new messages
// while the unresolved portion stays hidden, including after a restart.
// Only the currently authenticated state can start a walk. Each older link is
// another complete state event, bound to this room, state key and creator.
// Every setting still comes from an authenticated encrypted, unedited notice.
internal class SharedTimerReplay {
    private val links = mutableMapOf<String, TimerLink>()
    private var source: Triple<String, String, String?>? = null

    suspend fun read(
        policy: MessengerSafetyPolicy, room: String, creator: String, current: JSONObject,
        stateEvent: (String) -> JSONObject, notice: suspend (String) -> SharedTextTimer?,
        group: Boolean = false, retryMissing: Boolean = true,
    ): MessengerSafetyPolicy? {
        val installed = policy.sharedTimers[room]
        val anchor = policy.sharedTimerHeads[room]
        val visited = mutableSetOf<String>()
        val settings = mutableListOf<SharedTextTimer>()
        val head = current.timerId("event_id")
        require(anchor == null || head != null)
        val identity = Triple(room, creator, head)
        if (source != identity) {
            links.clear()
            source = identity
        }
        var result = head?.let { SharedTimerHead(it) }
        var budget = 6

        suspend fun verified(event: JSONObject, expected: String?): TimerLink {
            val reference = sharedTimerReference(event, room, creator)
            val id = event.timerId("event_id")
            if (expected != null) require(id == expected && event.opt("room_id") == room)
            if (anchor != null && id == anchor.id && anchor.missing == null) {
                require(installed != null && installed.reference == reference)
                return TimerLink(id, null, installed)
            }
            val prior = event.optJSONObject("unsigned")?.timerId("replaces_state")
                ?: event.getJSONObject("content").timerId(PREVIOUS_TIMER_STATE)
            require(prior == null || id != null && prior != id)
            val setting = if (installed?.reference == reference) installed
                else notice(reference) ?: throw TimerHistoryUnavailable()
            require(setting.reference == reference)
            return TimerLink(id, prior, setting)
        }

        var link = verified(current, null)
        checkedTimerUpdate(installed, link.setting)
        if (!retryMissing && anchor?.missing != null && head == anchor.id && link.setting == installed) return policy
        while (true) {
            require(link.state == null || visited.add(requireNotNull(link.state)))
            require(settings.size < 4096)
            if (settings.isNotEmpty()) require(link.setting.sentAt < settings.last().sentAt)
            settings.add(link.setting)
            val previous = link.previous ?: break
            if (anchor?.id == previous && anchor.missing == null) {
                link = TimerLink(previous, null, requireNotNull(installed))
                continue
            }
            val cached = links[previous]
            link = if (cached != null) cached else {
                if (budget-- == 0) return null
                try {
                    verified(stateEvent(previous), previous).also { links[previous] = it }
                } catch (unavailable: TimerHistoryUnavailable) {
                    if (!group || head == null || installed != null && anchor?.missing == null) throw unavailable
                    result = SharedTimerHead(head, previous, link.setting.sentAt)
                    break
                }
            }
        }
        val ascending = settings.asReversed()
        require(ascending.distinctBy { it.reference }.size == ascending.size)
        if (installed != null && ascending.first().sentAt <= installed.sentAt) require(installed in ascending)
        if (anchor?.missing != null) require(anchor.missing in visited || anchor.missing == result?.missing)
        return policy.withVerifiedTimers(room, ascending, result)
    }
}

// A phone upgrading from an earlier build may already have enforced a
// shorter cap across a gap. Filling that gap must never restore expired rows.
private fun MessengerSafetyPolicy.withVerifiedTimers(
    room: String, changes: List<SharedTextTimer>, head: SharedTimerHead?,
): MessengerSafetyPolicy {
    val previous = sharedTimers[room]
    val current = changes.last()
    if (previous == current && head == sharedTimerHeads[room] && changes.size == 1) return this
    val history = sharedPeriods[room].orEmpty()
    val ordered = if (previous != null && previous.sentAt < changes.first().sentAt) listOf(previous) + changes else changes
    val additions = ordered.zipWithNext().mapNotNull { (start, end) ->
        start.duration?.let { SharedTimerPeriod(start.sentAt, end.sentAt, it) }
    }
    val periods = when {
        additions.isEmpty() -> history
        history.isEmpty() || history.last().until <= additions.first().from -> history + additions
        else -> {
            val edges = (history + additions).flatMap { listOf(it.from, it.until) }.distinct().sorted()
            var old = 0
            var extra = 0
            edges.zipWithNext().mapNotNull { (start, end) ->
                while (old < history.size && history[old].until <= start) old++
                while (extra < additions.size && additions[extra].until <= start) extra++
                val local = history.getOrNull(old)?.takeIf { it.from <= start }?.duration
                val recovered = additions.getOrNull(extra)?.takeIf { it.from <= start }?.duration
                earlierTextTimer(local, recovered)?.let { SharedTimerPeriod(start, end, it) }
            }
        }
    }
    val heads = if (head == null) sharedTimerHeads - room else sharedTimerHeads + (room to head)
    return copy(sharedTimers = sharedTimers + (room to current), sharedTimerHeads = heads,
        sharedPeriods = if (periods.isEmpty()) sharedPeriods else sharedPeriods + (room to periods))
}

internal fun packTimerHeads(values: Map<String, SharedTimerHead>) = JSONObject().apply {
    for ((room, head) in values) put(room, JSONObject().put("state", head.id).apply {
        if (head.missing != null) put("missing", head.missing).put("from", head.from)
    })
}

internal fun unpackTimerHeads(policy: JSONObject, latest: Map<String, SharedTextTimer>): Map<String, SharedTimerHead> {
    if (!policy.has("sharedTimerHeads")) return emptyMap()
    val heads = policy.getJSONObject("sharedTimerHeads")
    return heads.keys().asSequence().associateWith { room ->
        val current = requireNotNull(latest[room])
        val item = heads.getJSONObject(room)
        val state = requireNotNull(item.timerId("state"))
        val missing = item.timerId("missing")
        if (missing == null) {
            require(item.length() == 1)
            SharedTimerHead(state)
        } else {
            require(item.length() == 3 && (item.opt("from") is Long || item.opt("from") is Int))
            val from = item.getLong("from")
            require(from <= current.sentAt)
            SharedTimerHead(state, missing, from)
        }
    }
}

// A legacy phone can still send a regular row in a timed room. Preserve the
// periods we verified, even after an explicit Off or a longer replacement.
// Store only server times and durations in the encrypted local safety policy.
internal data class SharedTimerPeriod(val from: Long, val until: Long, val duration: ChatExpiry) {
    init { require(from > 0L && until > from) }
    override fun toString() = "SharedTimerPeriod(private)"
}

internal fun MessengerSafetyPolicy.withSharedTimer(room: String, next: SharedTextTimer): MessengerSafetyPolicy {
    require(room.isNotBlank())
    val previous = sharedTimers[room]
    checkedTimerUpdate(previous, next)
    if (next == previous) return this
    val completed = if (previous?.duration != null) {
        val period = SharedTimerPeriod(previous.sentAt, next.sentAt, previous.duration)
        sharedPeriods + (room to (sharedPeriods[room].orEmpty() + period))
    } else sharedPeriods
    return copy(sharedTimers = sharedTimers + (room to next), sharedPeriods = completed,
        sharedTimerHeads = sharedTimerHeads - room)
}

// Never use the current duration for a message from an earlier interval.
// An unrepresentable end is closed, never interpreted as a permanent row.
internal fun MessengerSafetyPolicy.sharedDeadline(room: String, sentAt: Long): Long? {
    val current = sharedTimers[room] ?: return null
    val head = sharedTimerHeads[room]
    if (head?.missing != null && sentAt < head.from) return 0L
    val duration = if (sentAt >= current.sentAt) current.duration ?: return null else {
        val history = sharedPeriods[room] ?: return null
        val index = history.binarySearchBy(sentAt) { it.from }
        val period = history.getOrNull(if (index >= 0) index else -index - 2) ?: return null
        if (sentAt >= period.until) return null
        period.duration
    }
    return if (sentAt >= Long.MAX_VALUE - duration.millis) 0L else sentAt + duration.millis
}

internal fun MessengerMessage.sharedTimerEligible(): Boolean =
    !callRecord && groupRequest == null && callInvite == null && groupCallEvent == null &&
        (attachment != null || location != null || poll != null || text.isNotBlank() && messengerTransferName(text) == null)

// Both the sender's copy and each recipient use the original event timestamp.
// The private read/open countdown and any earlier sender deadline still win.
internal fun MessengerSafetyPolicy.messageDeadline(room: MessengerRoom, row: MessengerMessage,
    now: Long = System.currentTimeMillis()): MessengerMessage {
    val local = incomingTimers.applyDeadline(room, row, now)
    val cap = sharedDeadline(room.id, local.timestampMillis) ?: return local
    if (room.selfNotes || !local.sharedTimerEligible()) return local
    if (local.expiresAt != null && local.expiresAt <= cap) return local
    return local.copy(expiresAt = cap)
}

internal fun packSharedPeriods(values: Map<String, List<SharedTimerPeriod>>) = JSONObject().apply {
    for ((room, periods) in values) {
        val rows = JSONArray()
        for (period in periods) rows.put(JSONArray().put(period.from).put(period.until).put(period.duration.millis))
        put(room, rows)
    }
}

internal fun unpackSharedPeriods(policy: JSONObject, latest: Map<String, SharedTextTimer>): Map<String, List<SharedTimerPeriod>> {
    if (!policy.has("sharedPeriods")) return emptyMap()
    val map = policy.getJSONObject("sharedPeriods")
    return map.keys().asSequence().associateWith { room ->
        val head = requireNotNull(latest[room])
        val rows = map.getJSONArray(room)
        require(room.isNotBlank() && rows.length() > 0)
        var end = 0L
        List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            require(row.length() == 3 && (0..2).all { row.get(it) is Long || row.get(it) is Int })
            val period = SharedTimerPeriod(row.getLong(0), row.getLong(1),
                requireNotNull(ChatExpiry.fromMillis(row.getLong(2))))
            require(period.from >= end && period.until <= head.sentAt)
            end = period.until
            period
        }
    }
}

// Like timed media, these use a generic m.text fallback. Older clients cannot
// accidentally promote the inner coordinates or poll to a permanent message.
private const val TIMED_LOCATION_VERSION = 5
private const val TIMED_POLL_VERSION = 6

internal class TimedCard(val expiresAt: Long, val point: MessengerLocation? = null, val poll: MessengerPoll? = null)

private fun timedCardContent(version: Int, value: JSONObject, duration: ChatExpiry) =
    JSONObject().put("msgtype", "m.text").put("body", TIMED_FALLBACK).put(EXPIRY_FIELD,
        JSONObject().put("version", version).put("duration_ms", duration.millis).put("card", value))

internal fun timedLocationContent(point: MessengerLocation, duration: ChatExpiry) =
    timedCardContent(TIMED_LOCATION_VERSION, point.content(), duration)

internal fun timedPollContent(poll: MessengerPoll, duration: ChatExpiry): JSONObject {
    val content = poll.toStartContent()
    require(readPollStart(content) != null)
    return timedCardContent(TIMED_POLL_VERSION, content, duration)
}

internal fun parseTimedCard(content: JSONObject, sentAt: Long, now: Long): TimedCard? {
    if (sentAt <= 0L || now < 0L || content.opt("msgtype") != "m.text" || content.opt("body") != TIMED_FALLBACK ||
        content.keys().asSequence().any { it !in setOf("msgtype", "body", EXPIRY_FIELD, "m.mentions") }) return null
    val timed = content.optJSONObject(EXPIRY_FIELD) ?: return null
    if (timed.length() != 3) return null
    val millis = timed.opt("duration_ms")
    if (millis !is Int && millis !is Long) return null
    val lifetime = ChatExpiry.fromMillis((millis as Number).toLong()) ?: return null
    if (sentAt > Long.MAX_VALUE - lifetime.millis) return null
    val deadline = sentAt + lifetime.millis
    if (now >= deadline) return null
    val card = timed.optJSONObject("card") ?: return null
    if (card.length() != 3) return null
    return when (timed.opt("version")) {
        TIMED_LOCATION_VERSION -> {
            if (card.opt("msgtype") != "m.location" || card.opt("body") != "Shared location") return null
            val point = MessengerLocation.parse(card.opt("geo_uri") as? String ?: return null) ?: return null
            TimedCard(deadline, point = point)
        }
        TIMED_POLL_VERSION -> TimedCard(deadline, poll = readPollStart(card) ?: return null)
        else -> null
    }
}
