package com.vellivex.messenger

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

// Request only. Neither room ID nor name nor a join capability is present in this URL.
// It opens the same verified first-party invitation route used by direct contacts.
private const val GROUP_LINK_PATH = "https://www.vellivex.com/invite#/group/"
private const val GROUP_REQUEST_BODY = "Request to join a group"
private const val CALL_REQUEST_PATH = "https://www.vellivex.com/invite#/call-request/"
private const val CALL_REQUEST_BODY = "Request to join a three-person call group"
private const val CALL_REQUEST_EXPIRY = "com.vellivex.call_request_expires.v1"
internal const val CALL_REQUEST_LIFETIME = 15L * 60_000
internal const val CALL_GROUP_TITLE = "Three-person call"
internal const val GROUP_REQUEST_FIELD = "com.vellivex.group_request.v1"
private const val LINK_LIFETIME = 7L * 24 * 60 * 60 * 1000
internal enum class GroupLinkDuration(val label: String, val millis: Long) {
    Hour("1 hour", 3_600_000L), Day("1 day", 86_400_000L), Week("7 days", LINK_LIFETIME)
}

// Bind to the exact events, not just to today's power levels. Losing invitation
// rights and later regaining the same role must never reactivate a shared URL.
internal fun groupLinkBinding(room: String, actor: String, power: String, membership: String): String {
    val fields = listOf(room, actor, power, membership)
    require(fields.all { it.isNotBlank() && '\u0000' !in it })
    val input = fields.joinToString("\u0000").encodeToByteArray()
    return linkEncoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(input))
}

private val bindingPattern = Regex("[a-zA-Z0-9_-]{43}")
private val codePattern = Regex("[a-zA-Z0-9_-]{32}")
private val expiryPattern = Regex("[1-9][0-9]{12}")
private val linkEncoder = Base64.getUrlEncoder().withoutPadding()

data class MessengerGroupRequest(internal val code: String, internal val callExpires: Long? = null) {
    override fun toString() = "Group invitation request"
}

internal data class GroupReview(val roomId: String, val title: String, val applicant: String, val eventId: String,
    val actor: String, val link: ActiveGroupLink, val callCompanion: String? = null, val applicantBinding: String? = null,
    val contact: GroupInviteContact? = null, val rosterRevision: Long? = null) {
    override fun toString() = "GroupReview"
}

internal data class ActiveGroupLink(val code: String, val expires: Long, val once: Boolean, val binding: String) {
    override fun toString() = "ActiveGroupLink"
}

internal data class GroupLinkStatus(val url: String = "", val expires: Long = 0L, val once: Boolean = false,
    val companionBinding: String? = null) {
    override fun toString() = "GroupLinkStatus"
}

// The link intentionally omits the room. Only reveal the result of a current repository
// check for this exact open group, while the same admin can still issue invitations.
internal fun GroupLinkStatus.canShowGroupLink(roomId: String, state: MessengerState,
    now: Long = System.currentTimeMillis()): Boolean {
    val room = state.selectedRoom ?: return false
    if (state.connection != MessengerConnection.Synced || room.id != roomId || !room.isGroup ||
        !room.encrypted || room.membership != MessengerMembership.Joined || !room.canInvite ||
        companionBinding != null || now < 0 || expires <= now || expires - now > LINK_LIFETIME) return false
    val group = parseGroupLink(url) ?: return false
    return group.owner == state.userId && group.callExpires == null
}

internal class GroupLink(val owner: String, val code: String, val callExpires: Long? = null) {
    init {
        require(matrixUserId(owner) == owner && owner.startsWith('@') && codePattern.matches(code))
        require(callExpires == null || expiryPattern.matches(callExpires.toString()))
    }
    fun url(): String {
        val prefix = if (callExpires == null) GROUP_LINK_PATH else "$CALL_REQUEST_PATH$callExpires/"
        return prefix + linkEncoder.encodeToString(owner.encodeToByteArray()) + "/" + code
    }
    fun current(now: Long = System.currentTimeMillis()) = callExpires == null ||
        (now >= 0L && callExpires > now && callExpires - now <= CALL_REQUEST_LIFETIME + 60_000L)

    fun request() = JSONObject().put("msgtype", "m.text")
        .put("body", if (callExpires == null) GROUP_REQUEST_BODY else CALL_REQUEST_BODY)
        .put(GROUP_REQUEST_FIELD, code).also {
            if (callExpires != null) it.put(CALL_REQUEST_EXPIRY, callExpires.toString())
        }
    override fun toString() = "GroupLink"
}

