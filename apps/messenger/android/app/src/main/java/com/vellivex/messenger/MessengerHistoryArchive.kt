package com.vellivex.messenger

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.security.SecureRandom

/** A read-only personal history. No access tokens, room keys, Matrix database, trust records or live events. */
internal const val HISTORY_FILE_BYTES = 2_000_000_000L
private const val HISTORY_ROWS = 50_000
private const val HISTORY_TEXT_BYTES = 16_000_000
private const val HISTORY_VERSION = 1
private const val HISTORY_END = 0
private const val HISTORY_MESSAGE = 1

internal fun newHistoryCode(): String {
    val raw = ByteArray(32).also(SecureRandom()::nextBytes)
    return try { raw.joinToString("") { ((it.toInt() and 255) + 256).toString(16).drop(1) } }
    finally { raw.fill(0) }
}

internal fun normalizeHistoryCode(input: String) = input.filterNot { it == '-' || it.isWhitespace() }.lowercase()

private fun streamCipher(code: String): AesGcmHkdfStreaming {
    val hex = normalizeHistoryCode(code)
    require(hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' })
    val key = ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    // Tink generates the per-file salt and nonce prefix, and authenticates segment order and the final segment.
    return try { AesGcmHkdfStreaming(key, "HmacSha256", 32, 1024 * 1024, 0) }
    finally { key.fill(0) }
}

private fun binding(owner: String): ByteArray {
    require(matrixUserId(owner) == owner)
    return ("Vellivex Messenger private history v1\u0000" + owner).encodeToByteArray()
}

internal fun MessengerRoom.canArchiveHistory() =
    encrypted && peerVerified && membership == MessengerMembership.Joined && (!isGroup || canReadHistory)

internal fun MessengerMessage.eligibleForHistory() =
    id.startsWith('$') && groupRequest == null && !callRecord && callInvite == null && groupCallEvent == null &&
        expiresAt == null && !waitingForRead && openWindowMillis == 0L && attachment?.viewOnce != true && !openedHere &&
        (delivery == MessengerDelivery.Received || delivery == MessengerDelivery.Sent) &&
        (attachment != null || text.isNotBlank()) && messengerTransferName(text) == null

/** Data is a historical snapshot. It never becomes a trusted Matrix event or changes a delivery receipt. */
internal class HistoryLine(
    val room: String, val title: String, val id: String, val sender: String, val time: Long,
    val body: String, val attachment: MessengerAttachment? = null, val offset: Long = 0,
    // Assigned only when reading the authenticated source, before scope filtering.
    internal val sourceOrdinal: Int = -1,
) {
    // Memory only. Two scheduled archives can use the same key and byte offsets.
    // A stale preview must never display different media after replacing the local file.
    internal var attachmentDigest: ByteArray? = null
        private set

    internal fun bindAttachment(digest: ByteArray) {
        check(attachment != null && attachmentDigest == null && digest.size == 32)
        attachmentDigest = digest
    }

    fun validate(owner: String) {
        require(room.startsWith('!') && room.length in 2..512 && room.none { it.isISOControl() })
        require(title.length <= 256 && id.startsWith('$') && id.length in 2..512 && time >= 0)
        require(matrixUserId(sender) == sender && sender.substringAfter(':') == owner.substringAfter(':'))
        require(body.length <= 16_384 && (body.isNotBlank() || attachment != null))
        attachment?.let {
            require(!it.viewOnce && it.name.length in 1..256 && it.mimeType.length in 1..128)
            require(it.size in 1..MAX_ATTACHMENT_BYTES.toLong())
            require(it.durationMillis == null || it.durationMillis in 1..86_400_000L)
        }
    }
}

internal class HistoryCount(val messages: Int, val attachments: Int, val unavailable: Int)

internal class HistoryWriter(output: OutputStream, private val owner: String, code: String) : Closeable {
    private val stream = DataOutputStream(streamCipher(code).newEncryptingStream(output, binding(owner)))
    private var ended = false
    private var messages = 0
    private var media = 0
    private var textBytes = 0
    init { stream.writeInt(HISTORY_VERSION) }

    fun append(line: HistoryLine, payload: ByteArray?) {
        check(!ended)
        if (messages >= HISTORY_ROWS) throw HistoryExportStopped(HistoryProblem.Limit)
        line.validate(owner)
        require(payload?.size?.toLong() == line.attachment?.size)
        val before = stream.size()
        stream.writeByte(HISTORY_MESSAGE)
        stream.writeUTF(line.room)
        stream.writeUTF(line.title)
        stream.writeUTF(line.id)
        stream.writeUTF(line.sender)
        stream.writeLong(line.time)
        stream.writeUTF(line.body)
        stream.writeBoolean(line.attachment != null)
        line.attachment?.let {
            stream.writeUTF(it.kind.name)
            stream.writeUTF(it.name)
            stream.writeUTF(it.mimeType)
            stream.writeInt(it.size.toInt())
            stream.writeLong(it.durationMillis ?: -1L)
            media++
        }
        textBytes += stream.size() - before
        if (textBytes > HISTORY_TEXT_BYTES || stream.size().toLong() + (payload?.size ?: 0) >= HISTORY_FILE_BYTES - 100_000)
            throw HistoryExportStopped(HistoryProblem.Limit)
        if (payload != null) stream.write(payload)
        messages++
    }

    fun finish(unavailable: Int): HistoryCount {
        check(!ended && unavailable >= 0)
        if (messages == 0) throw HistoryExportStopped(
            if (unavailable == 0) HistoryProblem.Empty else HistoryProblem.OnlyMissingMedia)
        stream.writeByte(HISTORY_END)
        stream.writeInt(messages)
        stream.writeInt(media)
        stream.writeInt(unavailable)
        ended = true
        return HistoryCount(messages, media, unavailable)
    }

    override fun close() = stream.close()
}

internal class HistoryIndex(
    val rows: List<HistoryLine>, val counts: HistoryCount,
    val owner: String, val storeId: String?,
) {
    // A focus request cannot be reused for a replacement file or a later unlock.
    internal val unlock = Any()
}

/** Consume the complete authenticated stream before exposing even the first row. No plaintext scratch files. */
internal fun readHistoryIndex(file: File, owner: String, code: String, checkActive: () -> Unit = {}): HistoryIndex {
    require(file.length() in 1..HISTORY_FILE_BYTES)
    val rows = ArrayList<HistoryLine>()
    val ids = hashSetOf<Pair<String, String>>()
    var textBytes = 0L
    var media = 0
    val scratch = ByteArray(65536)
    try {
        file.inputStream().use { input ->
            streamCipher(code).newSeekableDecryptingChannel(input.channel, binding(owner)).use { decrypted ->
                val data = DataInputStream(Channels.newInputStream(decrypted))
                require(data.readInt() == HISTORY_VERSION)
                while (true) {
                    checkActive()
                    val before = decrypted.position()
                    val tag = data.readUnsignedByte()
                    if (tag == HISTORY_END) break
                    require(tag == HISTORY_MESSAGE && rows.size < HISTORY_ROWS)
                    val room = data.readUTF()
                    val title = data.readUTF()
                    val id = data.readUTF()
                    val sender = data.readUTF()
                    val time = data.readLong()
                    val body = data.readUTF()
                    val meta = when (data.readUnsignedByte()) {
                        0 -> null
                        1 -> MessengerAttachment(MessengerAttachmentKind.valueOf(data.readUTF()),
                            data.readUTF(), data.readUTF(), data.readInt().toLong(), data.readLong().takeUnless { it == -1L })
                        else -> error("Unexpected attachment flag")
                    }
                    textBytes += decrypted.position() - before
                    require(textBytes <= HISTORY_TEXT_BYTES)
                    val row = HistoryLine(room, title, id, sender, time, body, meta, decrypted.position(), rows.size)
                    row.validate(owner)
                    require(ids.add(room to id))
                    if (meta != null) {
                        val digest = MessageDigest.getInstance("SHA-256")
                        var left = meta.size.toInt()
                        while (left > 0) {
                            checkActive()
                            val length = minOf(left, scratch.size)
                            data.readFully(scratch, 0, length)
                            digest.update(scratch, 0, length)
                            left -= length
                        }
                        row.bindAttachment(digest.digest())
                        media++
                    }
                    rows.add(row)
                }
                require(rows.isNotEmpty() && data.readInt() == rows.size && data.readInt() == media)
                val unavailable = data.readInt()
                require(unavailable >= 0 && data.read() == -1)
                return HistoryIndex(rows, HistoryCount(rows.size, media, unavailable), owner, file.parentFile?.name)
            }
        }
    } finally { scratch.fill(0) }
}

/** Re-authenticate the requested attachment segments directly from the private encrypted file. */
internal fun readHistoryAttachment(file: File, owner: String, code: String, row: HistoryLine): ByteArray {
    return file.inputStream().use { input ->
        streamCipher(code).newSeekableDecryptingChannel(input.channel, binding(owner)).use { decrypted ->
            indexedAttachment(decrypted, owner, row)
        }
    }
}

private fun indexedAttachment(decrypted: SeekableByteChannel, owner: String, row: HistoryLine): ByteArray {
    row.validate(owner)
    val expected = checkNotNull(row.attachmentDigest)
    val result = ByteArray(requireNotNull(row.attachment).size.toInt())
    try {
        decrypted.position(row.offset)
        DataInputStream(Channels.newInputStream(decrypted)).readFully(result)
        check(MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(result)))
        return result
    } catch (error: Exception) {
        result.fill(0)
        throw error
    }
}

