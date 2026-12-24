// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

// A second member can report a different directory view, without sharing a
// contact list, individual fingerprints, or a global identifier outside the
// group. This is an observation, never permission to trust a new key.
private const val VIEW_FIELD = "com.vellivex.member_keys.v1"

internal class RosterKeyView(val revision: Long, val digest: String) {
    init {
        require(revision > 0 && digest.length == 44)
        val bytes = Base64.getDecoder().decode(digest)
        require(bytes.size == 32 && Base64.getEncoder().encodeToString(bytes) == digest)
    }
    override fun toString() = "RosterKeyView(private)"
}

internal fun rosterKeyView(raw: JSONObject): RosterKeyView? {
    val obj = raw.optJSONObject(VIEW_FIELD) ?: return null
    if (obj.length() != 2) return null
    val n = obj.opt("rev")
    if (n !is Int && n !is Long) return null
    val digest = obj.opt("digest") as? String ?: return null
    return try { RosterKeyView((n as Number).toLong(), digest) }
        catch (_: IllegalArgumentException) { null }
}

// Validate the binding even when an out-of-order packet must wait for a
// future roster. An invalid or wrongly scoped claim is never evidence.
internal fun validRosterClaim(raw: JSONObject, revision: Long): Boolean =
    !raw.has(VIEW_FIELD) || rosterKeyView(raw)?.revision == revision

internal fun rosterMessageBody(raw: JSONObject): JSONObject {
    if (rosterKeyView(raw) == null) return raw
    return JSONObject(raw.toString()).also { it.remove(VIEW_FIELD) }
}

internal fun withRosterKeys(body: JSONObject, view: RosterKeyView?): JSONObject {
    require(!body.has(VIEW_FIELD))
    if (view == null) return body
    val result = JSONObject(body.toString()).put(VIEW_FIELD,
        JSONObject().put("rev",view.revision).put("digest",view.digest))
    return if (result.toString().encodeToByteArray().size <= 12 * 1024) result else body
}

internal fun localRosterView(group: PrivateRoster, owner: String,
    keys: Map<String,ContactKeyRevision>): RosterKeyView? {
    if (!group.direct || group.paused || group.status != PrivateRosterStatus.Joined ||
        group.revision <= 0 || group.id.isBlank() || group.members.size !in 3..GROUP_MAX_MEMBERS ||
        group.members.distinct().size != group.members.size || owner !in group.members ||
        group.creator !in group.members || keys.keys != group.members.toSet() ||
        keys.values.toSet().size != keys.size) return null
    val entries = JSONArray().put(VIEW_FIELD).put(group.id).put(group.creator).put(group.revision.toString())
    for (id in group.members.sorted()) {
        entries.put(id).put(keys.getValue(id).localReference()).put(id in group.readOnly).put(id in group.admins)
    }
    return RosterKeyView(group.revision,protectedDigest(entries.toString()))
}

internal data class RosterKeyCheck(val available: Boolean = false, val matching: Int = 0,
    val different: Boolean = false)

internal fun compareRosterViews(owner: String, group: PrivateRoster, local: RosterKeyView?,
    now: Long): RosterKeyCheck {
    if (!group.direct || group.paused || group.status != PrivateRosterStatus.Joined ||
        owner !in group.members || group.members.size !in 3..GROUP_MAX_MEMBERS) return RosterKeyCheck()
    val mine = local?.takeIf { it.revision == group.revision }
    if (group.keyConflict) return RosterKeyCheck(available = mine != null, different = true)
    val peers = mutableSetOf<String>()
    val claims = mutableSetOf<String>()
    for (post in group.messages) {
        val view = post.keyView ?: continue
        if (view.revision != group.revision || post.sender == owner || post.sender !in group.members ||
            post.sender in group.readOnly || post.expires <= now || !post.confirmed || post.uncertain) continue
        if (mine != null && view.digest != mine.digest) return RosterKeyCheck(available = true, different = true)
        peers.add(post.sender)
        claims.add(view.digest)
    }
    // Two authenticated writers can disagree even before the last direct
    // chat is ready. Agreement between writers cannot verify our own keys.
    return if (mine == null) RosterKeyCheck(different = peers.size > 1 && claims.size > 1)
        else RosterKeyCheck(available = true, matching = peers.size)
}
