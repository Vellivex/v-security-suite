// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject

// All interactions live inside the same authenticated delivery as the post.
// References never include a quote, a file key or a reaction actor supplied by the sender.
internal const val PRIVATE_INTERACTION = "com.vellivex.private_interaction.v1"
private const val REACTION_LABEL = "Group reaction"
private val privateTargetPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

internal data class RosterTarget(val author: String, val id: String) {
    override fun toString() = "RosterTarget(redacted)"
}

internal fun PrivateRosterMessage.reference() = RosterTarget(sender, id)

// A missing reaction is a reply. An empty reaction withdraws this actor's earlier choice.
internal data class RosterInteraction(val target: RosterTarget, val reaction: String?) {
    override fun toString() = "RosterInteraction(redacted)"
}

internal fun rosterText(text: String, replyTo: RosterTarget? = null): JSONObject =
    JSONObject().put("msgtype", "m.text").put("body", text).apply {
        if (replyTo != null) put(PRIVATE_INTERACTION,
            JSONObject().put("author", replyTo.author).put("id", replyTo.id))
    }

internal fun rosterReaction(target: RosterTarget, emoji: String): JSONObject =
    rosterText(REACTION_LABEL, target).also {
        require(emoji.isEmpty() || validChatReaction(emoji))
        it.getJSONObject(PRIVATE_INTERACTION).put("reaction", emoji)
    }

internal fun rosterInteraction(content: JSONObject, server: String): RosterInteraction? {
    if (content.length() != 3 || content.opt("msgtype") != "m.text") return null
    val body = content.opt("body") as? String ?: return null
    if (body.isBlank() || body.encodeToByteArray().size > 8192) return null
    val ref = content.optJSONObject(PRIVATE_INTERACTION) ?: return null
    val author = ref.opt("author") as? String ?: return null
    val id = ref.opt("id") as? String ?: return null
    if (!privateTargetPattern.matches(id) || matrixUserId(author) != author || author.substringAfter(':') != server) return null
    val reaction = if (ref.has("reaction")) {
        if (ref.length() != 3 || body != REACTION_LABEL) return null
        val emoji = ref.opt("reaction") as? String ?: return null
        if (emoji.isNotEmpty() && !validChatReaction(emoji)) return null
        emoji
    } else {
        if (ref.length() != 2) return null
        null
    }
    return RosterInteraction(RosterTarget(author, id), reaction)
}

internal fun PrivateRosterMessage.canRespond() = !uncertain && !content.has(PRIVATE_CALL_FIELD) &&
    content.optJSONObject(PRIVATE_INTERACTION)?.has("reaction") != true

// Check again under the book lock. A stale composer, expired quote or departed
// author must not cause an old reference to be shared with a different audience.
internal fun privateInteractionAllowed(content: JSONObject, members: Collection<String>,
    messages: List<PrivateRosterMessage>, now: Long, expires: Long): Boolean {
    if (!content.has(PRIVATE_INTERACTION)) return true
    val server = members.firstOrNull()?.substringAfter(':') ?: return false
    val update = rosterInteraction(content, server) ?: return false
    val target = messages.singleOrNull { it.reference() == update.target } ?: return false
    return target.sender in members && target.expires > now && target.canRespond() && expires > now &&
        (update.reaction == null || expires == target.expires)
}

internal class RosterTimeline(
    val rows: List<PrivateRosterMessage>,
    val quotes: Map<RosterTarget, PrivateRosterMessage>,
    val reactions: Map<RosterTarget, Map<String, String>>,
)