/**
 * One user-requested export. Authenticate the entire private archive before scanning live chats.
 * Only event IDs are passed to the timeline listener. A live event takes precedence even when
 * it is redacted, timed, filtered out or removed while loading. An undecryptable placeholder
 * alone supplies no updated content and can still have a readable copy in the archive.
 */
internal class RestoredHistoryExport(
    private val file: File, private val owner: String, private val localCode: String,
    newCode: String, private val active: () -> Unit,
) {
    init { require(!confirmedHistoryCode(normalizeHistoryCode(localCode), newCode)) }
    private val index = readHistoryIndex(file, owner, localCode, active)
    private val remaining = buildMap<String, MutableSet<String>> {
        for (row in index.rows) getOrPut(row.room) { hashSetOf() }.add(row.id)
    }
    private val files by lazy(LazyThreadSafetyMode.NONE) {
        index.rows.asSequence().filter { it.attachment != null }.associateBy { it.room to it.id }
    }
    var included = 0
        private set
    var excluded = 0
        private set

    fun observer(room: String): ((String) -> Unit)? = remaining[room]?.let { ids ->
        { event: String ->
            ids.remove(event)
            Unit
        }
    }

    /** Only after an eligible, unchanged live file failed to download. Keep the archive row
     * as a read-only copy, never use its contents to populate a live event or its media cache. */
    fun retainUnavailableAttachment(live: HistoryLine): Boolean {
        val archived = files[live.room to live.id] ?: return false
        if (archived.sender != live.sender || archived.time != live.time || archived.body != live.body ||
            archived.attachment != live.attachment) return false
        return checkNotNull(remaining[live.room]).add(live.id)
    }

    /** Called after every room listener has stopped. Keep the live export's row and byte limits. */
    fun appendTo(writer: HistoryWriter, allowed: (HistoryLine) -> Boolean) {
        active()
        file.inputStream().use { input ->
            streamCipher(localCode).newSeekableDecryptingChannel(input.channel, binding(owner)).use { decrypted ->
                for (row in index.rows) {
                    active()
                    if (remaining[row.room]?.contains(row.id) != true) continue
                    if (!allowed(row)) {
                        excluded++
                        continue
                    }
                    val payload = row.attachment?.let { indexedAttachment(decrypted, owner, row) }
                    try {
                        active()
                        check(allowed(row))
                        writer.append(row, payload)
                        included++
                    } finally { payload?.fill(0) }
                }
            }
        }
    }
}