internal fun parseGroupLink(input: String): GroupLink? {
    if (input.length > 448) return null
    val callExpires = when {
        input.startsWith(GROUP_LINK_PATH) -> null
        input.startsWith(CALL_REQUEST_PATH) -> input.removePrefix(CALL_REQUEST_PATH).substringBefore('/')
            .takeIf(expiryPattern::matches)?.toLong() ?: return null
        else -> return null
    }
    val parts = input.removePrefix(if (callExpires == null) GROUP_LINK_PATH else "$CALL_REQUEST_PATH$callExpires/").split('/')
    if (parts.size != 2 || !codePattern.matches(parts[1])) return null
    return runCatching {
        val contact = Base64.getUrlDecoder().decode(parts[0]).decodeToString(throwOnInvalidSequence = true)
        GroupLink(contact, parts[1], callExpires).takeIf { it.url() == input }
    }.getOrNull()
}

internal fun readGroupRequest(content: JSONObject): String? {
    if (content.optString("msgtype") != "m.text" || content.optString("body") != GROUP_REQUEST_BODY ||
        content.keys().asSequence().any { it !in setOf("msgtype", "body", GROUP_REQUEST_FIELD, "m.mentions") }) return null
    return (content.opt(GROUP_REQUEST_FIELD) as? String)?.takeIf(codePattern::matches)
}

// Keep the original group payload strict. A call request has a distinct body and
// expiry, and resolves only against the host's separate single-approval record.
internal fun readInvitationRequest(content: JSONObject): MessengerGroupRequest? {
    readGroupRequest(content)?.let { return MessengerGroupRequest(it) }
    if (content.opt("msgtype") != "m.text" || content.opt("body") != CALL_REQUEST_BODY ||
        content.keys().asSequence().any { it !in setOf("msgtype", "body", GROUP_REQUEST_FIELD,
            CALL_REQUEST_EXPIRY, "m.mentions") }) return null
    val code = (content.opt(GROUP_REQUEST_FIELD) as? String)?.takeIf(codePattern::matches) ?: return null
    val expiry = (content.opt(CALL_REQUEST_EXPIRY) as? String)?.takeIf(expiryPattern::matches) ?: return null
    return MessengerGroupRequest(code, expiry.toLong())
}

// One link on this installation. Bind the host's chosen first guest to a
// verified direct room and identity, without putting either ID into the URL.
internal fun MessengerRoom.callRequestBinding(host: String): String? {
    val peer = peerId ?: return null
    val revision = contactKeyRevision ?: return null
    if (peer == host || !canPost || id.any(Char::isISOControl) || !permitsVerifiedDirectCall(id, peer) || !permitsCallLink() ||
        matrixUserId(peer) != peer || matrixUserId(host) != host || peer.substringAfter(':') != host.substringAfter(':')) return null
    return groupLinkBinding("call-request:$id", host, peer, revision.localReference())
}

internal fun callGroupReview(host: String, applicant: MessengerRoom, companion: MessengerRoom, eventId: String,
    request: MessengerGroupRequest, link: ActiveGroupLink): GroupReview? {
    if (!link.once || request.code != link.code || request.callExpires != link.expires ||
        companion.callRequestBinding(host) != link.binding || applicant.id == companion.id) return null
    val applicantBinding = applicant.callRequestBinding(host) ?: return null
    val peer = applicant.peerId ?: return null
    val other = companion.peerId ?: return null
    if (!validGroupInvitees(host, listOf(peer, other))) return null
    return GroupReview(companion.id, CALL_GROUP_TITLE, peer, eventId, host, link, other, applicantBinding)
}

