package com.vellivex.messenger

import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class MessengerInboxFolders(val pinned: Set<String> = emptySet(), val archived: Set<String> = emptySet()) {
    internal fun move(roomId: String, destination: InboxDestination): MessengerInboxFolders = when (destination) {
        InboxDestination.Inbox -> copy(pinned = pinned - roomId, archived = archived - roomId)
        InboxDestination.Pinned -> copy(pinned = pinned + roomId, archived = archived - roomId)
        InboxDestination.Archived -> copy(pinned = pinned - roomId, archived = archived + roomId)
    }

    internal fun roomsFor(rooms: List<MessengerRoom>, filter: InboxFilter): List<MessengerRoom> {
        val selected = rooms.filter { room ->
            when (filter) {
                InboxFilter.All -> room.id !in archived
                InboxFilter.Groups -> room.isGroup && room.id !in archived
                InboxFilter.Archived -> room.id in archived
            }
        }
        return selected.sortedByDescending { it.id in pinned }
    }
}

internal enum class InboxFilter(val label: String) { All("All"), Groups("Groups"), Archived("Archived") }
internal enum class InboxDestination { Inbox, Pinned, Archived }

/** Lives inside the Matrix session's no-backup directory, using its Keystore key with distinct AAD. */
internal class MessengerInboxFolderStore(
    private val directory: File,
    private val alias: String,
    account: String,
) {
    private val record = AtomicFile(File(directory, "inbox-folders.gcm"))
    private val binding = "vellivex.inbox.v1\u0000${directory.name}\u0000$account".encodeToByteArray()

    fun read(): MessengerInboxFolders = synchronized(lock) { readRecord() }

    fun move(roomId: String, destination: InboxDestination): MessengerInboxFolders = synchronized(lock) {
        check(directory.isDirectory)
        val before = readRecord()
        val after = before.move(roomId, destination)
        if (before == after) return@synchronized after
        val json = JSONObject()
        after.pinned.forEach { json.put(it, "pinned") }
        after.archived.forEach { json.put(it, "archived") }
        val clear = json.toString().encodeToByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(binding)
        val bytes = try { cipher.iv + cipher.doFinal(clear) } finally { clear.fill(0) }
        val output = record.startWrite()
        try {
            output.write(bytes)
            record.finishWrite(output)
        } catch (e: Exception) {
            record.failWrite(output)
            throw e
        }
        after
    }

    private fun readRecord(): MessengerInboxFolders {
        val bytes = try { record.openRead().use { it.readBytes() } }
        catch (e: java.io.FileNotFoundException) {
            if (record.baseFile.exists() || File(record.baseFile.path + ".bak").exists()) throw e
            return MessengerInboxFolders()
        }
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(binding)
        val clear = cipher.doFinal(bytes, 12, bytes.size - 12)
        try {
            val json = JSONObject(clear.decodeToString())
            val pins = mutableSetOf<String>()
            val archive = mutableSetOf<String>()
            for (id in json.keys()) when (json.getString(id)) {
                "pinned" -> pins.add(id)
                "archived" -> archive.add(id)
                else -> error("Unknown conversation folder")
            }
            return MessengerInboxFolders(pins, archive)
        } finally { clear.fill(0) }
    }

    private fun key(): SecretKey = requireNotNull(
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as? SecretKey
    )

    private companion object { val lock = Any() }
}
