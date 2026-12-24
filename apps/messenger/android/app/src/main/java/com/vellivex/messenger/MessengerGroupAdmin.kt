package com.vellivex.messenger

import org.json.JSONObject
import org.matrix.rustcomponents.sdk.Session
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

private const val GROUP_ADMIN = 50
private const val ENCRYPTED_EVENT = "m.room.encrypted"

internal enum class GroupEdit { Promote, Demote, Remove, AdminPosting, EveryonePosting, AdminInvites, CreatorInvites, Description, Title, Label, HideOldName }

internal data class GroupChange(val action: GroupEdit, val member: String = "", val text: String = "",
    val replaceUnavailable: Boolean = false)

internal fun safeGroupDescription(value: String): Boolean =
    value.length <= 240 && value.none {
        it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() || it in '\u2028'..'\u2029'
    }

private const val GROUP_LABEL_PREFIX = "Vellivex label · "

internal fun safeGroupLabel(value: String): Boolean = value.length <= 32 && value == value.trim() &&
    value.encodeToByteArray().decodeToString() == value &&
    value.none { it == '@' || it == ':' } && safeGroupDescription(value) &&
    value.lowercase() !in setOf("admin", "owner", "creator", "administrator", "verified")

internal fun groupLabelFromDisplay(value: String?): String? = value?.takeIf { it.startsWith(GROUP_LABEL_PREFIX) }
    ?.removePrefix(GROUP_LABEL_PREFIX)?.takeIf { it.isNotBlank() && safeGroupLabel(it) }

// Matrix v12 creators are implicit and must never be written to the users map.
// Earlier room versions continue to enforce the creator's actual power level.
internal class GroupPermissions(private val power: JSONObject, private val creators: Set<String>) {
    private val users = power.optJSONObject("users") ?: JSONObject()
    private val events = power.optJSONObject("events") ?: JSONObject()
    private val ordinary = power.optInt("users_default", 0)
    private fun level(id: String) = if (id in creators) Int.MAX_VALUE else users.optInt(id, ordinary)
    private val posting = events.optInt(ENCRYPTED_EVENT, power.optInt("events_default", 0))
    private val invitation = power.optInt("invite", 0)
    val adminInvites get() = invitation == GROUP_ADMIN
    val restricted get() = posting > ordinary
    fun mayPost(id: String) = level(id) >= posting
    fun isAdmin(id: String) = level(id) >= GROUP_ADMIN
    fun isOwner(id: String) = id in creators
    fun role(id: String) = when {
        isOwner(id) -> "Creator"
        isAdmin(id) -> "Admin"
        else -> "Member"
    }

    fun allows(actor: String, change: GroupChange, members: List<MessengerGroupMember>): Boolean {
        if (members.none { it.userId == actor && it.membership == MessengerMembership.Joined }) return false
        if (change.action == GroupEdit.Label) return change.member == actor && members.all { it.verified } &&
            safeGroupLabel(change.text) && (change.text.isEmpty() || mayPost(actor) &&
                members.count { it.membership == MessengerMembership.Joined } >= 2)
        if (!isAdmin(actor)) return false
        when (change.action) {
            GroupEdit.AdminInvites, GroupEdit.CreatorInvites -> return isOwner(actor) &&
                ordinary == 0 && invitation in setOf(GROUP_ADMIN, 100) && (change.action == GroupEdit.AdminInvites) != adminInvites &&
                (change.action == GroupEdit.CreatorInvites || members.all { it.verified })
            GroupEdit.AdminPosting, GroupEdit.EveryonePosting -> return isOwner(actor) && ordinary == 0 &&
                power.optInt("events_default", 0) == 0 && posting in setOf(0, GROUP_ADMIN) &&
                (change.action == GroupEdit.AdminPosting) != restricted
            GroupEdit.HideOldName -> return isOwner(actor) && members.all { it.verified } &&
                change.text.isEmpty() && change.member.isEmpty()
            GroupEdit.Description, GroupEdit.Title -> return isOwner(actor) && members.all { it.verified } &&
                if (change.action == GroupEdit.Title) validPrivateGroupName(change.text) else safeGroupDescription(change.text)
            else -> Unit
        }
        val target = members.singleOrNull { it.userId == change.member } ?: return false
        if (actor == target.userId || isOwner(target.userId) || level(actor) <= level(target.userId)) return false
        return when (change.action) {
            GroupEdit.Remove -> !isAdmin(target.userId) && level(actor) >= power.optInt("kick", 50)
            GroupEdit.Promote -> isOwner(actor) && ordinary == 0 && level(target.userId) == 0 &&
                target.membership == MessengerMembership.Joined && target.verified &&
                members.all { it.verified } && power.optInt("invite", 0) in setOf(50, 100) &&
                power.optInt("kick", 50) == 50 && power.optInt("state_default", 50) > GROUP_ADMIN &&
                events.optInt("m.room.power_levels", power.optInt("state_default", 50)) > GROUP_ADMIN
            GroupEdit.Demote -> isOwner(actor) && level(target.userId) == GROUP_ADMIN && ordinary == 0
            else -> false
        }
    }

