package com.vellivex.messenger

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.nio.file.Files
import java.nio.file.LinkOption

// Only called from the main process before a manual picker can be launched.
// An interrupted check has no recovery state. Never touch completed backups,
// scheduled exports, other namespaces, or files in a user-selected folder.
internal fun clearInterruptedHistoryChecks(root: File) {
    val partial = Regex("history-check--?[0-9]+[.]partial")
    if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return
    for (session in root.listFiles().orEmpty()) {
        if (!Files.isDirectory(session.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            runCatching { UUID.fromString(session.name).toString() }.getOrNull() != session.name) continue
        for (file in session.listFiles().orEmpty()) {
            if (partial.matches(file.name) && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
                file.delete()
        }
    }
}

/** The encrypted schedule is private to one sign-in. No folder contents are enumerated for rotation. */
internal const val HISTORY_KEEP = 3
internal const val HISTORY_PLAN_BYTES = 64 * 1024
private val historyHex = Regex("[0-9a-f]{64}")
private val historyName = Regex("Vellivex-auto-[0-9]{1,19}-[0-9a-f-]{36}\\.vxh")

// A provider may rename a document. This is a display hint only and never decides
// which copy wins or whether a file is trusted.
internal fun backupTimeInName(label: String): Long? {
    val value = when {
        historyName.matches(label) -> label.removePrefix("Vellivex-auto-").substringBefore('-')
        label.matches(Regex("Vellivex-[0-9]{13}\\.vxh")) -> label.removePrefix("Vellivex-").removeSuffix(".vxh")
        else -> return null
    }
    return value.toLongOrNull()?.takeIf { it in 946_684_800_000L..4_102_444_800_000L }
}

internal fun confirmedHistoryCode(generated: String, input: String): Boolean {
    val typed = normalizeHistoryCode(input)
    return historyHex.matches(generated) && historyHex.matches(typed) &&
        MessageDigest.isEqual(generated.encodeToByteArray(), typed.encodeToByteArray())
}

internal class HistoryReceipt(val document: String, val name: String, val digest: ByteArray) {
    init {
        require(document.length in 1..8192 && document.none { it.isISOControl() })
        require(historyName.matches(name) && digest.size == 32)
    }

    fun canPrune(actualName: String, actualDigest: ByteArray) =
        actualName == name && MessageDigest.isEqual(digest, actualDigest)
}

// Stored only inside the Android Keystore-protected plan. A new import,
// even with the same code, requires a new explicit choice.
internal class ScheduledArchive(val code: String, val digest: ByteArray) {
    init { require(historyHex.matches(code) && digest.size == 32) }
    fun matches(actual: ByteArray) = MessageDigest.isEqual(digest, actual)
    override fun toString() = "ScheduledArchive(redacted)"
}

internal class HistoryPlan(
    val job: UUID,
    val owner: String,
    val folder: String,
    val code: String,
    val receipts: List<HistoryReceipt> = emptyList(),
    val verifiedAt: Long = 0L,
    val failed: Boolean = false,
    val needsCleanup: Boolean = false,
    val archive: ScheduledArchive? = null,
) {
    init {
        require(archive == null || !confirmedHistoryCode(code, archive.code))
        require(matrixUserId(owner) == owner && historyHex.matches(code))
        require(folder.startsWith("content://") && folder.length <= 4096 && folder.none { it.isISOControl() })
        require(receipts.size <= HISTORY_KEEP && receipts.distinctBy { it.document }.size == receipts.size)
        require(receipts.distinctBy { it.name }.size == receipts.size && verifiedAt >= 0L)
    }

    fun markFailed() = HistoryPlan(job, owner, folder, code, receipts, verifiedAt, true, needsCleanup, archive)
    fun markCleanup() = HistoryPlan(job, owner, folder, code, receipts, verifiedAt, failed, true, archive)
    fun matches(worker: UUID, user: String) = worker == job && user == owner

    /** Only rotate after readback, before pruning an older copy. Never overwrite or prune a reused ID. */
    fun verified(file: HistoryReceipt, expected: ByteArray, now: Long): Pair<HistoryPlan, HistoryReceipt?> {
        require(MessageDigest.isEqual(file.digest, expected))
        require(now > 0 && receipts.none { it.document == file.document || it.name == file.name })
        val next = listOf(file) + receipts
        return HistoryPlan(job, owner, folder, code, next.take(HISTORY_KEEP), now, needsCleanup = needsCleanup, archive = archive) to
            next.getOrNull(HISTORY_KEEP)
    }

    fun encode(): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { data ->
            data.writeInt(if (archive == null) 1 else 2)
            data.writeLong(job.mostSignificantBits)
            data.writeLong(job.leastSignificantBits)
            data.writeUTF(owner)
            data.writeUTF(folder)
            data.writeUTF(code)
            data.writeLong(verifiedAt)
            data.writeBoolean(failed)
            data.writeBoolean(needsCleanup)
            data.writeInt(receipts.size)
            for (item in receipts) {
                data.writeUTF(item.document)
                data.writeUTF(item.name)
                data.write(item.digest)
            }
            archive?.let { data.writeUTF(it.code); data.write(it.digest) }
        }
        return buffer.toByteArray().also { check(it.size <= HISTORY_PLAN_BYTES) }
    }

    companion object {
        fun decode(bytes: ByteArray): HistoryPlan {
            require(bytes.size in 1..HISTORY_PLAN_BYTES)
            return DataInputStream(ByteArrayInputStream(bytes)).use { data ->
                val version = data.readInt().also { require(it == 1 || it == 2) }
                val job = UUID(data.readLong(), data.readLong())
                val owner = data.readUTF()
                val root = data.readUTF()
                val code = data.readUTF()
                val time = data.readLong()
                val failed = data.readUnsignedByte().also { require(it in 0..1) } == 1
                val cleanup = data.readUnsignedByte().also { require(it in 0..1) } == 1
                val count = data.readInt()
                require(count in 0..HISTORY_KEEP)
                val receipts = List(count) {
                    HistoryReceipt(data.readUTF(), data.readUTF(), ByteArray(32).also { data.readFully(it) })
                }
                val archive = if (version == 2) ScheduledArchive(data.readUTF(),
                    ByteArray(32).also { data.readFully(it) }) else null
                require(data.read() == -1)
                HistoryPlan(job, owner, root, code, receipts, time, failed, cleanup, archive)
            }
        }
    }
}

/** Bounded ciphertext copy. A cancelled task may not write another block after the read returns. */
internal fun copyHistory(input: InputStream, output: OutputStream?, active: () -> Unit): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        active()
        val n = input.read(buffer)
        active()
        if (n < 0) break
        total += n
        require(n > 0 && total <= HISTORY_FILE_BYTES)
        digest.update(buffer, 0, n)
        output?.write(buffer, 0, n)
    }
    check(total > 0)
    return digest.digest()
}

