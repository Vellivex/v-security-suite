package com.vellivex.messenger

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class RelayItem(val id: String, val recipient: String, val expiresAt: Long, val remaining: Int)

/** Optional, installation-local custody. No account keys, session tokens or routing history enter the file. */
internal class MessengerRelayStore(context: Context, namespace: String = "primary",
    private val allowed: () -> Boolean = {
        val app = context.applicationContext as MessengerApplication
        app.emergency.lock.relayAllowed && !app.emergency.phase().blocksMessenger
    }, private val clock: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val boot: () -> Int = { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }) {
    init { require(namespace.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) }
    private val alias = "com.vellivex.messenger.nearby-custody.$namespace"
    private val file = AtomicFile(File(context.noBackupFilesDir, "messenger-nearby-custody-$namespace"))
    private fun exists() = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()
    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key() = keys().getKey(alias, null) as? SecretKey
    private fun newKey() = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
    }.generateKey()
    private fun <T> secured(block: () -> T): T {
        val token = synchronized(mutex) { generation }
        check(allowed()) { "Set up and unlock Messenger App Lock to use relay storage." }
        return synchronized(mutex) {
            check(token == generation) { "Relay storage changed. Open it again." }
            block()
        }
    }
    fun eligible(): Boolean = allowed()
    fun configured(): Boolean = synchronized(mutex) { exists() }
    fun enable() = secured {
        if (exists()) read() else {
            write(RelayLedger(latestClock = clock(), elapsedAnchor = elapsed(), bootAnchor = boot()), key() ?: newKey())
        }
        Unit
    }
    fun items(): List<RelayItem> = secured {
        if (!exists()) return@secured emptyList()
        val ledger = current()
        ledger.held.map { RelayItem(it.id, it.recipient, it.expiresAt, it.remaining) }
    }
    fun get(id: String): RelayParcel = secured {
        current().held.firstOrNull { it.id == id } ?: error("This relay package expired or was removed.")
    }
    fun keep(parcel: RelayParcel): Boolean = secured {
        val ledger = current()
        val inserted = ledger.keep(parcel, ledger.latestClock)
        write(ledger, checkNotNull(key()))
        val expected = ledger.held.first { it.id == parcel.id }
        check(read().held.any { it.id == expected.id && it.expiresAt == expected.expiresAt && it.remaining == expected.remaining })
        inserted
    }
    fun remove(id: String) = secured {
        val ledger = current()
        ledger.remove(id)
        write(ledger, checkNotNull(key()))
    }
    private fun current(): RelayLedger {
        check(exists()) { "Relay storage is off." }
        val ledger = read()
        val previous = ledger.latestClock
        val elapsedNow = elapsed()
        val bootNow = boot()
        val sameBoot = bootNow >= 0 && bootNow == ledger.bootAnchor && elapsedNow >= ledger.elapsedAnchor && ledger.elapsedAnchor >= 0
        // A wall-clock change cannot renew a parcel during the same boot. After reboot, an earlier
        // clock fails closed until it can be corrected. Apply expiry before returning any package.
        val now = if (sameBoot) maxOf(clock(), Math.addExact(previous, elapsedNow - ledger.elapsedAnchor)) else clock()
        val pruned = ledger.advance(now)
        ledger.elapsedAnchor = elapsedNow
        ledger.bootAnchor = bootNow
        if (pruned || ledger.latestClock - previous >= 300_000) write(ledger, checkNotNull(key()))
        return ledger
    }
    fun clear(): Boolean = synchronized(mutex) {
        generation++
        val present = exists() || File(file.baseFile.path + ".new").exists()
        val keyRemoved = runCatching {
            val ks = keys()
            ks.deleteEntry(alias)
            !ks.containsAlias(alias)
        }.getOrDefault(false)
        val fileRemoved = runCatching {
            file.delete()
            val partial = File(file.baseFile.path + ".new")
            if (partial.exists()) partial.delete()
            !exists() && !partial.exists()
        }.getOrDefault(false)
        fileRemoved && (keyRemoved || !present)
    }
    private fun read(): RelayLedger {
        val bytes = file.openRead().use { stream ->
            val size = stream.channel.size()
            require(size in 30..MAX_FILE.toLong())
            ByteArray(size.toInt()).also { DataInputStream(stream).readFully(it); require(stream.read() < 0) }
        }
        require(bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(key()), GCMParameterSpec(128, bytes, 1, 12))
        cipher.updateAAD(alias.encodeToByteArray())
        val plain = cipher.doFinal(bytes, 13, bytes.size - 13)
        try {
            return DataInputStream(ByteArrayInputStream(plain)).use { input ->
                val state = RelayLedger(latestClock = input.readLong(), elapsedAnchor = input.readLong(), bootAnchor = input.readInt())
                val count = input.readUnsignedByte()
                require(count <= RELAY_CAPACITY)
                repeat(count) { state.held += RelayParcel.parseRecord(input.readUTF()) }
                val removed = input.readUnsignedByte()
                require(count + removed <= 64)
                repeat(removed) { state.removed[input.readUTF()] = input.readLong() }
                require(input.read() < 0)
                state
            }
        } finally { plain.fill(0) }
    }
    private fun write(state: RelayLedger, key: SecretKey) {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            output.writeLong(state.latestClock); output.writeLong(state.elapsedAnchor); output.writeInt(state.bootAnchor)
            output.writeByte(state.held.size)
            state.held.forEach { output.writeUTF(it.wire()) }
            output.writeByte(state.removed.size)
            state.removed.forEach { (id, expiry) -> output.writeUTF(id); output.writeLong(expiry) }
        }
        val plain = buffer.toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(alias.encodeToByteArray())
        val ciphertext = try { cipher.doFinal(plain) } finally { plain.fill(0) }
        require(cipher.iv.size == 12 && ciphertext.size + 13 <= MAX_FILE)
        val stream = file.startWrite()
        try {
            stream.write(1); stream.write(cipher.iv); stream.write(ciphertext)
            file.finishWrite(stream)
        } catch (e: Exception) { file.failWrite(stream); throw e }
    }
    private companion object {
        const val MAX_FILE = RELAY_CAPACITY * RELAY_WIRE_LIMIT + 8192
        val mutex = Any()
        var generation = 0L
    }
}
