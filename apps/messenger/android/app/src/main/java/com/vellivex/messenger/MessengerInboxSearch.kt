package com.vellivex.messenger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.PriorityQueue

internal const val INBOX_SEARCH_LIMIT = 100
internal const val INBOX_QUERY_LIMIT = 128
internal const val INBOX_RECENT_MESSAGES = 200

internal enum class InboxSearchDepth(val limit: Int) {
    Recent(INBOX_RECENT_MESSAGES), Extended(1_000)
}

// A page boundary holds no excerpt or query. Room and event IDs break ties
// between messages arriving at the same millisecond, even across chats.
internal class InboxPageCursor(val timestamp: Long, val room: String, val event: String)
private val pageOrder = compareByDescending<InboxPageCursor> { it.timestamp }.thenBy { it.room }.thenBy { it.event }
private val hitOrder = Comparator<InboxMessageHit> { left, right -> pageOrder.compare(left.cursor, right.cursor) }

/** Only the existing trusted timeline can supply these rows. Never retain a sensitive
 * body for an inbox preview or make a disappearing or view-once message searchable. */
internal fun inboxProjection(
    owner: String, room: MessengerRoom, row: MessengerMessage, policy: MessengerSafetyPolicy,
    preview: Boolean, now: Long = System.currentTimeMillis(),
): MessengerMessage? {
    if (InboxRecent.from(owner, room, row, policy, showText = false, now = now) == null) return null
    val message = policy.messageDeadline(room, row, now).withoutPrivateBody()
    if (!preview) return message.takeIf { it.eligibleForHistory() && !it.bodyCovered && it.location == null }
    if (message.expiresAt == null && message.attachment?.viewOnce != true && !message.openedHere) return message
    return MessengerMessage(message.id, message.sender, "", message.timestampMillis, message.own, message.delivery,
        attachment = message.attachment?.let { MessengerAttachment(it.kind, "", "", 0L, viewOnce = it.viewOnce) },
        expiresAt = message.expiresAt)
}

/** A jump carries no search text or message content. Only live, eligible events
 * can be highlighted, even if an imported history record claims the same ID. */
internal class InboxJump(
    val room: String, val event: String, val sender: String, val timestamp: Long, val depth: InboxSearchDepth,
    private val access: InboxRecent, private val incomingText: Boolean, private val incomingMedia: Boolean = false,
) {
    fun current(owner: String, chat: MessengerRoom, policy: MessengerSafetyPolicy, verifying: String?): Boolean =
        chat.id == room && access.current(owner, chat, policy, verifying, System.currentTimeMillis()) &&
            (!incomingText || policy.incomingTimers.deadline(room, timestamp) == null) &&
            (!incomingMedia || policy.incomingTimers.mediaDeadline(room, timestamp) == null)

    fun match(owner: String, chat: MessengerRoom?, timeline: List<ChatTimelineItem>, verifying: String?,
        policy: MessengerSafetyPolicy?): Int {
        if (chat == null || policy == null || !current(owner, chat, policy, verifying)) return -1
        val index = timeline.indexOfFirst { it is ChatTimelineItem.Live && it.id == event }
        if (index < 0 || timeline.indexOfLast { it is ChatTimelineItem.Live && it.id == event } != index) return -1
        val row = (timeline[index] as ChatTimelineItem.Live).message
        if (row.sender != sender || row.timestampMillis != timestamp ||
            inboxProjection(owner, chat, row, policy, preview = false) == null) return -1
        return index
    }
}

internal class InboxMessageHit(val target: InboxJump, val excerpt: String) {
    val sender get() = target.sender
    val timestamp get() = target.timestamp
    val cursor = InboxPageCursor(timestamp, target.room, target.event)
    fun current(owner: String, room: MessengerRoom, policy: MessengerSafetyPolicy, verifying: String?): Boolean =
        target.current(owner, room, policy, verifying)
}

internal class InboxMessagePage(
    val hits: List<InboxMessageHit> = emptyList(), val scanned: Int = 0,
    val unavailable: Int = 0, val total: Int = 0,
    val next: InboxPageCursor? = null,
)

