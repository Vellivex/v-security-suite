package com.vellivex.messenger

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

internal const val SELF_ROOM_TITLE = "com.vellivex.notes.v1"

internal fun personalRoomIsSafe(
    account: String, creators: List<String>?, active: ULong, joined: ULong, invited: ULong, services: ULong,
    humans: List<String>,
): Boolean = creators == listOf(account) && active == 1uL && joined == 1uL && invited == 0uL &&
    services == 0uL && humans == listOf(account)

internal enum class InboxView(val title: String) {
    All("All"), Requests("Requests"), Unread("Unread"), Groups("Groups"), Archive("Archived"), Custom("Folder")
}

internal const val WALLPAPER_BYTES = 96 * 1024
private const val WALLPAPER_BUDGET = 640 * 1024

internal data class PersonalInbox(
    val folders: Map<String, Set<String>> = emptyMap(),
    val colours: Map<String, Int> = emptyMap(),
    val name: String = "",
    val about: String = "",
    val avatar: String = "",
    val wallpapers: Map<String, String> = emptyMap(),
    val separateRequests: Boolean = false,
    val privateContacts: Map<String, PrivateContact> = emptyMap(),
) {
    init {
        require(privateContacts.size <= 1_000 && privateContacts.keys.all { matrixUserId(it) == it })
        require(wallpapers.size <= 128 && wallpapers.values.sumOf { it.length.toLong() } <= WALLPAPER_BUDGET)
        require(wallpapers.all { (id, data) -> id.length in 1..512 && data.length in 8..(WALLPAPER_BYTES * 4 / 3) })
    }

    fun withWallpaper(id: String, jpeg: ByteArray?): PersonalInbox {
        if (jpeg == null) return copy(wallpapers = wallpapers - id)
        require(jpeg.size in 4..WALLPAPER_BYTES && jpeg[0] == 0xff.toByte() && jpeg[1] == 0xd8.toByte() &&
            jpeg[jpeg.size - 2] == 0xff.toByte() && jpeg.last() == 0xd9.toByte())
        return copy(wallpapers = wallpapers + (id to Base64.getEncoder().encodeToString(jpeg)))
    }

    fun editFolder(old: String?, title: String, roomIds: Set<String>): PersonalInbox {
        val key = title.trim()
        require(key.length in 1..32 && key.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })
        require(old == null || folders.containsKey(old))
        // A folder created before the Requests filter existed must remain editable.
        require(folders.keys.none { it != old && it.equals(key, true) } && InboxView.entries.none {
            it.title.equals(key, true) && !(it == InboxView.Requests && old == key)
        })
        val next = folders.toMutableMap()
        if (old != null) next.remove(old)
        next[key] = roomIds
        require(next.size <= 30)
        return copy(folders = next)
    }

    fun serialize(): ByteArray {
        val sets = JSONObject()
        folders.forEach { (key, rooms) -> sets.put(key, JSONArray(rooms.toList())) }
        return JSONObject().put("version", 1).put("folders", sets).put("colours", JSONObject(colours))
            .put("name", name).put("about", about).put("avatar", avatar)
            .apply {
                if (privateContacts.isNotEmpty()) put("contacts", JSONObject().apply {
                    privateContacts.forEach { (peer, card) -> put(peer, card.json()) }
                })
            }
            .apply { if (separateRequests) put("separateRequests", true) }
            .put("wallpapers", JSONObject(wallpapers)).toString().encodeToByteArray()
            .also { require(it.size <= 1024 * 1024) }
    }

    companion object {
        fun parse(bytes: ByteArray): PersonalInbox {
            require(bytes.size <= 1024 * 1024)
            val data = JSONObject(bytes.decodeToString())
            require(data.getInt("version") == 1)
            val folders = data.getJSONObject("folders")
            val colours = data.getJSONObject("colours")
            val photos = data.optJSONObject("wallpapers") ?: JSONObject()
            return PersonalInbox(folders.keys().asSequence().associateWith { key ->
                val array = folders.getJSONArray(key)
                (0 until array.length()).map { array.getString(it) }.toSet()
            }, colours.keys().asSequence().associateWith { colours.getInt(it) },
                data.getString("name"), data.getString("about"), data.getString("avatar"),
                photos.keys().asSequence().associateWith { photos.getString(it) },
                if (data.has("separateRequests")) data.opt("separateRequests") as? Boolean
                    ?: error("Invalid invitation preference") else false,
                if (data.has("contacts")) PrivateContact.read(data.getJSONObject("contacts")) else emptyMap())
        }
    }
}

internal fun visibleInboxRooms(rooms: List<MessengerRoom>, view: InboxView, ids: Set<String>, query: String,
    separateRequests: Boolean = false,
    contacts: Map<String, PrivateContact> = emptyMap()): List<MessengerRoom> =
    rooms.filter { room ->
        val pending = room.membership == MessengerMembership.Invited
        if (pending && separateRequests && view != InboxView.Requests) return@filter false
        val inView = when (view) {
            InboxView.All -> !room.archived
            InboxView.Requests -> pending
            InboxView.Unread -> room.unread && !room.archived
            InboxView.Groups -> room.isGroup && !room.archived
            InboxView.Archive -> room.archived
            InboxView.Custom -> room.id in ids && !room.archived
        }
        inView && (query.isBlank() || room.privateNickname(contacts)?.contains(query.trim(), true) == true ||
            room.title.contains(query.trim(), true) || room.peerId?.contains(query.trim(), true) == true ||
            (pending && room.isGroup && room.members.singleOrNull { it.membership == MessengerMembership.Joined }
                ?.userId?.contains(query.trim(), true) == true))
    }

