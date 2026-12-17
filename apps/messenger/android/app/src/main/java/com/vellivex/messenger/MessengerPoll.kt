package com.vellivex.messenger

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal const val POLL_START_BODY = "Created a group poll"
private const val POLL_END_BODY = "Closed a group poll"
internal const val POLL_VOTE_BODY = "Voted in a group poll"
internal const val POLL_FIELD = "com.vellivex.poll.v1"
internal const val MAX_POLL_CHOICES = 12
internal const val MAX_POLL_QUESTION = 160
internal const val MAX_POLL_CHOICE = 80

/** Poll details are derived from the authenticated votes visible to this group's members. */
data class MessengerPoll(
    val question: String,
    val choices: List<String>,
    val multiple: Boolean,
    val totals: List<Int> = List(choices.size) { 0 },
    val mine: Set<Int> = emptySet(),
    val voterCount: Int = 0,
    val closed: Boolean = false,
    val votersByChoice: List<List<String>> = List(choices.size) { emptyList() },
)

private fun validPollLabel(value: String, max: Int): Boolean =
    value.length in 1..max && value == value.trim() && value.none {
        it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069' || it in '\u200e'..'\u200f' || it == '\u061c'
    }

internal fun newMessengerPoll(question: String, choices: List<String>, multiple: Boolean): MessengerPoll? {
    if (choices.size !in 2..MAX_POLL_CHOICES) return null
    val title = question.trim()
    val options = choices.map(String::trim)
    if (!validPollLabel(title, MAX_POLL_QUESTION) || options.any { !validPollLabel(it, MAX_POLL_CHOICE) } ||
        options.map { it.lowercase(Locale.ROOT) }.distinct().size != options.size) return null
    return MessengerPoll(title, options, multiple)
}

internal data class MessengerPollVote(val target: String, val selection: List<Int>)
internal fun validPollEventId(id: String): Boolean = id.startsWith('$') && id.length in 2..256 && id.none { it.isWhitespace() || it.isISOControl() }

internal fun MessengerPoll.accepts(selection: List<Int>): Boolean =
    !closed && selection.size <= (if (multiple) choices.size else 1) && selection.distinct().size == selection.size &&
        selection.all { it in choices.indices }

private fun pollContent(body: String, payload: JSONObject) =
    JSONObject().put("msgtype", "m.text").put("body", body).put(POLL_FIELD, payload)

internal fun MessengerPoll.toStartContent(): JSONObject = pollContent(POLL_START_BODY,
    JSONObject().put("question", question).put("choices", JSONArray(choices)).put("multiple", multiple))

internal fun MessengerPollVote.toVoteContent(): JSONObject = pollContent(POLL_VOTE_BODY,
    JSONObject().put("target", target).put("choices", JSONArray(selection)))

private fun checkedPayload(content: JSONObject?, body: String): JSONObject? = content?.takeIf {
    it.optString("msgtype") == "m.text" && it.optString("body") == body && !it.has("m.relates_to") && !it.has("m.new_content")
}?.optJSONObject(POLL_FIELD)

internal fun pollEndContent(id: String): JSONObject {
    require(validPollEventId(id))
    return pollContent(POLL_END_BODY, JSONObject().put("target", id))
}

internal fun readPollEnd(content: JSONObject?): String? {
    val data = checkedPayload(content, POLL_END_BODY) ?: return null
    if (data.length() != 1) return null
    return (data.opt("target") as? String)?.takeIf(::validPollEventId)
}

internal fun readPollStart(content: JSONObject?): MessengerPoll? {
    val data = checkedPayload(content, POLL_START_BODY) ?: return null
    if (data.length() != 3) return null
    val title = data.opt("question") as? String ?: return null
    val multiple = data.opt("multiple") as? Boolean ?: return null
    val arr = data.optJSONArray("choices") ?: return null
    if (arr.length() !in 2..MAX_POLL_CHOICES) return null
    val options = (0 until arr.length()).map { arr.opt(it) as? String ?: return null }
    return newMessengerPoll(title, options, multiple)?.takeIf { it.question == title && it.choices == options }
}

internal fun readPollVote(content: JSONObject?): MessengerPollVote? {
    val data = checkedPayload(content, POLL_VOTE_BODY) ?: return null
    if (data.length() != 2) return null
    val target = (data.opt("target") as? String)?.takeIf(::validPollEventId) ?: return null
    val arr = data.optJSONArray("choices") ?: return null
    if (arr.length() > MAX_POLL_CHOICES) return null
    val selection = (0 until arr.length()).map { arr.opt(it) as? Int ?: return null }
    if (selection.any { it !in 0 until MAX_POLL_CHOICES } || selection.distinct().size != selection.size) return null
    return MessengerPollVote(target, selection)
}

/** The Matrix timeline is in room order. Repeated events, device changes and re-votes each count once per sender. */
internal class MessengerPollTally(private val poll: MessengerPoll, private val creator: String? = null) {
    private var ended = poll.closed
    fun end(sender: String) {
        if (sender == creator) ended = true
    }
    private val ballots = mutableMapOf<String, Set<Int>>()
    private val latest = mutableMapOf<String, Pair<Long, String>>()

    /** Count each authenticated account once, including after a re-sync or delivery out of order. */
    fun submitEvent(sender: String, selection: List<Int>, time: Long, eventId: String) {
        if (ended || !poll.accepts(selection) || time < 0 || !validPollEventId(eventId)) return
        val previous = latest[sender]
        if (previous != null && (time < previous.first || time == previous.first && eventId <= previous.second)) return
        latest[sender] = time to eventId
        submit(sender, selection)
    }

    fun submit(sender: String, selection: List<Int>) {
        if (ended || !poll.accepts(selection)) return
        if (selection.isEmpty()) ballots.remove(sender) else ballots[sender] = selection.toSet()
    }

    fun result(ownUserId: String): MessengerPoll {
        val voters = List(poll.choices.size) { mutableListOf<String>() }
        ballots.forEach { (sender, selection) -> selection.forEach { voters[it].add(sender) } }
        voters.forEach { it.sort() }
        return poll.copy(closed = ended, totals = voters.map { it.size }, mine = ballots[ownUserId].orEmpty(),
            voterCount = ballots.size, votersByChoice = voters)
    }
}

internal fun eligiblePollVoters(room: MessengerRoom): Set<String> =
    if (room.isGroup && room.encrypted && room.peerVerified && room.membership == MessengerMembership.Joined)
        room.members.filter { it.verified && it.membership == MessengerMembership.Joined }.mapTo(hashSetOf()) { it.userId }
    else emptySet()
