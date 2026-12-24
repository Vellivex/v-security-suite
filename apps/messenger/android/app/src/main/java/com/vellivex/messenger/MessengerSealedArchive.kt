// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.io.File
import java.util.WeakHashMap
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_ARCHIVED_ROWS = 2_048
private const val MAX_ARCHIVED_BYTES = 896 * 1024
private const val MAX_ACCOUNT_BYTES = 64L * 1024 * 1024
private val sealedId = Regex("\\\$sealed-[a-zA-Z0-9_-]{43}")

// Called under automaticReceiptLock. Never evict a different conversation
// to make room. Shrinking and clearing remain possible at the quota.
internal fun sealedArchiveFits(file: File, bytes: Int): Boolean {
    if (bytes !in 29..(MAX_ARCHIVED_BYTES + 28)) return false
    if (bytes <= file.length()) return true
    val directory = requireNotNull(file.parentFile)
    if (!directory.exists()) return true
    val files = directory.listFiles() ?: return false
    return (file.exists() || files.size < 512) &&
        files.sumOf { if (it == file) 0L else it.length() } <= MAX_ACCOUNT_BYTES - bytes
}

private fun String.archiveSize(): Int {
    val bytes = encodeToByteArray(throwOnInvalidSequence = true)
    return try { bytes.size } finally { bytes.fill(0) }
}

private class Audience(val revision: String, val roster: String, val peers: Set<String>)

// A room alone cannot authorise replay after a peer key, membership event
// or account change. Missing information must not destroy the old binding.
private fun MessengerRoom.archiveAudience(owner: String, policy: MessengerSafetyPolicy): Audience? {
    if (selfNotes || earlierTimersUnavailable || !inboxReadable(owner) || matrixUserId(owner) != owner ||
        id in policy.blockedGroups || sharedTextMillis != (policy.sharedTimers[id]?.duration?.millis ?: 0L)) return null
    val peers = automaticPeers(owner)
    if (peers.any { it in policy.blocked || matrixUserId(it) != it ||
            it.substringAfter(':') != owner.substringAfter(':') }) return null
    val roster = if (isGroup) sealedGroupBinding(this,owner) else ""
    val keys = JSONArray().put(id).put(owner).put(roster)
    for (peer in peers.sorted()) {
        val key = if (isGroup) members.single { it.userId == peer }.contactRevision else contactKeyRevision
        keys.put(peer).put(requireNotNull(key).localReference())
    }
    return Audience(protectedDigest(keys.toString()),roster,peers)
}

// Only plain text, canonical group mentions and permanent media descriptors.
// Never persist body fallbacks for commands, edits, replies, transfers,
// disappearing items, private rosters, one-time tickets or unknown fields.
private fun SealedRow.durable(owner: String): Boolean {
    if (!sealedId.matches(id) || at <= 0L || expires != Long.MAX_VALUE || checkpoint.isBlank() ||
        checkpoint.archiveSize() > 4096 || !sealedPayloadAllowed(content) ||
        content.has(EXPIRY_FIELD) || content.has(VIEW_ONCE_FIELD) ||
        content.has(PRIVATE_ROSTER_FIELD) || content.has(PRIVATE_THREAD_FIELD) ||
        content.has("m.relates_to") || content.has("m.new_content")) return false
    if (isProtectedMediaContent(content)) {
        val parsed = parseProtectedMedia(content,at,owner.substringAfter(':'),at) ?: return false
        return parsed.expiresAt == null && parsed.media.ticket == null && !parsed.profile && !parsed.forwarded
    }
    if (!isOrdinaryDeliveryText(content)) return false
    val text = content.getString("body")
    if (text.archiveSize() > 4096 || messengerTransferName(text) != null) return false
    if (content.length() == 2) return true
    val mentions = content.optJSONObject("m.mentions") ?: return false
    val ids = mentions.optJSONArray("user_ids") ?: return false
    return roster.isNotEmpty() && content.length() == 3 && mentions.length() == 1 &&
        ids.length() in 1..GROUP_MAX_MEMBERS && (0 until ids.length()).all {
            val user = ids.opt(it) as? String ?: return@all false
            matrixUserId(user) == user && hasGroupMention(text,user)
        }
}

