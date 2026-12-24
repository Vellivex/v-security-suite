// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.BitSet

// An explicit grant to read a subset of a single archive. It can only narrow the
// normal room and event checks. No send keys, sessions or trust are imported.
private const val MAX_RESUME_ROOMS = 8192
private const val MAX_RESUME_ROWS = 50_000
private const val MAX_RESUME_BYTES = 512 * 1024
private val referencePattern = Regex("[A-Za-z0-9+/]{43}=")

private fun MessengerRoom.historyReference(owner: String): String? {
    if (!inboxReadable(owner) || earlierTimersUnavailable) return null
    // For legacy group history this requires an exact join and key revision
    // for every other person. A missing pin can never mean "any key".
    if (isGroup && members.any { it.membershipEvent.isNullOrBlank() ||
            (it.userId != owner && it.contactRevision == null) }) return null
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { out ->
        out.writeUTF(id)
        out.writeUTF(peerId.orEmpty())
        out.writeBoolean(selfNotes)
        out.writeBoolean(isGroup)
        out.writeUTF(contactKeyRevision?.localReference().orEmpty())
        out.writeUTF(contactComparison.name)
        out.writeBoolean(automaticContactCheck)
        out.writeBoolean(firstContact)
        out.writeInt(members.size)
        members.forEach {
            out.writeUTF(it.userId)
            out.writeUTF(it.membership.name)
            out.writeBoolean(it.verified)
            out.writeUTF(it.membershipEvent.orEmpty())
            out.writeUTF(it.contactRevision?.localReference().orEmpty())
            out.writeUTF(it.label.orEmpty())
        }
    }
    return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()))
}

