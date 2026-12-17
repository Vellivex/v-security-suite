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
    All("All"), Unread("Unread"), Groups("Groups"), Archive("Archived"), Custom("Folder")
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
) {
    init {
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
        require(folders.keys.none { it != old && it.equals(key, true) } && InboxView.entries.none { it.title.equals(key, true) })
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
                photos.keys().asSequence().associateWith { photos.getString(it) })
        }
    }
}

internal fun visibleInboxRooms(rooms: List<MessengerRoom>, view: InboxView, ids: Set<String>, query: String): List<MessengerRoom> =
    rooms.filter { room ->
        val inView = when (view) {
            InboxView.All -> !room.archived
            InboxView.Unread -> room.unread && !room.archived
            InboxView.Groups -> room.isGroup && !room.archived
            InboxView.Archive -> room.archived
            InboxView.Custom -> room.id in ids && !room.archived
        }
        inView && (query.isBlank() || room.title.contains(query.trim(), true) || room.peerId?.contains(query.trim(), true) == true)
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