private class ArchivedRow(val revision: String, val owner: String, val row: SealedRow) {
    private val media = isProtectedMediaContent(row.content)
    val bytes = encode().toString().archiveSize()
    fun encode(): JSONArray = JSONArray().put(revision).put(owner).put(row.id).put(row.peer)
        .put(row.own).put(row.at).put(row.checkpoint).put(row.roster).put(row.content)
    fun allowed(room: String, policy: MessengerSafetyPolicy): Boolean =
        policy.allows(room,if (row.own) owner else row.peer,row.id,row.at) &&
            policy.sharedDeadline(room,row.at) == null &&
            (row.own || !policy.incomingTimers.protectedAt(room,row.at,media))
    override fun toString() = "ArchivedRow(private)"
}

private fun JSONArray.archived(): ArchivedRow {
    require(length() == 9)
    val owner = get(1) as String
    val row = SealedRow(get(2) as String,get(3) as String,getJSONObject(8),get(4) as Boolean,
        getLong(5),Long.MAX_VALUE,get(6) as String,get(7) as String)
    require(row.durable(owner))
    return ArchivedRow(get(0) as String,owner,row)
}

// Mutable JSON from one caller is never retained or handed to another.
private fun SealedRow.snapshot(): SealedRow {
    val copy = if (content.length() == 2 && content.opt("msgtype") == "m.text")
        JSONObject().put("msgtype","m.text").put("body",content.getString("body"))
    else JSONObject(content.toString())
    return SealedRow(id,peer,copy,own,at,expires,checkpoint,roster)
}

private fun SealedRow.edits(target: SealedRow): Boolean {
    if (id == target.id || at < target.at || own != target.own || (!own && peer != target.peer) ||
        roster != target.roster || expires != Long.MAX_VALUE || !isOrdinaryDeliveryText(target.content) ||
        content.length() != 4 || content.opt("msgtype") != "m.text") return false
    val relation = content.optJSONObject("m.relates_to") ?: return false
    if (relation.length() != 2 || relation.opt("event_id") != target.id || relation.opt("rel_type") != "m.replace") return false
    val replacement = content.optJSONObject("m.new_content") ?: return false
    val body = replacement.opt("body") as? String ?: return false
    return replacement.length() == 2 && isOrdinaryDeliveryText(replacement) && body.archiveSize() <= 4096 &&
        content.opt("body") == "* $body" && messengerTransferName(body) == null
}

private fun List<ArchivedRow>.bounded(): List<ArchivedRow> {
    var bytes = 2
    return sortedBy { it.row.at }.asReversed().take(MAX_ARCHIVED_ROWS).takeWhile {
        bytes += it.bytes + 1
        bytes <= MAX_ARCHIVED_BYTES
    }.asReversed()
}

/**
 * One per SDK store and room. All inputs come from the current authenticated
 * channels, never from network JSON or backups. The caller checks that the
 * shared timer is ready and that no timer update is outstanding. The recent
 * mailbox is authoritative; this archive cannot authorise a send or receipt.
 */
