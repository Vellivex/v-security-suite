// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// The repository owns an exclusive account transaction during read/change/save.
// An incomplete rotation suspends this pair. Never restore an old ratchet or
// import its state from a history backup. No public ID appears in the filename.
internal class MessengerProtectedStore(directory: File, namespace: String, store: String, room: String) {
    private val label = protectedDigest(store + "\n" + room).replace('/','_').replace('+','-').removeSuffix("=")
    private val prefix = domain(namespace) + label + "."
    private val file = AtomicFile(File(directory, "protected-" + label + ".gcm"))
    private val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun live() = keys.aliases().toList().filter { it.startsWith(prefix) }
    private var loaded = false
    private var generation: String? = null
    private var version: String? = null

    fun read(pair: ProtectedPair): ProtectedConversation? = readRecord(pair.tag) { ProtectedConversation.open(pair,it) }

    fun readAutomatic(pair: ProtectedPair): AutomaticConversation? =
        readRecord(pair.tag) { AutomaticConversation.open(pair,it) }

    fun readNotes(identity: AutomaticNoteIdentity): AutomaticNotes? =
        readRecord(identity.tag) { AutomaticNotes.open(identity,it) }

    // Private group state shares the existing account erasure and crash-safe
    // key rotation, under its own non-room storage domain.
    fun readRoster(owner: String): ByteArray? =
        readRecord(PRIVATE_ROSTER_STORE + owner) { it.copyOf() }

    fun saveRoster(owner: String, bytes: ByteArray) =
        saveRecord(PRIVATE_ROSTER_STORE + owner) { bytes }

    // Pin on first authenticated contact, even if that happens in a group.
    // A newly created room cannot bypass the original account/device pin.
    fun pinAutomaticTrust(pair: ProtectedPair) {
        val tag = checkNotNull(pair.continuity)
        val exists = readRecord(tag) {
            check(it.contentEquals(tag.encodeToByteArray()))
            true
        }
        if (exists == null) saveRecord(tag) { tag.encodeToByteArray() }
    }

    private fun <T> readRecord(tag: String, decode: (ByteArray) -> T): T? {
        check(!loaded)
        val aliases = live()
        if (aliases.isEmpty()) {
            check(!file.baseFile.exists() && !File(file.baseFile.path+".bak").exists())
            loaded = true
            return null
        }
        val name = aliases.single()
        val secret = checkNotNull(keys.getKey(name,null) as? SecretKey)
        val bytes = file.openRead().use { stream ->
            val size = stream.channel.size()
            check(size in 29L..950028L)
            ByteArray(size.toInt()).also {
                DataInputStream(stream).readFully(it)
                check(stream.read() == -1)
            }
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,secret,GCMParameterSpec(128,bytes,0,12))
        cipher.updateAAD(name.encodeToByteArray())
        val clear = cipher.doFinal(bytes,12,bytes.size-12)
        try {
            val session = decode(clear)
            generation = name
            version = tag
            loaded = true
            return session
        } finally { clear.fill(0) }
    }

    fun save(session: ProtectedConversation) {
        saveRecord(session.pair.tag,session::save)
        session.persisted()
    }

    fun saveAutomatic(session: AutomaticConversation) {
        saveRecord(session.pair.tag,session::save)
        session.persisted()
    }

    fun saveNotes(notes: AutomaticNotes) = saveRecord(notes.identity.tag,notes::save)

    private fun saveRecord(tag: String, serialize: () -> ByteArray) {
        check(loaded && (version==null || version==tag))
        val prior = generation
        check(live()==listOfNotNull(prior))
        val name = prefix + UUID.randomUUID().toString()
        val clear = serialize()
        try {
            val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(name,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true).setKeySize(256).build())
                generateKey()
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,key)
            cipher.updateAAD(name.encodeToByteArray())
            check(cipher.iv.size==12)
            val record = cipher.iv + cipher.doFinal(clear)
            val output = file.startWrite()
            try {
                output.write(record)
                output.fd.sync()
                file.finishWrite(output)
            } catch (e: Throwable) {
                file.failWrite(output)
                throw e
            }
            check(file.readFully().contentEquals(record))
            if (prior!=null) keys.deleteEntry(prior)
            check(live()==listOf(name))
            generation = name
            version = tag
        } finally { clear.fill(0) }
    }
    companion object {
        private fun domain(namespace: String) = "com.vellivex.messenger.protected." + namespace + "."
        fun clear(keys: KeyStore, namespace: String) {
            val scope = domain(namespace)
            keys.aliases().toList().filter { it.startsWith(scope) }.forEach { keys.deleteEntry(it) }
            check(keys.aliases().toList().none { it.startsWith(scope) })
        }
    }
}
