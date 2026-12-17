package com.vellivex.messenger

import android.util.AtomicFile
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Lives under the existing session's no-backup directory and is retired with that session. */
internal class MessengerSafetyStore(directory: File, private val owner: String, storeKey: ByteArray) {
    private val file = AtomicFile(File(directory, "conversation-safety.gcm"))
    private val key = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(storeKey, "HmacSHA256"))
        doFinal("com.vellivex.messenger/safety/v1".encodeToByteArray())
    }

    private fun cipher(mode: Int, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        updateAAD(owner.encodeToByteArray())
    }

    @Volatile var policy = read()
        private set

    private fun read(): MessengerSafetyPolicy {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return MessengerSafetyPolicy()
        val encrypted = file.readFully()
        require(encrypted.size in 29..LIMIT)
        val clear = cipher(Cipher.DECRYPT_MODE, encrypted.copyOfRange(0, 12)).doFinal(encrypted, 12, encrypted.size - 12)
        return try { MessengerSafetyPolicy.decode(clear) } finally { clear.fill(0) }
    }

    // The repository serializes all mutations and teardown under its connection mutex.
    fun save(next: MessengerSafetyPolicy) {
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val clear = next.encode()
        val sealed = try { nonce + cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(clear) } finally { clear.fill(0) }
        require(sealed.size <= LIMIT)
        val output = file.startWrite()
        try {
            output.write(sealed)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
        check(file.readFully().contentEquals(sealed))
        policy = next
    }

    fun close() = key.fill(0)

    private companion object {
        const val LIMIT = 8 * 1024 * 1024
    }
}
