// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

internal const val PRIVATE_CALL_FIELD = "com.vellivex.private_call"
internal const val PRIVATE_CALL_SETUP = "com.vellivex.call.setup.v1"
private const val CALL_WINDOW_MS = 3_600_000L
private val slotFormat = Regex("""vpc1\.([1-9][0-9]{12})\.([A-Za-z0-9_-]{43})""")
private val urlEncoder = Base64.getUrlEncoder().withoutPadding()

private fun canonicalDigest(value: String): Boolean = value.length == 43 && runCatching {
    val bytes = Base64.getUrlDecoder().decode(value)
    bytes.size == 32 && urlEncoder.encodeToString(bytes) == value
}.getOrDefault(false)

// The scope remains inside encrypted messages. The independently random slot is
// the only identifier given to the conferencing service. Never derive it from
// the chat ID, title, members, their devices or an invitation to a previous call.
internal fun privateCallScope(group: String, creator: String, joined: List<String>, revision: Long): String {
    require(group.isNotBlank() && joined.size in 2..GROUP_MAX_MEMBERS && creator in joined)
    require(joined.toSet().size == joined.size && joined.all {
        matrixUserId(it) == it && it.substringAfter(':') == creator.substringAfter(':')
    })
    val encoded = JSONArray(listOf("Vellivex private conference 1", group, creator, revision.toString()) + joined.sorted()).toString()
    return urlEncoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(encoded.encodeToByteArray()))
}

internal class PrivateCallInvite private constructor(val slot: String, val expires: Long,
    val scope: String, val video: Boolean) {
    val proofId = protectedDigest(JSONArray(listOf("Private call", slot, scope, video)).toString())
    private val label = if (video) "Video call invitation" else "Voice call invitation"

    override fun toString() = "PrivateCallInvite(redacted)"
    fun current(now: Long = System.currentTimeMillis()) =
        now > 0 && now < expires && expires - now <= CALL_WINDOW_MS + 60_000

    fun content(): JSONObject = JSONObject().put("msgtype","m.text").put("body",label)
        .put(PRIVATE_CALL_FIELD, JSONObject().put("v",1).put("slot",slot).put("scope",scope).put("video",video))

    fun fits(thread: PrivateRoster, owner: String, now: Long = System.currentTimeMillis()): Boolean {
        if (!current(now) || thread.paused || thread.keyConflict ||
            thread.status != PrivateRosterStatus.Joined || owner !in thread.members) return false
        if (scope != runCatching { privateCallScope(thread.id, thread.creator, thread.members, thread.revision) }.getOrNull()) return false
        return thread.messages.any {
            it.confirmed && it.sender in thread.members && it.sender !in thread.readOnly && it.expires > now &&
                it.at in (expires - CALL_WINDOW_MS - 60_000)..(now + 60_000) &&
                parse(it.content)?.proofId == proofId
        }
    }

    companion object {
        fun create(scope: String, video: Boolean, now: Long = System.currentTimeMillis()): PrivateCallInvite {
            require(canonicalDigest(scope) && now in 1_000_000_000_000L..(9_999_999_999_999L - CALL_WINDOW_MS))
            val expires = now + CALL_WINDOW_MS
            val suffix = urlEncoder.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
            return PrivateCallInvite("vpc1." + expires + "." + suffix, expires, scope, video)
        }

        fun parse(content: JSONObject): PrivateCallInvite? {
            if (content.length() != 3 || content.opt("msgtype") != "m.text") return null
            val data = content.optJSONObject(PRIVATE_CALL_FIELD) ?: return null
            if (data.length() != 4 || data.opt("v") != 1) return null
            val slot = data.opt("slot") as? String ?: return null
            val parts = slotFormat.matchEntire(slot) ?: return null
            val scope = data.opt("scope") as? String ?: return null
            if (!canonicalDigest(scope) || !canonicalDigest(parts.groupValues[2])) return null
            val video = data.opt("video") as? Boolean ?: return null
            return PrivateCallInvite(slot, parts.groupValues[1].toLong(), scope, video)
                .takeIf { content.opt("body") == it.label }
        }
    }
}

// The direct room is an SDK rendering context only. It never names a private
// call to the provider, appears in a proof or receives conference room writes.
internal class PrivateCallRoute(
    val invitation: PrivateCallInvite,
    val ticket: suspend () -> JSONObject,
) {
    override fun toString() = "PrivateCallRoute(redacted)"
}

internal fun privateTicketRequest(invitation: PrivateCallInvite, service: ConferenceService,
    local: ConferenceDevice): JSONObject {
    require(invitation.current() && service.permitsPrivateCalls() && local.valid())
    return JSONObject().put("room_id", invitation.slot).put("slot_id","m.call#ROOM")
        .put("url",service.sfu).put("member_id", local.user + ":" + local.device)
}

internal fun ConferenceService.permitsPrivateCalls(): Boolean =
    privateInvites && volatileMembership && permittedForSession() && (
        (homeserver == "https://messenger.vellivex.com" && sfu == "wss://messenger.vellivex.com") ||
            (BuildConfig.DEBUG && homeserver == CONFERENCE_FIXTURE_ORIGIN && sfu == "wss://localhost:8449"))
