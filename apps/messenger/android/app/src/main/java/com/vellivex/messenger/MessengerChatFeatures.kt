package com.vellivex.messenger

import org.json.JSONObject

internal data class ChatExpiry(val label: String, val millis: Long) {
    init { require(millis in 1_000L..2_419_200_000L && millis % 1_000L == 0L) }

    companion object {
        val Hour = ChatExpiry("1 hour", 3_600_000)
        val Day = ChatExpiry("24 hours", 86_400_000)
        val Week = ChatExpiry("7 days", 604_800_000)
        val entries = listOf(Hour, Day, Week, ChatExpiry("30 seconds", 30_000),
            ChatExpiry("5 minutes", 300_000), ChatExpiry("8 hours", 28_800_000),
            ChatExpiry("4 weeks", 2_419_200_000))

        fun fromMillis(value: Long): ChatExpiry? {
            if (value !in 1_000L..2_419_200_000L || value % 1_000L != 0L) return null
            entries.firstOrNull { it.millis == value }?.let { return it }
            val (unit, name) = listOf(86_400_000L to "day", 3_600_000L to "hour", 60_000L to "minute", 1_000L to "second")
                .first { value % it.first == 0L }
            val amount = value / unit
            return ChatExpiry("$amount $name" + if (amount == 1L) "" else "s", value)
        }
    }
}

// A choice holding null means explicitly Off. A missing override inherits the next available setting.
internal data class ChatTimerChoice(val duration: ChatExpiry?)

internal data class PersonalTextTimers(val accountDefault: ChatTimerChoice, val roomOverride: ChatTimerChoice?) {
    val effective: ChatTimerChoice get() = roomOverride ?: accountDefault

    fun review(next: ChatTimerChoice?, shared: ChatExpiry?): TextTimerReview =
        TextTimerReview(effective, ChatTimerChoice(earlierTextTimer((next ?: effective).duration, shared)))
}

// Remember both settings. Only a deliberate composer choice may relax the personal timer.
// A newly shortened shared timer can restrict a send, but never extend the displayed deadline.
internal data class TextTimerReview(val expected: ChatTimerChoice, val selected: ChatTimerChoice) {
    fun checked(current: ChatTimerChoice?, shared: ChatExpiry?): ChatTimerChoice? =
        if (current != expected) null else ChatTimerChoice(earlierTextTimer(selected.duration, shared))
}

internal const val EXPIRY_FIELD = "com.vellivex.timed_text"
internal const val FORWARDED_FIELD = "com.vellivex.forwarded"
internal const val TIMED_FALLBACK = "Disappearing message · open in an updated Vellivex Messenger"

internal data class TimedText(val text: String, val expiresAt: Long)

internal fun parseTimedText(content: JSONObject, sentAt: Long): TimedText? {
    val timed = content.optJSONObject(EXPIRY_FIELD) ?: return null
    if (content.optString("msgtype") != "m.text" || content.optString("body") != TIMED_FALLBACK ||
        sentAt < 0 || timed.opt("version") != 1) return null
    val duration = timed.opt("duration_ms") as? Number ?: return null
    if (duration !is Long && duration !is Int) return null
    val expiry = ChatExpiry.fromMillis(duration.toLong()) ?: return null
    if (sentAt > Long.MAX_VALUE - expiry.millis) return null
    val text = timed.opt("text") as? String ?: return null
    if (text.isBlank() || text.encodeToByteArray().size > 4096) return null
    return TimedText(text, sentAt + expiry.millis)
}

internal fun timedTextContent(text: String, expiry: ChatExpiry) = JSONObject().put("msgtype", "m.text")
    .put("body", TIMED_FALLBACK).put(EXPIRY_FIELD, JSONObject().put("version", 1)
        .put("text", text).put("duration_ms", expiry.millis))

internal fun MessengerState.withoutExpiredTexts(now: Long = System.currentTimeMillis()): MessengerState {
    if (messages.none { it.expiresAt != null && it.expiresAt <= now }) return this
    return copy(messages = messages.filter { it.expiresAt == null || it.expiresAt > now })
}

