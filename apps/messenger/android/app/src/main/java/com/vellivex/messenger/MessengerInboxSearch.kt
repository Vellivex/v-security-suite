package com.vellivex.messenger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val INBOX_SEARCH_LIMIT = 100
internal const val INBOX_QUERY_LIMIT = 128

/** Only the existing trusted timeline can supply these rows. Never retain a sensitive
 * body for an inbox preview or make a disappearing or view-once message searchable. */
internal fun inboxProjection(
    owner: String, room: MessengerRoom, row: MessengerMessage, policy: MessengerSafetyPolicy,
    preview: Boolean, now: Long = System.currentTimeMillis(),
): MessengerMessage? {
    if (InboxRecent.from(owner, room, row, policy, showText = false, now = now) == null) return null
    val message = policy.incomingTimers.applyTo(room, row, now)
    if (!preview) return message.takeIf { it.eligibleForHistory() && it.location == null }
    if (message.expiresAt == null && message.attachment?.viewOnce != true && !message.openedHere) return message
    return MessengerMessage(message.id, message.sender, "", message.timestampMillis, message.own, message.delivery,
        attachment = message.attachment?.let { MessengerAttachment(it.kind, "", "", 0L, viewOnce = it.viewOnce) },
        expiresAt = message.expiresAt)
}

/** A jump carries no search text or message content. Only live, eligible events
 * can be highlighted, even if an imported history record claims the same ID. */
internal class InboxJump(val room: String, val event: String) {
    fun match(owner: String, chat: MessengerRoom?, timeline: List<ChatTimelineItem>, verifying: String?): Int {
        if (chat == null || chat.id != room || !chat.inboxReadable(owner, verifying)) return -1
        return timeline.indexOfFirst {
            it is ChatTimelineItem.Live && it.id == event && it.message.eligibleForHistory()
        }
    }
}

internal class InboxMessageHit(
    val target: InboxJump, val sender: String, val timestamp: Long, val excerpt: String,
    private val access: InboxRecent, private val incomingText: Boolean,
) {
    fun current(owner: String, room: MessengerRoom, policy: MessengerSafetyPolicy, verifying: String?): Boolean =
        room.id == target.room && access.current(owner, room, policy, verifying, System.currentTimeMillis()) &&
            (!incomingText || policy.incomingTimers.deadline(room.id, timestamp) == null)
}

internal class InboxMessagePage(
    val hits: List<InboxMessageHit> = emptyList(), val scanned: Int = 0,
    val unavailable: Int = 0, val total: Int = 0,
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
    if (!eligibleForHistory() || location != null) return null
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
    progress: (InboxMessagePage) -> Unit,
) {
    val needle = inboxSearchNeedle(query)
    if (needle.isEmpty()) return
    val results = mutableListOf<InboxMessageHit>()
    var unavailable = 0
    var total = 0
    val eligible = rooms.distinctBy { it.id }.filter { policy.visibleRoom(it)?.inboxReadable(owner, verifying) == true }
    for ((index, room) in eligible.withIndex()) {
        currentCoroutineContext().ensureActive()
        val rows = read(room)
        if (rows == null) unavailable++ else {
            val matches = withContext(Dispatchers.Default) {
                val seen = hashSetOf<String>()
                rows.asReversed().mapNotNull { row ->
                    ensureActive()
                    val text = row.matchInbox(needle, filter) ?: return@mapNotNull null
                    val access = InboxRecent.from(owner, room, row, policy, showText = false) ?: return@mapNotNull null
                    if (access.expiresAt != null || !seen.add(row.id)) return@mapNotNull null
                    InboxMessageHit(InboxJump(room.id, row.id), row.sender, row.timestampMillis, text, access,
                        incomingText = room.peerId == row.sender && row.attachment == null && row.poll == null)
                }
            }
            total += matches.size
            results.addAll(matches)
            results.sortByDescending { it.timestamp }
            if (results.size > INBOX_SEARCH_LIMIT) results.subList(INBOX_SEARCH_LIMIT, results.size).clear()
        }
        currentCoroutineContext().ensureActive()
        if (index == eligible.lastIndex || index % 4 == 0)
            progress(InboxMessagePage(results.toList(), index + 1, unavailable, total))
    }
}