// Called on the already policy-filtered snapshot. Resolve everything locally and
// afresh: expiry, filtering and history trimming remove the quote without storing
// another copy of its text. A reaction can arrive before the message it targets.
internal fun rosterTimeline(visible: List<PrivateRosterMessage>, server: String, now: Long): RosterTimeline {
    val rows = mutableListOf<PrivateRosterMessage>()
    val references = mutableMapOf<RosterTarget, RosterTarget>()
    val updates = mutableListOf<Pair<PrivateRosterMessage, RosterInteraction>>()
    for (post in visible) {
        if (post.expires <= now) continue
        if (post.content.has(PRIVATE_INTERACTION)) {
            val event = rosterInteraction(post.content, server) ?: continue
            if (event.reaction != null) {
                updates.add(post to event)
                continue
            }
            references[post.reference()] = event.target
        }
        rows.add(post)
    }
    val targets = rows.filter { it.canRespond() }.associateBy { it.reference() }
    val quotes = mutableMapOf<RosterTarget, PrivateRosterMessage>()
    for ((row, target) in references) if (row != target) targets[target]?.let { quotes[row] = it }
    val reactions = mutableMapOf<RosterTarget, MutableMap<String, String>>()
    // Sequence comes from the authenticated sender's replay window, not their wall clock.
    for ((post, event) in updates.sortedBy { it.first.sequence }) {
        val original = targets[event.target] ?: continue
        if (post.expires != original.expires || post.uncertain) continue
        val byActor = reactions.getOrPut(event.target) { linkedMapOf() }
        val emoji = event.reaction ?: continue
        if (emoji.isEmpty()) byActor.remove(post.sender) else byActor[post.sender] = emoji
    }
    return RosterTimeline(rows, quotes, reactions.filterValues { it.isNotEmpty() })
}

internal fun rosterMentions(draft: String, members: List<String>, owner: String): List<String> {
    val token = draft.takeLastWhile { !it.isWhitespace() }
    if (!token.startsWith('@') || token.length > 255 || ':' in token || '@' in token.drop(1)) return emptyList()
    return members.filter { it != owner && it.substringBefore(':').startsWith(token, ignoreCase = true) }
}

internal enum class RosterTimeUnit(val label: String, val millis: Long) {
    Seconds("seconds", 1_000L), Minutes("minutes", 60_000L), Hours("hours", 3_600_000L), Days("days", 86_400_000L)
}

internal fun rosterDuration(input: String, unit: RosterTimeUnit): Long? {
    if (input.isEmpty() || input.length > 7 || input.any { it !in '0'..'9' }) return null
    return (input.toLong() * unit.millis).takeIf { it in 5_000L..PRIVATE_GROUP_LIFETIME }
}

internal fun rosterTimeLabel(duration: Long): String {
    val unit = RosterTimeUnit.entries.lastOrNull { duration % it.millis == 0L } ?: RosterTimeUnit.Seconds
    val value = duration / unit.millis
    return "$value " + if (value == 1L) unit.label.dropLast(1) else unit.label
}

// Keep the private roster outside the Matrix room namespace. Only the host
// can create and approve links. Changing membership invalidates an open review,
// while the same reusable link can be used for a fresh request.
internal fun PrivateRoster.linkScope() = "private-roster/" + id
internal fun PrivateRoster.linkBinding(actor: String): String {
    require(actor == creator && status == PrivateRosterStatus.Joined)
    return groupLinkBinding(linkScope(), actor, if (direct) "direct" else "host", "creator")
}

internal fun PrivateRoster.acceptsRequests(actor: String): Boolean =
    creator == actor && status == PrivateRosterStatus.Joined && !paused && !keyConflict && actor in members &&
        members.size + pending.size < GROUP_MAX_MEMBERS

internal fun PrivateRoster.canReview(actor: String, applicant: String, request: MessengerGroupRequest,
    link: ActiveGroupLink, now: Long): Boolean =
    acceptsRequests(actor) && applicant !in members && applicant !in pending && applicant != actor &&
        matrixUserId(applicant) == applicant && applicant.substringAfter(':') == actor.substringAfter(':') &&
        request.callExpires == null && request.code == link.code && link.expires > now &&
        link.binding == linkBinding(actor)

internal fun GroupLinkStatus.canShowPrivateLink(group: PrivateRoster, actor: String, now: Long): Boolean {
    if (!group.acceptsRequests(actor) || companionBinding != null || now <= 0L ||
        expires <= now || expires - now > GroupLinkDuration.Week.millis) return false
    val parsed = parseGroupLink(url) ?: return false
    return parsed.owner == actor && parsed.callExpires == null
}