// The actor's per-installation Matrix session directory is purged on sign-out and emergency erasure.
// Hashed filenames avoid storing room or contact IDs. Only random request references and expiries persist.
internal class GroupLinkStore(private val directory: File) {
    private fun file(scope: String, id: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray())
        return File(directory, scope + linkEncoder.encodeToString(hash))
    }

    fun current(room: String, now: Long = System.currentTimeMillis()): String? = active(room, now)?.code

    fun active(room: String, now: Long = System.currentTimeMillis()) = read(file("group-link-", room), now, false)

    fun activeCall(host: String, now: Long = System.currentTimeMillis()) = read(file("call-request-", host), now, true)

    private fun read(path: File, now: Long, call: Boolean): ActiveGroupLink? {
        if (!path.isFile || path.length() !in 78L..128L || now < 0L) return null
        // Earlier links have no proof of which admin permissions issued them.
        // Require a fresh link instead of rebinding one from before the update.
        val fields = path.readText().split(' ')
        if (fields.size != 5 || fields[2] !in setOf("once", "reuse") ||
            !bindingPattern.matches(fields[3]) || !codePattern.matches(fields[1])) return null
        val issued = fields[0].toLongOrNull()?.takeIf { it in 0L..now } ?: return null
        val lifetime = if (call) {
            if (fields[4] != "Call" || fields[2] != "once") return null
            CALL_REQUEST_LIFETIME
        } else GroupLinkDuration.entries.singleOrNull { it.name == fields[4] }?.millis ?: return null
        if (issued > Long.MAX_VALUE - lifetime || now - issued >= lifetime) return null
        return ActiveGroupLink(fields[1], issued + lifetime, fields[2] == "once", fields[3])
    }

    fun issue(room: String, binding: String, now: Long = System.currentTimeMillis(), once: Boolean = false,
        duration: GroupLinkDuration = GroupLinkDuration.Week): String =
        issue(file("group-link-", room), binding, now, once, duration.name, duration.millis)

    fun issueCall(host: String, binding: String, now: Long = System.currentTimeMillis()) =
        issue(file("call-request-", host), binding, now, true, "Call", CALL_REQUEST_LIFETIME)

    private fun issue(path: File, binding: String, now: Long, once: Boolean, label: String, lifetime: Long): String {
        require(bindingPattern.matches(binding) && now in 0L..Long.MAX_VALUE - lifetime)
        val code = linkEncoder.encodeToString(ByteArray(24).also(SecureRandom()::nextBytes))
        val next = File.createTempFile("issuing-", ".tmp", directory)
        try {
            val kind = if (once) "once" else "reuse"
            next.outputStream().use { it.write("$now $code $kind $binding $label".encodeToByteArray()); it.fd.sync() }
            Files.move(next.toPath(), path.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { next.delete() }
        return code
    }

    // Serialized by the repository gate. Consume before attempting the network write,
    // so an ambiguous response or app restart cannot turn one approval into two.
    fun claim(room: String, expected: ActiveGroupLink, binding: String, now: Long = System.currentTimeMillis()): Boolean {
        if (expected.binding != binding || active(room, now) != expected) return false
        if (expected.once) Files.delete(file("group-link-", room).toPath())
        return true
    }

    fun revoke(room: String) { Files.deleteIfExists(file("group-link-", room).toPath()) }
    fun claimCall(host: String, expected: ActiveGroupLink, binding: String, now: Long = System.currentTimeMillis()): Boolean {
        if (!expected.once || expected.binding != binding || activeCall(host, now) != expected) return false
        Files.delete(file("call-request-", host).toPath())
        return true
    }
    fun revokeCall(host: String) { Files.deleteIfExists(file("call-request-", host).toPath()) }
    fun decided(event: String) = file("group-decision-", event).exists()
    fun decide(event: String) = file("group-decision-", event).createNewFile()
}

internal fun mentionSuggestions(draft: String, room: MessengerRoom, ownId: String?): List<String> {
    if (!room.isGroup || !room.peerVerified || ownId == null || draft.isEmpty()) return emptyList()
    val search = draft.substringAfterLast(' ').substringAfterLast('\n')
    if (!search.startsWith("@") || search.length > 255 || ':' in search || search.drop(1).contains('@')) return emptyList()
    val prefix = search.drop(1)
    return room.members.filter {
        it.userId != ownId && it.verified && it.membership == MessengerMembership.Joined &&
            (it.userId.substringBefore(':').startsWith(search, true) ||
                it.label?.let { label -> safeGroupLabel(label) && label.startsWith(prefix, true) } == true)
    }.sortedWith(compareBy({ !it.userId.substringBefore(':').startsWith(search, true) }, { it.userId }))
        .map { it.userId }.distinct().take(GROUP_MAX_MEMBERS)
}

internal fun hasGroupMention(text: String, userId: String): Boolean =
    text.contains(userId) && Regex("(?<!\\S)" + Regex.escape(userId) + "(?=$|\\s|[,.!?)](?:$|\\s))").containsMatchIn(text)

internal fun JSONObject.addGroupMentions(room: MessengerRoom, text: String): JSONObject {
    if (!room.isGroup || !room.peerVerified || '@' !in text) return this
    val mentioned = room.members.filter { it.verified && it.membership == MessengerMembership.Joined && hasGroupMention(text, it.userId) }
        .map { it.userId }.distinct()
    if (mentioned.isNotEmpty()) put("m.mentions", JSONObject().put("user_ids", org.json.JSONArray(mentioned)))
    return this
}

internal enum class GroupLinkAction { Read, Create, CreateOnce, Revoke }