private val breaks = Regex("[\\s\\p{Cc}\\u2028-\\u202e\\u2066-\\u2069\\u200e\\u200f\\u061c]+")

internal fun inboxSearchNeedle(value: String) = value.take(INBOX_QUERY_LIMIT).replace(breaks, " ").trim()

private fun excerpt(value: String, needle: String): String? {
    val text = value.replace(breaks, " ").trim()
    val at = text.indexOf(needle, ignoreCase = true)
    if (at < 0) return null
    var start = (at - 18).coerceAtLeast(0)
    var end = (at + needle.length + 90).coerceAtMost(text.length)
    if (start > 0 && text[start].isLowSurrogate()) start--
    if (end < text.length && text[end].isLowSurrogate()) end++
    return (if (start > 0) "…" else "") + text.substring(start, end) + (if (end < text.length) "…" else "")
}

private fun MessengerMessage.matchInbox(needle: String, filter: ChatSearchFilter): String? {
    if (!eligibleForHistory() || bodyCovered || location != null) return null
    val display = parseChatDisplay(text).text
    // Check links in the rendered text so a concealed URL cannot reveal itself by matching a filter.
    if (!filter.accepts(if (filter == ChatSearchFilter.Links) copy(text = display) else this)) return null
    excerpt(display, needle)?.let { return it }
    attachment?.let { excerpt(safeMediaName(it.name), needle)?.let { name -> return name } }
    return poll?.choices?.firstNotNullOfOrNull { excerpt(parseChatDisplay(it).text, needle) }
}

/** No index or saved search history. Drop each room's full rows before reading the next. */
internal suspend fun searchInboxMessages(
    owner: String, rooms: List<MessengerRoom>, policy: MessengerSafetyPolicy, verifying: String?,
    query: String, filter: ChatSearchFilter,
    read: suspend (MessengerRoom) -> List<MessengerMessage>?,
    depth: InboxSearchDepth = InboxSearchDepth.Recent, after: InboxPageCursor? = null,
    progress: (InboxMessagePage) -> Unit,
) {
    val needle = inboxSearchNeedle(query)
    if (needle.isEmpty()) return
    // Keep only the current page, even if a very broad term matches every row.
    val results = PriorityQueue(INBOX_SEARCH_LIMIT, hitOrder.reversed())
    var unavailable = 0
    var total = 0
    var remaining = 0
    val eligible = rooms.distinctBy { it.id }.filter { policy.visibleRoom(it)?.inboxReadable(owner, verifying) == true }
    for ((index, room) in eligible.withIndex()) {
        currentCoroutineContext().ensureActive()
        val rows = read(room)
        if (rows == null) unavailable++ else {
            withContext(Dispatchers.Default) {
                val seen = hashSetOf<String>()
                for (row in rows.takeLast(depth.limit).asReversed()) {
                    ensureActive()
                    val text = row.matchInbox(needle, filter) ?: continue
                    val access = InboxRecent.from(owner, room, row, policy, showText = false) ?: continue
                    if (access.expiresAt != null || !seen.add(row.id)) continue
                    total++
                    val target = InboxJump(room.id, row.id, row.sender, row.timestampMillis, depth, access,
                        incomingText = room.timerIncoming(owner, row.sender) && row.attachment == null && row.poll == null,
                        incomingMedia = room.timerIncoming(owner, row.sender) && row.attachment != null)
                    val hit = InboxMessageHit(target, text)
                    if (after != null && pageOrder.compare(hit.cursor, after) <= 0) continue
                    remaining++
                    results.add(hit)
                    if (results.size > INBOX_SEARCH_LIMIT) results.poll()
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (index == eligible.lastIndex || index % 4 == 0) {
            val hits = results.sortedWith(hitOrder)
            val next = if (index == eligible.lastIndex && remaining > INBOX_SEARCH_LIMIT) hits.last().cursor else null
            progress(InboxMessagePage(hits, index + 1, unavailable, total, next))
        }
    }
}