// Bind an action to the actual inviter and room from the SDK. Display names
// and invitation text never establish identity or authorise a join.
internal data class InboxRequest(
    val account: String, val room: String, val inviter: String,
    val group: Boolean, val encrypted: Boolean, val verifiedInviter: Boolean,
) {
    override fun toString() = "InboxRequest(redacted)"

    fun current(state: MessengerState): Boolean =
        state.userId == account && state.recovery == MessengerRecovery.Ready &&
            state.rooms.singleOrNull { it.id == room }?.inboxRequest(account) == this

    // Use only already visible, verified groups. No membership query, history
    // fetch, verification request, read receipt or message goes to the inviter.
    fun sharedGroups(state: MessengerState): List<MessengerRoom> {
        if (!current(state)) return emptyList()
        return state.rooms.filter { chat ->
            chat.id != room && chat.isGroup && chat.peerId == null && !chat.selfNotes &&
                chat.membership == MessengerMembership.Joined && chat.encrypted && chat.peerVerified &&
                chat.canReadHistory && !chat.contactKeyChanged && !chat.contactComparison.requiresCheck &&
                chat.members.size in 2..GROUP_MAX_MEMBERS &&
                chat.members.distinctBy { it.userId }.size == chat.members.size &&
                chat.members.all { it.verified } &&
                chat.members.any { it.userId == account && it.membership == MessengerMembership.Joined } &&
                chat.members.any { it.userId == inviter && it.membership == MessengerMembership.Joined }
        }.distinctBy { it.id }
    }

    fun nameCollision(state: MessengerState, contacts: Map<String, PrivateContact> = emptyMap()): Boolean {
        if (group || !current(state)) return false
        val title = state.rooms.first { it.id == room }.title.trim()
        return title.isNotBlank() && state.rooms.any { chat ->
            !chat.isGroup && chat.membership == MessengerMembership.Joined &&
                (chat.selfNotes || (chat.peerVerified && !chat.contactKeyChanged &&
                    !chat.contactComparison.requiresCheck && chat.encrypted &&
                    chat.peerId != null && chat.peerId != inviter)) &&
                (chat.title.trim().equals(title, ignoreCase = true) ||
                    chat.privateNickname(contacts)?.equals(title, ignoreCase = true) == true)
        }
    }
}

internal fun MessengerRoom.inboxRequest(owner: String): InboxRequest? {
    if (membership != MessengerMembership.Invited || selfNotes || !BlockList.Groups.valid(id) ||
        matrixUserId(owner) != owner) return null
    // Before joining a group the SDK only exposes the inviter and this account.
    val sender = if (isGroup) {
        if (peerId != null || members.size != 2 ||
            members.none { it.userId == owner && it.membership == MessengerMembership.Invited }) return null
        members.singleOrNull { it.membership == MessengerMembership.Joined } ?: return null
    } else null
    val user = sender?.userId ?: peerId ?: return null
    if (user == owner || matrixUserId(user) != user || user.substringAfter(':') != owner.substringAfter(':')) return null
    return InboxRequest(owner, id, user, isGroup, encrypted, sender?.verified == true)
}

internal const val PROFILE_SHARE_FIELD = "com.vellivex.profile.v1"

// Each share is a one-off copy. Store neither the selection nor the recipient list.
internal class ProfileCopy(
    private val name: String = "",
    private val about: String = "",
    val photo: String = "",
) {
    fun matchesSaved(source: PersonalInbox): Boolean =
        (name.isNotBlank() || about.isNotBlank() || photo.isNotBlank()) &&
            name.length <= 50 && about.length <= 140 && photo.length <= 256 * 1024 &&
            (name.isEmpty() || name == source.name) &&
            (about.isEmpty() || about == source.about) &&
            (photo.isEmpty() || photo == source.avatar)

    fun label(owner: String): String = buildList {
        add("Profile update")
        add(owner)
        if (name.isNotBlank()) add("Name · $name")
        if (about.isNotBlank()) add("About · $about")
    }.joinToString("\n")

    fun photoBytes(): ByteArray {
        require(photo.length in 8..(256 * 1024))
        val bytes = Base64.getDecoder().decode(photo)
        require(bytes.size >= 4 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() &&
            bytes[bytes.size - 2] == 0xff.toByte() && bytes.last() == 0xd9.toByte())
        return bytes
    }
}

internal fun MessengerRoom.mayShareProfile(owner: String): Boolean =
    owner.isNotBlank() && !isGroup && !selfNotes && !peerId.isNullOrBlank() && peerId != owner &&
        membership == MessengerMembership.Joined && encrypted && peerVerified && canPost &&
        !contactKeyChanged && contactKeyRevision != null

internal fun MessengerRoom.sameProfileRecipient(owner: String, current: MessengerRoom?): Boolean =
    mayShareProfile(owner) && current != null && current.mayShareProfile(owner) &&
        id == current.id && peerId == current.peerId && contactKeyRevision == current.contactKeyRevision