internal class HistoryAlreadyCombined : IllegalStateException()
internal class HistoryCopyConflict : IllegalStateException()

// A chosen two-file merge explicitly prefers a local edit. When recovering a set,
// never use the document provider's ordering or a filename date to guess which
// version of a message or attachment is authoritative. Ignore title changes.
private class HistoryIdentity(row: HistoryLine, strict: Boolean) {
    private val sender = row.sender
    private val time = row.time
    private val body = if (strict) digest(row.body) else null
    private val media = if (strict) row.attachment else null
    private val bytes = if (strict) row.attachmentDigest else null

    private fun digest(text: String): ByteArray {
        val encoded = text.encodeToByteArray(throwOnInvalidSequence = true)
        return try { MessageDigest.getInstance("SHA-256").digest(encoded) } finally { encoded.fill(0) }
    }

    fun matches(row: HistoryLine): Boolean =
        sender == row.sender && time == row.time && (body == null ||
            media == row.attachment && bytes.contentEquals(row.attachmentDigest) &&
                MessageDigest.isEqual(body, digest(row.body)))
}

/**
 * Combine two authenticated snapshots inside the private store. The input files are read-only.
 * Keep the local code, so a holder of the imported code cannot open data from the prior archive.
 * Produce an ordinary v1 archive with no Matrix side effects or unencrypted temporary files.
 */
