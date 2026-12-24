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

// Evaluate the existing local snapshot without fetching memberships or disclosing folder names.
internal data class FolderRules(
    val direct: Boolean = false,
    val groups: Boolean = false,
    val excluded: Set<String> = emptySet(),
) {
    fun includes(room: MessengerRoom, chosen: Set<String>): Boolean = when {
        room.membership != MessengerMembership.Joined || room.id in excluded -> false
        room.id in chosen -> true
        room.selfNotes -> false
        room.isGroup -> groups
        else -> direct && room.peerId != null
    }

    fun json() = JSONObject().put("direct", direct).put("groups", groups).put("excluded", JSONArray(excluded.toList()))
    override fun toString() = "FolderRules(redacted)"

    companion object {
        fun parse(item: JSONObject) = FolderRules(
            item.get("direct") as Boolean, item.get("groups") as Boolean, item.getJSONArray("excluded").strings().toSet())
    }
}

private fun JSONArray.strings() = List(length()) { get(it) as String }

internal const val WALLPAPER_BYTES = 96 * 1024
private const val WALLPAPER_BUDGET = 640 * 1024

// Only message bodies change. Compose applies Android font scaling to both dimensions.
internal enum class MessageTextSize(val key: String, val label: String, val fontSp: Int, val lineSp: Int) {
    Smaller("small", "Smaller", 14, 20),
    SystemDefault("system", "System default", 16, 23),
    Larger("large", "Larger", 20, 29),
}