    fun updated(actor: String, change: GroupChange, members: List<MessengerGroupMember>): JSONObject {
        require(allows(actor, change, members))
        // Retain conference, notification and any future/unrecognised fields verbatim.
        val copy = JSONObject(power.toString())
        return when (change.action) {
            GroupEdit.Promote -> copy.put("users", JSONObject(users.toString()).put(change.member, GROUP_ADMIN))
            GroupEdit.AdminInvites -> copy.put("invite", GROUP_ADMIN)
            GroupEdit.CreatorInvites -> copy.put("invite", 100)
            GroupEdit.Demote -> copy.put("users", JSONObject(users.toString()).apply { remove(change.member) })
            GroupEdit.AdminPosting, GroupEdit.EveryonePosting -> copy.put("events",
                JSONObject(events.toString()).put(ENCRYPTED_EVENT, if (change.action == GroupEdit.AdminPosting) GROUP_ADMIN else 0))
            else -> error("This action does not edit group permissions.")
        }
    }
}

internal data class GroupDetails(val roomId: String, val actor: String, val roles: GroupPermissions,
    val revision: String, val description: String, val members: List<MessengerGroupMember>,
    val profile: GroupProfileSource? = null, val title: String = "",
    val ownLabelReference: String? = null, val ownMembership: String? = null,
    val hasLocalLink: Boolean = false, val ownLegacyLabel: String? = null) {
    val editableLabel get() = members.singleOrNull { it.userId == actor && it.membership == MessengerMembership.Joined }
        ?.takeIf { members.all { member -> member.verified } }
        ?.let { it.label ?: ownLegacyLabel?.takeIf { ownLabelReference == null && ownMembership != null } }
    val unavailable get() = title.isEmpty() && profile?.reference != null

    // A creator with a new membership must explicitly supply a replacement. Never
    // restore a cached name or description from a previous stay on their behalf.
    fun permitsProfileChange(change: GroupChange): Boolean {
        val source = profile ?: return false
        if (!source.writable || source.room != roomId || source.self != actor || !roles.isOwner(actor) ||
            !roles.allows(actor, change, members) || unavailable != change.replaceUnavailable) return false
        return when (change.action) {
            GroupEdit.Title -> title.isNotEmpty() || source.initial || unavailable
            GroupEdit.Description -> title.isNotEmpty()
            GroupEdit.HideOldName -> source.nameStillPublic && validPrivateGroupName(title)
            else -> false
        }
    }
}

private fun sameState(a: Any?, b: Any?): Boolean = when {
    a is JSONObject && b is JSONObject -> a.length() == b.length() &&
        a.keys().asSequence().all { b.has(it) && sameState(a.get(it), b.get(it)) }
    else -> a == b
}

internal class GroupAdminHttp(origin: String, private val session: Session, roomId: String) {
    private val base = origin + "/_matrix/client/v3/rooms/" + encode(roomId)
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    fun apply(details: GroupDetails, change: GroupChange, power: JSONObject) {
        val actor = details.actor
        require(change.action !in setOf(GroupEdit.Title, GroupEdit.Description, GroupEdit.HideOldName))
        require(session.userId == actor && details.roles.allows(actor, change, details.members))
        val path = "state/m.room.power_levels"
        // Avoid overwriting a newer permission edit while waiting for local SDK sync.
        if (!sameState(request(path), power)) throw MessengerFailure("Group permissions changed. Reopen group settings.")
        if (change.member.isNotEmpty()) {
            val remote = request("state/m.room.member/" + encode(change.member))
            val previous = details.members.single { it.userId == change.member }
            val expected = if (previous.membership == MessengerMembership.Joined) "join" else "invite"
            require(remote.optString("membership") == expected)
        }
        when (change.action) {
            GroupEdit.Label -> error("Group labels are updated by the active member through the SDK.")
            GroupEdit.Remove -> request("kick", "POST", JSONObject().put("user_id", change.member))
            GroupEdit.Title, GroupEdit.Description, GroupEdit.HideOldName -> error("Group details require encrypted SDK events.")
            else -> request(path, "PUT", details.roles.updated(actor, change, details.members))
        }
    }

    private fun request(path: String, method: String = "GET", body: JSONObject? = null): JSONObject {
        val http = URI("$base/$path").toURL().openConnection() as HttpURLConnection
        try {
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
            http.connectTimeout = 6_000
            http.readTimeout = 8_000
            http.requestMethod = method
            http.setRequestProperty("Authorization", "Bearer ${session.accessToken}")
            http.setRequestProperty("Accept", "application/json")
            if (body != null) {
                http.setRequestProperty("Content-Type", "application/json")
                http.doOutput = true
                val bytes = body.toString().encodeToByteArray()
                http.setFixedLengthStreamingMode(bytes.size)
                http.outputStream.use { it.write(bytes) }
            }
            if (http.responseCode != 200) throw MessengerFailure("Could not change the group. Check your role and connection.")
            val out = ByteArrayOutputStream()
            http.inputStream.use { input ->
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(count > 0 && out.size() + count <= 96 * 1024)
                    out.write(buffer, 0, count)
                }
            }
            return JSONObject(out.toString("UTF-8"))
        } finally { http.disconnect() }
    }
}