/** In-memory evidence of a complete authenticated read. Discard all message rows after the check. */
internal class CheckedHistory private constructor(val counts: HistoryCount, private val digest: ByteArray) {
    fun matches(actual: ByteArray): Boolean = MessageDigest.isEqual(digest, actual)
    override fun toString() = "CheckedHistory(redacted)"

    companion object {
        fun inspect(directory: File, owner: String, code: String, open: () -> InputStream,
            active: () -> Unit): CheckedHistory {
            active()
            val stage = File.createTempFile("history-check-", ".partial", directory)
            try {
                val digest = open().use { input ->
                    stage.outputStream().use { copyHistory(input, it, active) }
                }
                active()
                val counts = readHistoryIndex(stage, owner, code, active).counts
                active()
                return CheckedHistory(counts, digest)
            } finally {
                // Only the encrypted candidate is staged. Do not accumulate retries on low storage.
                check(stage.delete() || !stage.exists())
            }
        }
    }
}

/** A scheduled export must never rely on an offline cache of account blocks. Local rules stay on the phone. */
internal class HistoryExportGuard(private val policy: MessengerSafetyPolicy, private val erasureRevision: Long) {
    private val cached = checkNotNull(policy.accountBlocks)

    fun checkActive(current: MessengerSafetyPolicy?, blocksCurrent: Boolean, connection: MessengerConnection) {
        check(current === policy && blocksCurrent && connection == MessengerConnection.Synced)
        check(MessengerErasure.revision.value == erasureRevision)
    }

    fun confirm(source: MatrixBlockLists) {
        check(source.load(cached) == cached)
    }
}

/** Both the manual picker and the scheduled folder use this exact ciphertext write and readback path. */
internal fun publishHistory(
    staged: File, openOutput: () -> OutputStream, openInput: () -> InputStream, active: () -> Unit,
): Pair<ByteArray, ByteArray> {
    active()
    val sent = staged.inputStream().use { input ->
        openOutput().use { copyHistory(input, it, active) }
    }
    active()
    val received = openInput().use { copyHistory(it, null, active) }
    active()
    check(MessageDigest.isEqual(sent, received))
    return sent to received
}

// Expose only fixed explanations. SDK exceptions can contain room and account identifiers.
internal enum class HistoryProblem(val explanation: String) {
    Rooms("The chat list was still syncing or changed during backup. Wait for sync to finish and retry."),
    Timeline("A chat did not finish loading. Check your connection and try again."),
    Keys("Some chat messages are still waiting for decryption keys. Finish account recovery and retry."),
    Limit("This history exceeds the backup size or message limit. Keep your original data."),
    Empty("No eligible messages were found. Check that your chats are verified and fully synced."),
    OnlyMissingMedia("No messages could be saved because the attachments were unavailable. Check your connection and retry."),
    MissingMedia("The backup was stopped because some attachments were unavailable. Check your connection and retry."),
}

internal class HistoryExportStopped(val problem: HistoryProblem) : IllegalStateException()

// Only a foreground user can accept omissions, and only for this already checked candidate.
// Do not create a destination or rotate previous copies while waiting for the decision.
internal suspend fun HistoryCount.checkMediaConsent(automatic: Boolean, confirm: suspend (HistoryCount) -> Boolean) {
    if (unavailable > 0 && (automatic || !confirm(this))) throw HistoryExportStopped(HistoryProblem.MissingMedia)
}

/** Called under the timeline lock. A queued retry does not imply that its messages decrypted. */
internal class HistoryKeyWait {
    private val missing = mutableSetOf<String>()

    fun update(event: String, waiting: Boolean) {
        if (waiting) missing.add(event) else missing.remove(event)
    }

    fun clear() = missing.clear()
    fun problem() = if (missing.isEmpty()) HistoryProblem.Timeline else HistoryProblem.Keys
    fun ready(expectsEvents: Boolean, hasItems: Boolean) = (!expectsEvents || hasItems) && missing.isEmpty()
}