internal class HistoryResumePlan private constructor(
    private val owner: String, val store: String, private val enrolment: String,
    val code: String, private val digest: ByteArray, private val references: Set<String>,
    private val positions: BitSet,
) {
    init {
        require(matrixUserId(owner) == owner && store.length in 1..128 && store.isNotBlank())
        require(referencePattern.matches(enrolment) && digest.size == 32)
        require(code.length == 64 && code.all { it in '0'..'9' || it in 'a'..'f' })
        require(references.size in 1..MAX_RESUME_ROOMS && references.all(referencePattern::matches))
        require(positions.length() in 1..MAX_RESUME_ROWS && positions.cardinality() >= references.size)
    }

    fun permits(account: String, session: String?, unlocked: String?) =
        account == owner && session == store && unlocked == enrolment

    fun sameGrant(other: HistoryResumePlan) =
        other.permits(owner, store, enrolment) && other.code == code && other.references == references &&
            other.positions == positions && MessageDigest.isEqual(digest, other.digest)

    // Rebuild a new in-memory consent exclusively from current verified chats.
    // Other currently verified contacts, even in this file, cannot inherit it.
    fun scope(state: MessengerState, currentStore: String?, policy: MessengerSafetyPolicy?,
        blocksCurrent: Boolean, unlocked: String?): RestoredChatScope? {
        if (!permits(state.userId ?: return null, currentStore, unlocked) || !blocksCurrent ||
            state.connection != MessengerConnection.Synced || state.recovery != MessengerRecovery.Ready ||
            policy == null || state.verification != null) return null
        val approved = state.rooms.filter { it.historyReference(owner)?.let { ref -> ref in references } == true }
        if (approved.size != references.size || approved.map { it.id }.toSet().size != approved.size) return null
        return RestoredChatScope.verifiedChats(state.copy(rooms = approved), store, policy, true)
            ?.takeIf { grant -> approved.all { grant.includes(it.id) } &&
                grant.current(state, store, policy, blocksCurrent) }
    }

    // Only under historyArchiveChanges. Match ciphertext *and* authenticate every
    // segment. A second file under the same backup code cannot inherit consent.
    fun read(file: File, consent: RestoredChatScope, active: () -> Unit): HistoryIndex {
        require(consent.owner == owner && consent.store == store && consent.onlyRoom == null)
        require(file.parentFile?.name == store)
        check(MessageDigest.isEqual(digest, file.inputStream().use { copyHistory(it, null, active) }))
        val index = readHistoryIndex(file, owner, code, active)
        require(positions.length() <= index.rows.size)
        val rows = index.rows.filter { row ->
            active()
            positions[row.sourceOrdinal].also { if (it) require(consent.includes(row.room)) }
        }
        require(rows.map { it.room }.toSet().size == references.size)
        return HistoryIndex(rows, HistoryCount(rows.size, rows.count { it.attachment != null }, 0), owner, store)
    }

    fun encode(): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(1)
            out.writeUTF(owner)
            out.writeUTF(store)
            out.writeUTF(enrolment)
            out.writeUTF(code)
            out.write(digest)
            out.writeInt(references.size)
            references.forEach { out.writeUTF(it) }
            val selected = positions.toByteArray()
            out.writeInt(selected.size)
            out.write(selected)
        }
        return buffer.toByteArray().also { require(it.size <= MAX_RESUME_BYTES) }
    }

    override fun toString() = "HistoryResumePlan(redacted)"

    companion object {
        // Called after consent.project and only for a multi-chat foreground unlock.
        fun create(file: File, index: HistoryIndex, code: String, consent: RestoredChatScope,
            state: MessengerState, policy: MessengerSafetyPolicy, blocksCurrent: Boolean,
            unlocked: String, active: () -> Unit, include: (HistoryLine) -> Boolean): HistoryResumePlan {
            val owner = consent.owner
            val store = consent.store
            require(consent.onlyRoom == null && index.owner == owner && index.storeId == store &&
                file.parentFile?.name == store && state.verification == null &&
                consent.current(state, store, policy, blocksCurrent))
            val chats = state.rooms.associateBy { it.id }
            val approved = linkedMapOf<String, String>()
            val selected = BitSet()
            // A foreground restore could have been superseded before opening
            // this prompt. Compare every selected row to the authenticated file.
            val source = readHistoryIndex(file, owner, code, active)
            for (row in index.rows) {
                active()
                if (!include(row)) continue
                val room = chats[row.room] ?: continue
                if (!consent.includes(row.room) ||
                    RestoredRoomAccess.verified(owner, room, policy)?.allows(row) != true) continue
                if (row.room !in approved) approved[row.room] = room.historyReference(owner) ?: continue
                val original = source.rows[row.sourceOrdinal]
                require(original.id == row.id && original.room == row.room && original.sender == row.sender &&
                    original.body == row.body && original.title == row.title && original.time == row.time &&
                    original.attachment == row.attachment && !selected[row.sourceOrdinal])
                if (row.attachment != null) check(MessageDigest.isEqual(checkNotNull(original.attachmentDigest),
                    checkNotNull(row.attachmentDigest)))
                selected.set(row.sourceOrdinal)
            }
            require(approved.isNotEmpty() && approved.size <= MAX_RESUME_ROOMS)
            val digest = file.inputStream().use { copyHistory(it, null, active) }
            active()
            return HistoryResumePlan(owner, store, unlocked, code, digest, approved.values.toSet(), selected)
        }

        fun decode(bytes: ByteArray): HistoryResumePlan {
            require(bytes.size in 1..MAX_RESUME_BYTES)
            return DataInputStream(ByteArrayInputStream(bytes)).use { data ->
                require(data.readInt() == 1)
                val owner = data.readUTF()
                val store = data.readUTF()
                val lock = data.readUTF()
                val code = data.readUTF()
                val digest = ByteArray(32).also { data.readFully(it) }
                val count = data.readInt().also { require(it in 1..MAX_RESUME_ROOMS) }
                val refs = linkedSetOf<String>()
                repeat(count) { require(refs.add(data.readUTF())) }
                val size = data.readInt().also { require(it in 1..(MAX_RESUME_ROWS / 8)) }
                val rows = BitSet.valueOf(ByteArray(size).also { data.readFully(it) })
                require(data.read() == -1)
                HistoryResumePlan(owner, store, lock, code, digest, refs, rows)
            }
        }
    }
}