internal fun stageCombinedHistory(
    local: File, incoming: File, staged: File, owner: String, localCode: String, incomingCode: String,
    allowed: (HistoryLine) -> Boolean, active: () -> Unit,
): HistoryIndex = stageHistorySet(local, staged, owner, localCode, incomingCode, 1, { incoming }, allowed, active)

// Read one encrypted candidate at a time. The resolver can reuse the same temporary
// file for each source. No index, attachment stream or file handle survives that step.
internal fun stageHistorySet(
    local: File?, staged: File, owner: String, outputCode: String, incomingCode: String,
    incomingCount: Int, checkedFile: (Int) -> File,
    allowed: (HistoryLine) -> Boolean, active: () -> Unit,
): HistoryIndex {
    require(staged.isFile && staged.length() == 0L && incomingCount in 1..HISTORY_KEEP)
    require(local != null || (incomingCount >= 2 && normalizeHistoryCode(outputCode) == normalizeHistoryCode(incomingCode)))
    val seen = hashMapOf<Pair<String, String>, HistoryIdentity>()
    var unavailable = 0
    staged.outputStream().use { output ->
        HistoryWriter(output, owner, outputCode).use { writer ->
            fun appendFile(file: File, code: String) {
                active()
                require(file != staged && file.isFile && file.parentFile == staged.parentFile)
                val index = readHistoryIndex(file, owner, code, active)
                unavailable = Math.addExact(unavailable, index.counts.unavailable)
                file.inputStream().use { input ->
                    streamCipher(code).newSeekableDecryptingChannel(input.channel, binding(owner)).use { decrypted ->
                        for (row in index.rows) {
                            active()
                            // Never silently drop inaccessible local rows to make an import succeed.
                            check(allowed(row))
                            val key = row.room to row.id
                            val previous = seen[key]
                            if (previous != null) {
                                if (!previous.matches(row)) throw HistoryCopyConflict()
                                continue
                            }
                            val payload = row.attachment?.let { indexedAttachment(decrypted, owner, row) }
                            try {
                                active()
                                writer.append(row, payload)
                                seen[key] = HistoryIdentity(row, incomingCount > 1)
                            } finally { payload?.fill(0) }
                        }
                    }
                }
            }
            if (local != null) appendFile(local, outputCode)
            val localRows = seen.size
            repeat(incomingCount) { position ->
                active()
                appendFile(checkedFile(position), incomingCode)
            }
            if (seen.size == localRows) throw HistoryAlreadyCombined()
            writer.finish(unavailable)
        }
    }
    active()
    val verified = readHistoryIndex(staged, owner, outputCode, active)
    check(verified.rows.size == seen.size && verified.rows.all {
        active()
        seen[it.room to it.id]?.matches(it) == true && allowed(it)
    })
    return verified
}