internal data class PersonalInbox(
    val folders: Map<String, Set<String>> = emptyMap(),
    val colours: Map<String, Int> = emptyMap(),
    val name: String = "",
    val about: String = "",
    val avatar: String = "",
    val wallpapers: Map<String, String> = emptyMap(),
    val separateRequests: Boolean = false,
    val privateContacts: Map<String, PrivateContact> = emptyMap(),
    // JSONObject key order is unspecified. A separate list also makes reorder-only changes visible to Compose.
    val folderOrder: List<String> = folders.keys.toList(),
    val folderRules: Map<String, FolderRules> = emptyMap(),
    val hideInboxPreviews: Boolean = false,
    val messageTextSize: MessageTextSize = MessageTextSize.SystemDefault,
) {
    init {
        require(folders.size <= 30 && folderOrder.size == folders.size && folderOrder.toSet() == folders.keys)
        require(folderRules.all { (key, rule) -> key in folders && rule.excluded.none { it in folders.getValue(key) } })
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

    fun editFolder(old: String?, title: String, roomIds: Set<String>,
        rules: FolderRules = folderRules[old] ?: FolderRules(),
        position: Int = if (old == null) folders.size else folderOrder.indexOf(old)): PersonalInbox {
        val key = title.trim()
        require(key.length in 1..32 && key.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })
        require(old == null || folders.containsKey(old))
        // A folder created before the Requests filter existed must remain editable.
        require(folders.keys.none { it != old && it.equals(key, true) } && InboxView.entries.none {
            it.title.equals(key, true) && !(it == InboxView.Requests && old == key)
        })
        val order = folderOrder.filterNot { it == old }.toMutableList()
        require(position in 0..order.size)
        order.add(position, key)
        val nextRules = folderRules.toMutableMap()
        if (old != null) nextRules.remove(old)
        if (rules != FolderRules()) nextRules[key] = rules
        return copy(folders = folders.filterKeys { it != old } + (key to roomIds),
            folderOrder = order, folderRules = nextRules)
    }

    fun removeFolder(key: String): PersonalInbox = copy(folders = folders - key,
        folderOrder = folderOrder - key, folderRules = folderRules - key)

    override fun toString() = "PersonalInbox(redacted)"

    fun serialize(): ByteArray {
        val sets = JSONObject()
        folders.forEach { (key, rooms) -> sets.put(key, JSONArray(rooms.toList())) }
        return JSONObject().put("version", 1).put("folders", sets).put("colours", JSONObject(colours))
            .put("name", name).put("about", about).put("avatar", avatar)
            .apply {
                if (folderOrder.size > 1) put("folderOrder", JSONArray(folderOrder))
                if (folderRules.isNotEmpty()) put("folderRules", JSONObject().apply {
                    folderRules.forEach { (key, rule) -> put(key, rule.json()) }
                })
            }
            .apply {
                if (privateContacts.isNotEmpty()) put("contacts", JSONObject().apply {
                    privateContacts.forEach { (peer, card) -> put(peer, card.json()) }
                })
            }
            .apply {
                if (separateRequests) put("separateRequests", true)
                if (hideInboxPreviews) put("hideInboxPreviews", true)
                if (messageTextSize != MessageTextSize.SystemDefault) put("messageTextSize", messageTextSize.key)
            }
            .put("wallpapers", JSONObject(wallpapers)).toString().encodeToByteArray()
            .also { require(it.size <= 1024 * 1024) }
    }

    companion object {
        fun parse(bytes: ByteArray): PersonalInbox {
            require(bytes.size <= 1024 * 1024)
            val data = JSONObject(bytes.decodeToString())
            require(data.getInt("version") == 1)
            val folders = data.getJSONObject("folders")
            val members = folders.keys().asSequence().associateWith { key -> folders.getJSONArray(key).strings().toSet() }
            val order = if (data.has("folderOrder")) data.getJSONArray("folderOrder").strings() else members.keys.toList()
            val rules = if (data.has("folderRules")) data.getJSONObject("folderRules") else JSONObject()
            val colours = data.getJSONObject("colours")
            val photos = data.optJSONObject("wallpapers") ?: JSONObject()
            return PersonalInbox(members, colours.keys().asSequence().associateWith { colours.getInt(it) },
                data.getString("name"), data.getString("about"), data.getString("avatar"),
                photos.keys().asSequence().associateWith { photos.getString(it) },
                if (data.has("separateRequests")) data.opt("separateRequests") as? Boolean
                    ?: error("Invalid invitation preference") else false,
                if (data.has("contacts")) PrivateContact.read(data.getJSONObject("contacts")) else emptyMap(),
                order, rules.keys().asSequence().associateWith { key -> FolderRules.parse(rules.getJSONObject(key)) },
                if (data.has("hideInboxPreviews")) data.opt("hideInboxPreviews") as? Boolean
                    ?: error("Invalid inbox preview preference") else false,
                MessageTextSize.entries.firstOrNull { it.key == data.opt("messageTextSize") }
                    ?: MessageTextSize.SystemDefault)
        }
    }
}

