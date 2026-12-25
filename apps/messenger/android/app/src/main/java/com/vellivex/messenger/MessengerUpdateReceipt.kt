package com.vellivex.messenger

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

// Persist one release identity outside backups. No account, timestamps, URLs or chat data.
// This detects server regressions within this installation. It is not protection against
// clearing local app data or a malicious operating system.
private val receiptFormat = Regex("([1-9][0-9]{0,5}) ([1-9][0-9]{6,8}) ([a-f0-9]{64})")
private val receiptLock = Any()

private fun MessengerUpdate.receiptLine(): String = "$number $bytes $digest"

private fun String.asReceipt(): MessengerUpdate {
    val fields = requireNotNull(receiptFormat.matchEntire(this)).groupValues
    val bytes = fields[2].toLong()
    require(bytes in 1_000_000L..500_000_000L)
    return MessengerUpdate(fields[1].toInt(), bytes, fields[3])
}

internal fun MessengerUpdate.matchesApk(apk: File): Boolean {
    if (bytes !in 1_000_000L..500_000_000L || !apk.isFile || apk.length() != bytes) return false
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var total = 0L
    apk.inputStream().use { stream ->
        while (true) {
            val size = stream.read(buffer)
            if (size == -1) break
            total += size
            if (size <= 0 || total > bytes) return false
            hash.update(buffer, 0, size)
        }
    }
    return total == bytes && hash.digest().joinToString("") { "%02x".format(it) } == digest
}

// Check the currently installed universal APK when a matching receipt is available.
// A higher offer cannot erase evidence of a mismatch at the installed version.
internal fun rememberVerifiedRelease(
    folder: File, installedVersion: Int, installedApk: File, offer: MessengerUpdate
): Boolean = synchronized(receiptLock) {
    require(offer.number >= installedVersion && installedVersion > 0)
    val line = offer.receiptLine()
    line.asReceipt()
    val file = File(folder, "messenger-alpha-receipt-v1")
    val previous = if (!file.exists()) null else {
        require(file.isFile && file.length() in 73L..81L)
        file.readText(Charsets.US_ASCII).asReceipt()
    }
    if (previous != null) {
        require(offer.number >= previous.number)
        if (offer.number == previous.number) require(line == previous.receiptLine())
    }
    val applicable = listOfNotNull(previous, offer).firstOrNull { it.number == installedVersion }
    if (applicable != null) require(applicable.matchesApk(installedApk))
    if (previous?.receiptLine() != line) {
        val temp = File.createTempFile("update-", ".tmp", folder)
        try {
            temp.outputStream().use {
                it.write(line.toByteArray(Charsets.US_ASCII))
                it.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
    applicable != null
}
