package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

// Matrix room name/topic state is public to the homeserver. Only this fixed name and the
// opaque event reference belong there. The referenced m.notice goes through SDK room encryption.
internal const val PRIVATE_GROUP_NAME = "Vellivex group"
internal const val GROUP_PROFILE_FIELD = "com.vellivex.group_profile.v1"
private const val PROFILE_NOTICE = "Group details updated"
private const val REFERENCE_PREFIX = "com.vellivex.group.v1/"
private val profileEventId = Regex("""\$[A-Za-z0-9_-]{1,254}""")

internal fun groupProfileTopic(eventId: String): String {
    require(profileEventId.matches(eventId))
    return REFERENCE_PREFIX + eventId
}

internal fun groupProfileReference(topic: String): String? =
    topic.takeIf { it.startsWith(REFERENCE_PREFIX) }?.removePrefix(REFERENCE_PREFIX)?.takeIf(profileEventId::matches)

internal fun validPrivateGroupName(name: String): Boolean =
    normalizedGroupName(name) == name && name != SELF_ROOM_TITLE && name != PRIVATE_GROUP_NAME &&
        name.encodeToByteArray().decodeToString() == name

internal data class GroupProfileText(val name: String, val description: String) {
    init {
        require(validPrivateGroupName(name) && safeGroupDescription(description) &&
            description.encodeToByteArray().decodeToString() == description)
    }
}

// Current join event IDs (inside ciphertext) let a returning member distinguish their new
// membership from a previous stay. Never enable shared room history to bootstrap the title.
internal data class GroupProfile(val text: GroupProfileText, val joins: Set<String>) {
    init {
        require(joins.size in 2..GROUP_MAX_MEMBERS && joins.all(profileEventId::matches))
    }

    fun encryptedContent(roomId: String): JSONObject = JSONObject()
        .put("msgtype", "m.notice").put("body", PROFILE_NOTICE)
        .put(GROUP_PROFILE_FIELD, JSONObject().put("room", roomId).put("name", text.name)
            .put("description", text.description).put("joins", JSONArray(joins.sorted())))
}

internal data class GroupProfileSource(
    val room: String, val creator: String, val self: String, val joins: Map<String, String>,
    val serverName: String, val topic: String, val canPublish: Boolean,
) {
    val reference: String? = groupProfileReference(topic)
    val legacy get() = serverName != PRIVATE_GROUP_NAME && reference == null
    // The topic write and the subsequent generic room name are separate Matrix
    // operations. The second can fail or be interrupted by a process restart.
    val nameStillPublic get() = serverName != PRIVATE_GROUP_NAME && reference != null
    val eligible get() = self in joins && creator in joins && joins.size in 1..GROUP_MAX_MEMBERS &&
        joins.values.toSet().size == joins.size && joins.values.all(profileEventId::matches)
    val writable get() = eligible && self == creator && canPublish && joins.size > 1
    val initial get() = serverName == PRIVATE_GROUP_NAME && topic.isEmpty()

    // Legacy state is an untrusted suggestion only in the creator's migration editor. A stale
    // public name must never be used to fill in missing encrypted details or an invitation.
    fun legacyForEditing(): GroupProfileText? {
        if (!legacy || !writable || !validPrivateGroupName(serverName)) return null
        val description = topic.takeIf { safeGroupDescription(it) && it.encodeToByteArray().decodeToString() == it }.orEmpty()
        return GroupProfileText(serverName, description)
    }

    fun canRead(profile: GroupProfile): Boolean = eligible && joins[self] in profile.joins

    // Departures alone do not generate traffic. A new join or a changed membership state
    // needs a new ciphertext because joined-only history excludes earlier room events.
    fun needsReissue(profile: GroupProfile): Boolean =
        writable && reference != null && canRead(profile) && joins.values.any { it !in profile.joins }
}

// Called only after strict Matrix decryption and shield checks. Never follow a pointer to
// another sender, a member's forwarded copy, an edit, or content bound to a different room.
internal fun authenticatedGroupProfile(
    source: GroupProfileSource, eventId: String, sender: String, content: JSONObject,
): GroupProfile? {
    if (!source.eligible || source.reference != eventId || sender != source.creator ||
        content.opt("msgtype") != "m.notice" || content.opt("body") != PROFILE_NOTICE ||
        content.keys().asSequence().any { it !in setOf("body", "msgtype", GROUP_PROFILE_FIELD, "m.mentions") }) return null
    val profile = content.optJSONObject(GROUP_PROFILE_FIELD) ?: return null
    if (profile.length() != 4 || profile.opt("room") != source.room) return null
    val name = profile.opt("name") as? String ?: return null
    val description = profile.opt("description") as? String ?: return null
    val joins = profile.optJSONArray("joins") ?: return null
    if (joins.length() !in 2..GROUP_MAX_MEMBERS) return null
    val ids = mutableSetOf<String>()
    for (i in 0 until joins.length()) if (!ids.add(joins.opt(i) as? String ?: return null)) return null
    return try { GroupProfile(GroupProfileText(name, description), ids) } catch (_: IllegalArgumentException) { null }
}

