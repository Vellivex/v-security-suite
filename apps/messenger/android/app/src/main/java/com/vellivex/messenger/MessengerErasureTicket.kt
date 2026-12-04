package com.vellivex.messenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal enum class ErasurePhase { Off, Preparing, Armed, LocalPurgeRequired, PendingServer, NeedsAttention, Completed, Unavailable }

internal data class ErasureTicket(
    val phase: ErasurePhase,
    val origin: String = "",
    val credential: String = "",
    val userId: String = "",
    val deviceId: String = "",
    val action: String = "",
    val challenge: String = "",
    val confirming: Boolean = false,
    val submitted: Boolean = false,
    val voluntary: Boolean = false,
) {
    // Keep credentials and identifiers out of diagnostic strings.
    override fun toString() = "ErasureTicket(phase=$phase)"
}

/** Independent of the chat/session keys that are removed before a queued request can run. */
internal class ErasureTicketFile(context: Context, namespace: String, closureDraft: Boolean = false) {
    init { require(namespace.matches(Regex("[A-Za-z0-9_-]{1,48}"))) }
    private val kind = if (closureDraft) "closure-draft" else "erasure"
    private val file = AtomicFile(File(context.noBackupFilesDir, "messenger-$kind-$namespace"))
    private val alias = "com.vellivex.messenger.$kind.$namespace"
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key() = keyStore().getKey(alias, null) as? SecretKey
    private fun newKey() = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
    }.generateKey()

    fun read(): ErasureTicket {
        val bytes = try {
            file.openRead().use { input ->
                require(input.channel.size() in 30..8192)
                java.io.DataInputStream(input).let { stream -> ByteArray(input.channel.size().toInt()).also(stream::readFully) }
            }
        } catch (missing: FileNotFoundException) {
            check(key() == null && !file.baseFile.exists())
            return ErasureTicket(ErasurePhase.Off)
        }
        require(bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, checkNotNull(key()), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            updateAAD(alias.toByteArray(Charsets.UTF_8))
        }
        val clear = cipher.doFinal(bytes, 13, bytes.size - 13)
        try {
            val json = JSONObject(clear.toString(Charsets.UTF_8))
            val phase = ErasurePhase.valueOf(json.getString("phase"))
            val ticket = ErasureTicket(phase, json.getString("origin"), json.getString("credential"), json.getString("user"),
                json.getString("device"), json.getString("action"), json.getString("challenge"), json.getBoolean("confirming"), json.getBoolean("submitted"), json.optBoolean("voluntary"))
            check(phase != ErasurePhase.Unavailable)
            if (phase !in setOf(ErasurePhase.Off, ErasurePhase.Completed)) {
                check(ticket.origin.isNotBlank() && ticket.credential.matches(Regex("[a-zA-Z0-9_-]{43}")))
            }
            if (phase == ErasurePhase.Preparing || phase == ErasurePhase.Armed) {
                check(ticket.userId.isNotBlank() && ticket.deviceId.isNotBlank())
            }
            return ticket
        } finally { clear.fill(0) }
    }

    fun clearClosureDraft() {
        check(kind == "closure-draft")
        file.delete()
        check(!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists() && !File(file.baseFile.path + ".new").exists())
        val keys = keyStore()
        keys.deleteEntry(alias)
        check(!keys.containsAlias(alias))
    }

    fun write(t: ErasureTicket) {
        val json = JSONObject().put("phase", t.phase.name).put("origin", t.origin).put("credential", t.credential)
            .put("user", t.userId).put("device", t.deviceId).put("action", t.action)
            .put("challenge", t.challenge).put("confirming", t.confirming).put("submitted", t.submitted).put("voluntary", t.voluntary)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key() ?: newKey())
            updateAAD(alias.toByteArray(Charsets.UTF_8))
        }
        check(cipher.iv.size == 12)
        val clear = json.toString().toByteArray(Charsets.UTF_8)
        val encoded = try { byteArrayOf(1) + cipher.iv + cipher.doFinal(clear) } finally { clear.fill(0) }
        val out = file.startWrite()
        try {
            out.write(encoded)
            out.fd.sync()
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        file.finishWrite(out)
        // AtomicFile can log a failed rename instead of throwing. Prove the exact committed
        // record (and directory entry) is durable before permitting a destructive state transition.
        val parent = checkNotNull(file.baseFile.parentFile)
        check(parent.isDirectory)
        val directory = Os.open(parent.absolutePath, OsConstants.O_RDONLY, 0)
        try { Os.fsync(directory) } finally { Os.close(directory) }
        file.openRead().use { input ->
            check(input.channel.size() == encoded.size.toLong())
            val committed = ByteArray(encoded.size)
            java.io.DataInputStream(input).readFully(committed)
            check(MessageDigest.isEqual(encoded, committed))
        }
    }
}