internal fun visibleInboxRooms(rooms: List<MessengerRoom>, view: InboxView, ids: Set<String>, query: String,
    separateRequests: Boolean = false,
    contacts: Map<String, PrivateContact> = emptyMap(),
    rules: FolderRules = FolderRules()): List<MessengerRoom> =
    rooms.filter { room ->
        val pending = room.membership == MessengerMembership.Invited
        if (pending && separateRequests && view != InboxView.Requests) return@filter false
        val inView = when (view) {
            InboxView.All -> !room.archived
            InboxView.Requests -> pending
            InboxView.Unread -> room.unread && !room.archived
            InboxView.Groups -> room.isGroup && !room.archived
            InboxView.Archive -> room.archived
            InboxView.Custom -> !room.archived && rules.includes(room, ids)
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

// These overrides never travel with the user's profile or backup. A missing
// field follows the SDK's existing value, including labels set before upgrade.
// An explicit false must override a server label just as an explicit true does.
internal data class InboxMark(
    val pinned: Boolean? = null,
    val archived: Boolean? = null,
    val unread: Boolean? = null,
    val readCount: ULong = 0uL,
    val readTime: Long = 0L,
) {
    init {
        require(readTime >= 0 && (unread == false || (readCount == 0uL && readTime == 0L)))
        require(readCount > 0uL || readTime == 0L)
    }

    // Clearing a local badge must never indefinitely suppress future messages.
    // Compare both SDK count and the last inbound event time. When an SDK
    // snapshot is incomplete, prefer a visible unread badge over losing one.
    fun unreadAt(marked: Boolean, count: ULong, latestIncoming: Long?): Boolean = when (unread) {
        true -> true
        null -> marked || count > 0uL
        false -> count > 0uL && (count != readCount || latestIncoming == null ||
            (latestIncoming != 0L && latestIncoming != readTime))
    }

    fun needsStamp(count: ULong) = unread == false && count > 0uL && count == readCount

    fun edit(sync: Boolean, pin: Boolean?, archive: Boolean?, mark: Boolean?,
        count: ULong = 0uL, time: Long = 0L): InboxMark {
        val clear = mark == false && !sync
        return copy(
            pinned = if (pin == null) pinned else pin.takeUnless { sync },
            archived = if (archive == null) archived else archive.takeUnless { sync },
            unread = if (mark == null) unread else mark.takeUnless { sync },
            readCount = if (mark == null) readCount else if (clear) count else 0uL,
            readTime = if (mark == null) readTime else if (clear && count > 0uL) time else 0L,
        )
    }

    fun json() = JSONObject().apply {
        pinned?.let { put("p", it) }
        archived?.let { put("a", it) }
        unread?.let { put("u", it) }
        if (unread == false) put("count", readCount.toString()).put("time", readTime)
    }
    override fun toString() = "InboxMark(private)"

    companion object {
        fun parse(json: JSONObject): InboxMark {
            fun bit(key: String) = if (json.has(key)) json.get(key) as Boolean else null
            val unread = bit("u")
            val count = if (unread == false) (json.get("count") as String).toULong() else 0uL
            val time = if (unread == false) {
                val value = json.get("time")
                require(value is Int || value is Long)
                (value as Number).toLong()
            } else 0L
            val item = InboxMark(bit("p"), bit("a"), unread, count, time)
            require(item != InboxMark() && item.json().length() == json.length())
            return item
        }
    }
}

internal class InboxMarks(val sync: Boolean = false, entries: Map<String, InboxMark> = emptyMap()) {
    private val rows = entries.toMap()
    init {
        require(rows.size <= 8192 && rows.all { (id, item) -> BlockList.Groups.valid(id) && item != InboxMark() })
    }

    operator fun get(id: String): InboxMark = rows[id] ?: InboxMark()
    fun syncFuture(enabled: Boolean) = InboxMarks(enabled, rows)
    fun sameSettings(other: InboxMarks) = sync == other.sync && rows == other.rows

    fun apply(changes: Map<String, InboxMark>): InboxMarks {
        val updated = rows.toMutableMap()
        for ((id, mark) in changes) {
            require(BlockList.Groups.valid(id))
            if (mark == InboxMark()) updated.remove(id) else updated[id] = mark
        }
        return InboxMarks(sync, updated)
    }

    fun encode(): ByteArray {
        val saved = JSONObject()
        rows.forEach { (id, mark) -> saved.put(id, mark.json()) }
        return JSONObject().put("version", 1).put("sync", sync).put("marks", saved)
            .toString().encodeToByteArray().also { require(it.size <= 1024 * 1024) }
    }
    override fun toString() = "InboxMarks(private)"

    companion object {
        fun decode(clear: ByteArray): InboxMarks {
            require(clear.size in 1..1024 * 1024)
            val obj = JSONObject(clear.decodeToString(throwOnInvalidSequence = true))
            require(obj.length() == 3 && obj.opt("version") == 1)
            val entries = obj.getJSONObject("marks")
            require(entries.length() <= 8192)
            return InboxMarks(obj.get("sync") as Boolean,
                entries.keys().asSequence().associateWith { InboxMark.parse(entries.getJSONObject(it)) })
        }
    }
}