// Accessed only under the repository gate. A successful send is never enqueued for retry.
// At most one profile job runs at a time per session. Failed automatic publications stop
// after three attempts for the same state. Owners can explicitly save a fresh update.
internal class GroupProfileSync {
    private data class Cached(val creator: String, val eventId: String, val value: GroupProfile)
    private data class Attempt(val source: GroupProfileSource, val count: Int, val retryAt: Long, val loading: Boolean = false, val completed: Boolean = false)
    private val recent = mutableMapOf<String, Attempt>()
    private val cached = mutableMapOf<String, Cached>()
    private var busy = false

    fun remember(room: String, creator: String, eventId: String, profile: GroupProfile) {
        cached[room] = Cached(creator, eventId, profile)
    }

    fun known(source: GroupProfileSource): GroupProfile? =
        cached[source.room]?.takeIf { it.creator == source.creator && it.eventId == source.reference }?.value

    fun visible(source: GroupProfileSource, draft: String?): GroupProfileText? {
        if (!source.eligible) return null
        if (source.initial && source.creator == source.self && draft != null && validPrivateGroupName(draft))
            return GroupProfileText(draft, "")
        return known(source)?.takeIf(source::canRead)?.text
    }

    fun begin(source: GroupProfileSource, draft: String?, now: Long): Boolean {
        if (busy || !source.eligible) return false
        val known = known(source)
        val load = source.reference != null && known == null
        if (!load && !(source.initial && source.writable && draft != null) &&
            !(known != null && source.needsReissue(known))) return false
        val previous = recent[source.room]
        if (previous != null && (now < previous.retryAt || previous.completed && previous.source == source)) return false
        val count = previous?.takeIf { it.source == source && it.loading == load }?.count ?: 0
        if (!load && count >= 3) return false
        recent[source.room] = Attempt(source, count + 1, now + when {
            !load -> 12_000L
            count < 3 -> 3_000L
            else -> 60_000L
        }, loading = load)
        busy = true
        return true
    }

    fun stillPending(source: GroupProfileSource): Boolean =
        busy && recent[source.room]?.let { it.source == source && !it.completed } == true

    fun finish() { busy = false }
    fun published(source: GroupProfileSource, now: Long) {
        recent[source.room] = Attempt(source, 3, now + 10_000L, completed = true)
    }

    fun forget(room: String) {
        cached.remove(room)
        recent.remove(room)
    }
}

// The homeserver still learns membership, who updates their display name and an event ID.
// Existing plaintext labels are read for migration only. Never send one as member state.
internal const val GROUP_LABEL_FIELD = "com.vellivex.group_label.v1"
private const val LABEL_NOTICE = "Group label updated"
private const val LABEL_PREFIX = "com.vellivex.label.v1/"

internal fun groupLabelPointer(eventId: String): String {
    require(profileEventId.matches(eventId))
    return LABEL_PREFIX + eventId
}

internal fun groupLabelReference(display: String?): String? =
    display?.takeIf { it.startsWith(LABEL_PREFIX) }?.removePrefix(LABEL_PREFIX)?.takeIf(profileEventId::matches)

internal fun groupLabelContent(room: String, owner: String, label: String): JSONObject {
    require(label.isNotEmpty() && safeGroupLabel(label))
    return JSONObject().put("msgtype", "m.notice").put("body", LABEL_NOTICE)
        .put(GROUP_LABEL_FIELD, JSONObject().put("room", room).put("owner", owner).put("label", label))
}

// Only resolve after a strictly authenticated, unedited SDK event from this member.
internal data class GroupLabelKey(val room: String, val owner: String, val event: String) {
    init { require(profileEventId.matches(event)) }

    fun read(content: JSONObject): String? {
        if (content.opt("msgtype") != "m.notice" || content.opt("body") != LABEL_NOTICE ||
            content.keys().asSequence().any { it !in setOf("body", "msgtype", GROUP_LABEL_FIELD, "m.mentions") }) return null
        val details = content.optJSONObject(GROUP_LABEL_FIELD) ?: return null
        if (details.length() != 3 || details.opt("room") != room || details.opt("owner") != owner) return null
        return (details.opt("label") as? String)?.takeIf { it.isNotEmpty() && safeGroupLabel(it) }
    }
}

// Session memory only. Resolve one pointer at a time in the open group. A missing event
// or an unreadable key never forces a whole roster to be fetched again on every sync.
internal class GroupLabelCache {
    private val entries = linkedMapOf<GroupLabelKey, String>()
    private val retries = mutableMapOf<GroupLabelKey, Long>()
    private var pending: GroupLabelKey? = null

    fun known(key: GroupLabelKey): String? = entries[key]

    fun begin(key: GroupLabelKey, now: Long): Boolean {
        if (pending != null || known(key) != null || now < (retries[key] ?: 0L)) return false
        retries.entries.removeAll { it.value <= now }
        retries[key] = now + 60_000L
        pending = key
        return true
    }

    fun remember(key: GroupLabelKey, value: String) {
        require(value.isNotEmpty() && safeGroupLabel(value))
        entries.keys.removeAll { it.room == key.room && it.owner == key.owner }
        if (entries.size >= 500) entries.remove(entries.keys.first())
        entries[key] = value
        retries.remove(key)
    }

    fun finish() { pending = null }

    fun forget(room: String) {
        entries.keys.removeAll { it.room == room }
        retries.keys.removeAll { it.room == room }
    }
}