internal class SealedArchive(
    store: String, private val room: String,
    private val load: (String) -> JSONArray?,
    private val write: (String,ByteArray) -> Boolean,
    private val delete: (String) -> Unit,
    private val namespace: String? = null,
) {
    private val name = "sealed-history51/" + protectedDigest(store + "\n" + room)
        .replace('/','_').replace('+','-').removeSuffix("=")
    @Volatile private var cached: List<ArchivedRow>? = null
    @Volatile private var revoked = false

    // A second session handle may delete a row or sign the account out.
    // Invalidate RAM as well as disk, without keeping detached handles alive.
    companion object {
        private val handles = WeakHashMap<SealedArchive,Unit>()
        fun revoke(namespace: String) = synchronized(automaticReceiptLock) {
            handles.keys.filter { it.namespace == namespace }.forEach {
                it.revoked = true
                it.cached = null
                handles.remove(it)
            }
        }
    }

    init {
        if (namespace != null) synchronized(automaticReceiptLock) { handles[this] = Unit }
    }

    private fun invalidateOthers() {
        if (namespace != null) handles.keys.forEach {
            if (it !== this && it.namespace == namespace && it.name == name) it.cached = null
        }
    }

    private fun read(): List<ArchivedRow> {
        cached?.let { return it }
        val data = load(name) ?: JSONArray()
        require(data.length() <= MAX_ARCHIVED_ROWS)
        return List(data.length()) { data.getJSONArray(it).archived() }.also { rows ->
            require(rows.map { it.row.id }.distinct().size == rows.size &&
                rows.sumOf { it.bytes + 1 } + 2 <= MAX_ARCHIVED_BYTES)
            cached = rows
        }
    }

    private fun save(rows: List<ArchivedRow>) {
        if (rows == cached) return
        if (rows.isEmpty()) return clear()
        val bytes = JSONArray(rows.map { it.encode() }).toString().encodeToByteArray(throwOnInvalidSequence = true)
        try {
            require(bytes.size <= MAX_ARCHIVED_BYTES)
            check(write(name,bytes))
            invalidateOthers()
            cached = rows
        } finally { bytes.fill(0) }
    }

    private fun audience(info: MessengerRoom, owner: String, policy: MessengerSafetyPolicy): Audience? = try {
        if (!revoked && info.id == room) info.archiveAudience(owner,policy) else null
    } catch (_: IllegalArgumentException) { null }

    private fun combine(audience: Audience, owner: String, policy: MessengerSafetyPolicy,
        recent: List<SealedRow>, pending: Set<String?>): List<SealedRow> {
        val ids = recent.mapTo(hashSetOf()) { it.id }
        val extra = cached.orEmpty().asSequence().filter {
            it.owner == owner && it.revision == audience.revision && it.row.roster == audience.roster &&
                it.row.peer in audience.peers && it.row.id !in ids && it.row.id !in pending && it.allowed(room,policy)
        }.map { it.row.snapshot() }.toList()
        return if (extra.isEmpty()) recent else (extra + recent).sortedBy { it.at }
    }

    // Called by the renderer. No I/O and no acquisition of the erasure lock.
    fun merged(info: MessengerRoom, owner: String, policy: MessengerSafetyPolicy, rows: List<SealedRow>,
        pending: Set<String?> = emptySet()): List<SealedRow> {
        val recent = rows.filterNot { it.id in pending }
        val audience = audience(info,owner,policy) ?: return recent
        return combine(audience,owner,policy,recent,pending)
    }

    // The returned union includes controls and their pre-deletion originals,
    // so a retraction can still be authenticated after mailbox eviction.
    fun update(info: MessengerRoom, owner: String, policy: MessengerSafetyPolicy, rows: List<SealedRow>,
        pending: Set<String?> = emptySet()): List<SealedRow> = synchronized(automaticReceiptLock) {
        val recent = rows.filterNot { it.id in pending }
        val audience = audience(info,owner,policy) ?: return@synchronized recent
        val before = try { read() } catch (_: Exception) { return@synchronized recent }
        val union = combine(audience,owner,policy,recent,pending)
        val removed = sealedRemovals(union).toMutableSet()
        // Never revive an unedited original after its replacement has aged
        // out of the recent mailbox. A different sender cannot suppress it.
        val originals = union.associateBy { it.id }
        for (edit in recent) {
            val relation = edit.content.optJSONObject("m.relates_to") ?: continue
            if (relation.opt("rel_type") != "m.replace" || !edit.content.has("m.new_content")) continue
            val target = originals[relation.opt("event_id") as? String ?: continue] ?: continue
            if (edit.edits(target)) removed.add(target.id)
        }
        val keep = before.filter { it.allowed(room,policy) && it.row.id !in removed }
        val existing = before.mapTo(hashSetOf()) { it.row.id }
        val added = recent.mapNotNull { row ->
            if (!existing.add(row.id) || row.id in removed || row.peer !in audience.peers ||
                row.roster != audience.roster || !row.durable(owner)) null
            else ArchivedRow(audience.revision,owner,row.snapshot()).takeIf { it.allowed(room,policy) }
        }
        try {
            if (keep.size != before.size || added.isNotEmpty()) save((keep + added).bounded())
        } catch (_: Exception) {
            // A failed growth must not break delivery or overwrite the old
            // record. If a deletion is also pending, apply it separately.
            if (keep.size != before.size) {
                try { save(keep) } catch (_: Exception) { clear() }
            }
        }
        union
    }

    // Called even for closed rooms. Apply the same cutoff to all revisions.
    fun prune(policy: MessengerSafetyPolicy) = synchronized(automaticReceiptLock) {
        if (revoked) return@synchronized
        val rows = try { read() } catch (_: Exception) {
            if (room in policy.hidden || room in policy.clearedThrough) clear()
            return@synchronized
        }
        try { save(rows.filter { it.allowed(room,policy) }) }
        catch (_: Exception) { clear() }
    }

    fun clear() = synchronized(automaticReceiptLock) {
        if (revoked) return@synchronized
        cached = emptyList()
        invalidateOthers()
        delete(name)
    }

    override fun toString() = "SealedArchive(private)"
}