internal fun MessengerMessage.canForward() = groupRequest == null && location == null && poll == null && attachment?.viewOnce != true && expiresAt == null && !callRecord &&
    delivery in setOf(MessengerDelivery.Received, MessengerDelivery.Sent) && messengerTransferName(text) == null

internal fun MessengerMessage.canEdit() = own && attachment == null && canForward()

internal fun MessengerRoom.isForwardDestination(currentRoomId: String?) = id != currentRoomId && encrypted && canPost &&
    peerVerified && membership == MessengerMembership.Joined

internal enum class ChatSearchFilter(val label: String) {
    All("All"), Sent("Sent"), Received("Received"), Media("Media"), Files("Files"),
    Audio("Audio"), Links("Links"), Polls("Polls"), Pinned("Pinned");

    fun accepts(m: MessengerMessage) = when (this) {
        All -> true
        Sent -> m.own
        Received -> !m.own
        Media -> when (m.attachment?.kind) {
            MessengerAttachmentKind.Image, MessengerAttachmentKind.Gif, MessengerAttachmentKind.Video -> true
            else -> false
        }
        Files -> m.attachment?.kind == MessengerAttachmentKind.File
        Audio -> m.attachment?.kind == MessengerAttachmentKind.Audio || m.attachment?.kind == MessengerAttachmentKind.Voice
        Links -> m.attachment == null && m.poll == null && localSiteUri(m.text) != null
        Polls -> m.poll != null
        Pinned -> m.messagePinned
    }
}

internal const val MAX_SEARCH_HISTORY = 5_000
internal enum class EarlierSearchResult { More, Start, Limit, Retry }
internal class EarlierSearchPlan(val displayLimit: Int, val request: Int)

// Expand cached rows first. Count actual rows so a partial SDK page cannot
// spend the entire visible history allowance. A tap issues at most one read.
internal fun earlierSearchPlan(limit: Int, available: Int, atStart: Boolean, extended: Boolean): EarlierSearchPlan {
    val shown = minOf(limit, available)
    val step = minOf(if (extended) 500 else 100, MAX_SEARCH_HISTORY - shown)
    val cached = minOf(step, available - shown)
    val request = if (atStart || cached > 0) 0 else step
    return EarlierSearchPlan(maxOf(limit, shown + cached + request), request)
}

internal fun earlierSearchResult(limit: Int, available: Int, atStart: Boolean): EarlierSearchResult = when {
    atStart && available <= limit -> EarlierSearchResult.Start
    minOf(limit, available) >= MAX_SEARCH_HISTORY -> EarlierSearchResult.Limit
    else -> EarlierSearchResult.More
}

// Only search the current safety-filtered timeline. Never build a second, persistent index.
internal fun searchChatMessages(messages: List<MessengerMessage>, query: String,
    filter: ChatSearchFilter = ChatSearchFilter.All, checkActive: () -> Unit = {}): List<MessengerMessage> {
    val needle = query.trim()
    if (needle.isEmpty() && filter == ChatSearchFilter.All) return emptyList()
    return messages.asReversed().filter { m ->
        checkActive()
        if (m.expiresAt != null || m.bodyCovered || m.attachment?.viewOnce == true || m.openedHere ||
            m.groupRequest != null || messengerTransferName(m.text) != null || !filter.accepts(m)) return@filter false
        needle.isEmpty() || m.sender.contains(needle, ignoreCase = true) ||
            m.attachment?.let { safeMediaName(it.name).contains(needle, ignoreCase = true) } == true ||
            parseChatDisplay(m.text).text.contains(needle, ignoreCase = true) ||
            m.poll?.choices?.any { it.contains(needle, ignoreCase = true) } == true
    }
}

// Track the selected event, not the old row number, when a new reply arrives or older pages load.
internal fun chatMatchIndex(matches: List<MessengerMessage>, selectedId: String?): Int =
    if (matches.isEmpty()) -1 else matches.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
