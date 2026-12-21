package com.vellivex.messenger

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class MessengerHistoryPolicyTest {
    private val owner = "@archive:chat.example"
    private val id = UUID.randomUUID()
    private val code = newHistoryCode()
    private val tree = "content://documents.test/tree/input"
    private val plan = HistoryPlan(id, owner, tree, code)
    private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
    private fun receipt(num: Int) = HistoryReceipt("$tree/document/$num", "Vellivex-auto-$num-" +
        UUID.randomUUID() + ".vxh", digest("encrypted-$num"))

    @Test fun requiresTheCompleteSavedCodeBeforeEnabling() {
        assertTrue(confirmedHistoryCode(code, code.uppercase().chunked(8).joinToString(" - ")))
        assertFalse(confirmedHistoryCode(code, code.takeLast(8)))
        assertFalse(confirmedHistoryCode(code, code.dropLast(1)))
        assertFalse(confirmedHistoryCode(code, code + "1"))
        assertFalse(confirmedHistoryCode(code, code.replaceRange(2, 3, if (code[2] == '0') "1" else "0")))
        assertFalse(confirmedHistoryCode("1234", "1234"))
        assertFalse(confirmedHistoryCode("g".repeat(64), "g".repeat(64)))
    }

    @Test fun restoredArchiveRequiresSeparateConsentAndSurvivesOnlyWithinItsOwnSchedule() {
        assertNull(HistoryPlan.decode(plan.encode()).archive)
        val old = newHistoryCode()
        val source = ScheduledArchive(old, digest("original archive"))
        val optedIn = HistoryPlan(id, owner, tree, code, archive = source)
        val receipt = receipt(2)
        val verified = optedIn.verified(receipt, receipt.digest, 200L).first.markCleanup().markFailed()
        val encoded = verified.encode()
        val decoded = requireNotNull(HistoryPlan.decode(encoded).archive)
        assertTrue(decoded.matches(digest("original archive")))
        assertFalse(decoded.matches(digest("replacement archive")))
        assertEquals(old, decoded.code)
        assertFalse(decoded.toString().contains(old))
        assertThrows(Exception::class.java) { HistoryPlan.decode(encoded.copyOf(encoded.size - 1)) }
        assertThrows(Exception::class.java) { HistoryPlan(id, owner, tree, old, archive = source) }
        assertThrows(Exception::class.java) { ScheduledArchive("invalid", digest("original archive")) }
        assertThrows(Exception::class.java) { ScheduledArchive(old, ByteArray(31)) }
    }

    @Test fun savedScheduleBindsJobAndAccountAndRejectsMalformedData() {
        val file = receipt(1)
        val encoded = plan.verified(file, file.digest, 111L).first.markCleanup().markFailed().encode()
        val restored = HistoryPlan.decode(encoded)
        assertTrue(restored.matches(id, owner))
        assertFalse(restored.matches(UUID.randomUUID(), owner))
        assertFalse(restored.matches(id, "@other:chat.example"))
        assertEquals(111L, restored.verifiedAt)
        assertTrue(restored.failed && restored.needsCleanup)
        assertEquals(tree, restored.folder)
        assertTrue(confirmedHistoryCode(code, restored.code))
        assertEquals(file.document, restored.receipts.single().document)
        assertTrue(restored.receipts.single().canPrune(file.name, file.digest))
        assertThrows(Exception::class.java) { HistoryPlan.decode(encoded.copyOf(encoded.size - 1)) }
        assertThrows(Exception::class.java) { HistoryPlan.decode(encoded + 1.toByte()) }
        assertThrows(Exception::class.java) { HistoryPlan.decode(encoded.clone().also { it[3] = 7 }) }
        assertThrows(Exception::class.java) { HistoryPlan.decode(ByteArray(HISTORY_PLAN_BYTES + 1)) }
        assertThrows(Exception::class.java) { HistoryPlan(id, owner, "file:///tmp/x", code) }
        assertThrows(Exception::class.java) { HistoryPlan(id, owner, tree, "broken") }
        assertFalse(plan.toString().contains(code))
    }

    @Test fun rotationNeverDropsAnOlderCopyForFailedOrReusedFiles() {
        var current = plan
        val files = (1..6).map(::receipt)
        for ((index, file) in files.withIndex()) {
            val (next, prune) = current.verified(file, file.digest, index + 1L)
            if (index < 3) assertNull(prune) else assertEquals(files[index - 3].document, prune!!.document)
            assertEquals(files.take(index + 1).takeLast(3).reversed().map { it.document },
                next.receipts.map { it.document })
            current = HistoryPlan.decode(next.encode())
        }
        val stable = current.encode()
        val other = receipt(7)
        assertThrows(Exception::class.java) { current.verified(other, digest("truncated"), 7) }
        assertThrows(Exception::class.java) { current.verified(files.last(), files.last().digest, 7) }
        val reused = HistoryReceipt(files.last().document, other.name, other.digest)
        assertThrows(Exception::class.java) { current.verified(reused, other.digest, 7) }
        val renamed = HistoryReceipt(other.document, files.last().name, other.digest)
        assertThrows(Exception::class.java) { current.verified(renamed, other.digest, 7) }
        assertArrayEquals(stable, current.encode())
        assertEquals(6L, current.markFailed().verifiedAt)
        assertEquals(3, current.markFailed().receipts.size)
    }

    @Test fun renamedOrModifiedDocumentsAreNeverCandidatesForRemoval() {
        val old = receipt(4)
        assertTrue(old.canPrune(old.name, old.digest))
        assertFalse(old.canPrune("my-copy.vxh", old.digest))
        assertFalse(old.canPrune(old.name, digest("a different archive")))
        assertThrows(Exception::class.java) { HistoryReceipt(old.document, "unrelated.vxh", old.digest) }
        assertThrows(Exception::class.java) { HistoryReceipt(old.document, old.name, ByteArray(2)) }
    }

    @Test fun cancellationDuringProviderReadStopsBeforeWritingAndEmptyOrStalledStreamsFail() {
        val out = ByteArrayOutputStream()
        val bytes = ByteArray(140_000) { (it and 255).toByte() }
        val hash = copyHistory(bytes.inputStream(), out) {}
        assertArrayEquals(bytes, out.toByteArray())
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(bytes), hash)
        assertArrayEquals(hash, copyHistory(out.toByteArray().inputStream(), null) {})
        var stopped = false
        val slow = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                stopped = true
                return super.read(b, off, len)
            }
        }
        out.reset()
        assertThrows(IllegalStateException::class.java) { copyHistory(slow, out) { check(!stopped) } }
        assertEquals(0, out.size())
        assertThrows(Exception::class.java) { copyHistory(ByteArray(0).inputStream(), out) {} }
        val stalled = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }
        assertThrows(Exception::class.java) { copyHistory(stalled, out) {} }
    }
}
