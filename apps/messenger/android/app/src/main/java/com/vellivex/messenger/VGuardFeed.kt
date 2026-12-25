// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64

/** Only these public lists may survive the screen. No device observations or search history. */
internal class VGuardReference(
    val serial: Long, val issued: LocalDate, val expires: LocalDate, val observed: LocalDate,
    val bodyHash: String, val rules: VGuardIndicators.Rules, val domains: Set<String>,
) {
    fun current(day: LocalDate) = !day.isBefore(issued) && day.isBefore(expires)
    val label get() = "Echap · source $observed · list $serial"
    fun domain(value: String): Boolean? = VGuardFeed.hostHash(value)?.let { it in domains }
}

internal object VGuardFeed {
    const val FILE = "vguard-indicators-v1.txt"
    const val LIMIT = 262144
    const val FIRST = 2026122501L
    const val ENDPOINT = "https://raw.githubusercontent.com/Vellivex/v-security-suite/data/vguard-indicators/apps/messenger/docs/vguard-indicators-v1.txt"
    private const val KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE+5ImlJFOhOLJo7ATzfx3zNlABF4IqzrIKo/KYxnPeBOtFC90gMQxry8gsAhxedoHF7TGITcr+YYebSREMwtcZA=="
    private const val INITIAL_BODY = "41fb11ab2c71a273d8fa6a385b79d9cfc6f39a87e2382a8fc75734d92046a210"
    private val packageId = Regex("[A-Za-z0-9_]+(?:[.][A-Za-z0-9_]+)+")
    private val hostLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
    private val fingerprint = Regex("[A-F0-9]{40}")
    private val hostDigest = Regex("[a-f0-9]{64}")
    private val commit = Regex("[a-f0-9]{40}")
    private val hex = "0123456789abcdef"
    private val verifierKey by lazy {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(KEY)))
    }
    private var bundled: VGuardReference? = null
    private var knownCache: Pair<String, VGuardReference>? = null

    fun today(): LocalDate = LocalDate.now(ZoneOffset.UTC)

    fun sha(bytes: ByteArray): String = buildString(64) {
        for (b in MessageDigest.getInstance("SHA-256").digest(bytes)) {
            append(hex[(b.toInt() ushr 4) and 15])
            append(hex[b.toInt() and 15])
        }
    }

    /** Hostname only. Never interpret URLs, plain IPs or a trailing dot as a suffix wildcard. */
    fun hostHash(value: String): String? {
        if (value.length !in 3..254) return null
        val host = value.removeSuffix(".")
        if (host.length > 253 || '.' !in host) return null
        val parts = host.split('.')
        if (parts.last().all { it in '0'..'9' } || !parts.all(hostLabel::matches)) return null
        return sha(host.lowercase().toByteArray(Charsets.US_ASCII))
    }

    fun read(input: InputStream, active: () -> Unit = {}): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            active()
            val n = input.read(buffer)
            if (n == -1) return out.toByteArray()
            require(n > 0 && out.size() <= LIMIT - n)
            out.write(buffer, 0, n)
        }
    }

    fun verify(data: ByteArray): VGuardReference {
        require(data.size in 150..LIMIT)
        val pos = data.indexOf(10.toByte())
        require(pos in 96..108 && data.last() == 10.toByte())
        val header = String(data, 0, pos, Charsets.US_ASCII)
        require(header.startsWith("VGUARD1 "))
        val sig = Base64.getDecoder().decode(header.substring(8))
        require("VGUARD1 " + Base64.getEncoder().encodeToString(sig) == header)
        val body = data.copyOfRange(pos + 1, data.size)
        val signed = Signature.getInstance("SHA256withECDSA").run {
            initVerify(verifierKey)
            update(body)
            verify(sig)
        }
        require(signed)
        val entry = parseVerified(body)
        if (entry.serial == FIRST) require(entry.bodyHash == INITIAL_BODY)
        return entry
    }

    // Caller must verify the detached signature before inspecting the records.
    internal fun parseVerified(body: ByteArray): VGuardReference {
        require(body.size in 1..LIMIT && body.last() == 10.toByte())
        require(body.all { it.toInt() == 10 || it.toInt() in 32..126 })
        val lines = body.toString(Charsets.US_ASCII).dropLast(1).split('\n')
        require(lines.size in 5..7500 && lines[1] == "Echap CC-BY-4.0")
        val fields = lines.first().split(' ')
        require(fields.size == 6 && fields[0] == "VELLIVEX-VGUARD-1" && commit.matches(fields[5]))
        val serial = fields[1].toLong()
        require(serial in FIRST..9999999999L && serial.toString() == fields[1])
        val (issued, expires, observed) = fields.subList(2, 5).map {
            require(it.length == 10)
            LocalDate.parse(it).also { day -> require(day.toString() == it) }
        }
        require(!observed.isAfter(issued) && expires.isAfter(issued) && !expires.isAfter(issued.plusDays(90)))
        val packages = mutableSetOf<String>()
        val certificates = mutableSetOf<String>()
        val hosts = mutableSetOf<String>()
        var group = 0
        var prev = ""
        for (i in 2 until lines.size) {
            val line = lines[i]
            require(line.length in 3..257 && line[1] == ' ')
            val value = line.substring(2)
            val next = "PCD".indexOf(line[0])
            require(next >= group && (next != group || value > prev))
            group = next
            prev = value
            when (group) {
                0 -> require(packageId.matches(value) && packages.add(value))
                1 -> require(fingerprint.matches(value) && certificates.add(value))
                2 -> require(hostDigest.matches(value) && hosts.add(value))
                else -> error("Unsupported record")
            }
        }
        require(packages.isNotEmpty() && certificates.isNotEmpty() && hosts.isNotEmpty())
        return VGuardReference(serial, issued, expires, observed, sha(body),
            VGuardIndicators.Rules(packages, certificates), hosts)
    }

    fun canReplace(old: VGuardReference, next: VGuardReference, today: LocalDate): Boolean {
        if (!next.current(today) || next.issued < old.issued || next.observed < old.observed) return false
        return next.serial > old.serial || (next.serial == old.serial && next.bodyHash == old.bodyHash)
    }

    private fun cache(context: Context) = AtomicFile(File(context.noBackupFilesDir, "vguard-public-v1.txt"))

    /** A damaged or unavailable update cannot remove the APK's verified baseline. */
    @Synchronized fun local(context: Context): VGuardReference {
        val initial = bundled ?: context.assets.open(FILE).use { verify(read(it)) }.also {
            require(it.serial == FIRST)
            bundled = it
        }
        return try {
            val data = cache(context).openRead().use { read(it) }
            val hash = sha(data)
            val ref = knownCache?.takeIf { it.first == hash }?.second ?: verify(data).also {
                knownCache = hash to it
            }
            if (ref.serial > initial.serial && ref.issued >= initial.issued && ref.observed >= initial.observed) ref else initial
        } catch (_: Exception) { initial }
    }

    @Synchronized fun install(context: Context, bytes: ByteArray, active: () -> Unit): VGuardReference {
        val next = verify(bytes)
        val old = local(context)
        require(canReplace(old, next, today()))
        active()
        if (old.serial == next.serial) return old
        val dest = cache(context)
        val output = dest.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            active()
            dest.finishWrite(output)
        } catch (ex: Exception) {
            dest.failWrite(output)
            throw ex
        }
        return local(context).also { require(it.bodyHash == next.bodyHash) }
    }

    fun domainHit(context: Context, host: String): Boolean? = try {
        local(context).domain(host)
    } catch (_: Exception) { null }
}
