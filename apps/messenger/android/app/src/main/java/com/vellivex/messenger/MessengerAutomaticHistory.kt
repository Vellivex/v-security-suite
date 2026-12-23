// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.io.File
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

// One row per Matrix event, including a sender's own group message. 256
// buckets cap the account at 16,384 rows and 64 MiB of encrypted records.
// Names reveal no room, account, sender or event ID. The account Android
// Keystore key authenticates the complete record path in MessengerSessionStore.
private const val DIRECTORY = "automatic-receipts46"
private const val ROW_LIMIT = 64
private const val BYTE_LIMIT = 256 * 1024
private val fileName = Regex("([A-Za-z0-9_-]{43}\\.[A-Za-z0-9_-]{43})-v1\\.gcm(?:\\.(?:bak|new))?")
private val textFields = setOf("msgtype","body","m.relates_to","m.new_content","m.mentions",
    FORWARDED_FIELD,SITE_PREVIEW_FIELD,POLL_FIELD,PROFILE_SHARE_FIELD)
private const val KEY_WRAP = "com.vellivex.automatic.group-key.v1"
internal val automaticReceiptLock = Any()

private fun opaque(value: String) =
    protectedDigest(value).replace('/','_').replace('+','-').removeSuffix("=")

// Accept only durable, rendered content. Control packets, ephemeral calls,
// view-once, timers, linked-device commands and unknown message extensions
// cannot opt into long-term storage just by omitting their expiry.
internal fun automaticHistoryBody(body: JSONObject, server: String, sentAt: Long): Boolean {
    val text = body.opt("body") as? String ?: return false
    if (text.isBlank() || messengerTransferName(text) != null) return false
    return when (body.opt("msgtype")) {
        "m.text" -> {
            if (body.keys().asSequence().any { it !in textFields }) return false
            if (body.has(POLL_FIELD)) return body.length() == 3 && readPollStart(body) != null
            if (body.has("m.new_content")) {
                val replacement = body.optJSONObject("m.new_content") ?: return false
                if (replacement.length() != 2 || replacement.opt("msgtype") != "m.text" ||
                    replacement.opt("body") !is String || text != "* " + replacement.getString("body") ||
                    body.optJSONObject("m.relates_to")?.opt("rel_type") != "m.replace") return false
            }
            true
        }
        "m.location" -> body.length() == 3 && MessengerLocation.parse(body.optString("geo_uri")) != null
        "m.image","m.video","m.audio","m.file" -> !body.has(EXPIRY_FIELD) && !body.has(VIEW_ONCE_FIELD) &&
            parseProtectedMedia(body,sentAt,server,sentAt) != null
        else -> false
    }
}

/**
 * Local receipts can re-open only the same authenticated Matrix event.
 * Call after validating the SDK sender, room and current history policy.
 * Historical groups additionally require the original local membership
 * event and a successful AutomaticGroup.open before saving a key wrap.
 *
 * A receipt is never a ratchet backup. Losing the local account key makes
 * every record unreadable, and no read or write here creates any key.
 */
internal class AutomaticHistoryReceipts(
    private val directory: File, store: String, private val room: String,
    private val load: (String) -> JSONObject?,
    private val write: (String,ByteArray) -> Unit,
    private val delete: (String) -> Unit,
) {
    private val prefix = opaque(store + "\n" + room) + "."
    private val base = File(directory,DIRECTORY)
    private val labelRecord = "automatic-labels-" + opaque(prefix)
    private var labelChain: List<String>? = null

    // Edits to our own member label replace a Matrix membership event. Retain
    // only transitions confirmed on this installation. A new join never matches
    // the head, even if an earlier group has exactly the same participants.
    fun previousLabels(current: String): Set<String> = synchronized(automaticReceiptLock) {
        val values = try {
            labelChain ?: load(labelRecord)?.getJSONArray("events")?.let { events ->
                require(events.length() in 2..65)
                List(events.length()) { events.getString(it) }
            }.orEmpty().also { labelChain = it }
        } catch (_: Exception) { emptyList<String>() }
        if (values.firstOrNull() == current) values.drop(1).toSet() else emptySet()
    }

    fun ownLabelChanged(before: String, after: String) = synchronized(automaticReceiptLock) {
        require(before != after && listOf(before,after).all { it.startsWith('$') && it.length in 2..255 })
        val events = (listOf(after,before) + previousLabels(before)).distinct().take(65)
        val bytes = JSONObject().put("events",JSONArray(events)).toString().encodeToByteArray()
        try { write(labelRecord,bytes); labelChain = events } finally { bytes.fill(0) }
    }

    fun leftRoom() = synchronized(automaticReceiptLock) {
        labelChain = emptyList()
        delete(labelRecord)
    }

    private fun path(id: String): String {
        val tag = protectedDigest(prefix + id)
        val bucket = (Base64.getDecoder().decode(tag)[0].toInt() and 255).toString(16).padStart(2,'0')
        return "$DIRECTORY/$bucket/$prefix" + tag.replace('/','_').replace('+','-').removeSuffix("=")
    }

    private fun valid(event: AutomaticEvent) = !event.toDevice && event.packet.kind == "data" &&
        event.id.startsWith('$') && event.id.length in 2..512 && event.time > 0 &&
        event.expiry == Long.MAX_VALUE && (event.authenticatedExpiry ?: Long.MAX_VALUE) == Long.MAX_VALUE

    private fun binding(e: AutomaticEvent) = protectedDigest(
        JSONArray(listOf(prefix,e.id,e.time,e.own,e.packet.sender,e.packet.recipient,e.packet.reference)).toString())

    fun read(event: AutomaticEvent, now: Long): JSONObject? = synchronized(automaticReceiptLock) {
        if (now <= 0 || !valid(event)) return@synchronized null
        try {
            val row = load(path(event.id)) ?: return@synchronized null
            if (row.length() != 3 || row.opt("binding") != binding(event) || row.getLong("time") != event.time)
                return@synchronized null
            row.getJSONObject("content")
        } catch (_: Exception) { null }
    }

    fun save(event: AutomaticEvent, content: JSONObject, expires: Long,
        rendered: JSONObject = content): Boolean = synchronized(automaticReceiptLock) {
        try {
            if (!valid(event) || expires != Long.MAX_VALUE || !event.matches(room,content) ||
                !automaticHistoryBody(rendered,event.packet.sender.substringAfter(':'),event.time)) return@synchronized false
            if (content.has(KEY_WRAP)) {
                if (content.length() != 1 || content.optJSONObject(KEY_WRAP)?.length() != 2 ||
                    rendered === content) return@synchronized false
            } else if (rendered !== content && content.toString() != rendered.toString()) return@synchronized false

            val name = path(event.id)
            val existing = load(name)
            if (existing != null) return@synchronized existing.opt("binding") == binding(event)
            val clear = JSONObject().put("binding",binding(event)).put("time",event.time)
                .put("content",content).toString().encodeToByteArray()
            try {
                if (clear.size > 30_000) return@synchronized false
                val bucket = name.substringBeforeLast('/')
                makeSpace(bucket,clear.size + 28)
                write(name,clear)
                true
            } finally { clear.fill(0) }
        } catch (_: Exception) { false }
    }

    // Count the complete size of interrupted AtomicFile generations too.
    private fun entries(bucket: File) = bucket.listFiles().orEmpty().mapNotNull { file ->
        val stem = fileName.matchEntire(file.name)?.groupValues?.get(1) ?: return@mapNotNull null
        stem to file
    }.groupBy({ it.first },{ it.second })

    private fun makeSpace(bucket: String, bytes: Int) {
        val current = entries(File(directory,bucket))
        var rows = current.size
        var available = BYTE_LIMIT - current.values.flatten().sumOf { it.length() }
        if (rows < ROW_LIMIT && bytes <= available) return
        for ((name,files) in current.entries.sortedBy { it.value.maxOf(File::lastModified) }) {
            val released = files.sumOf(File::length)
            delete("$bucket/$name")
            check(files.none { it.exists() })
            available += released
            if (--rows < ROW_LIMIT && bytes <= available) return
        }
    }

    fun remove(id: String) = synchronized(automaticReceiptLock) {
        if (id.startsWith('$') && id.length in 2..512) delete(path(id))
    }

    fun clear(through: Long = Long.MAX_VALUE) = synchronized(automaticReceiptLock) {
        for (bucket in base.listFiles().orEmpty()) {
            if (!bucket.isDirectory || !bucket.name.matches(Regex("[0-9a-f]{2}"))) continue
            for (name in entries(bucket).keys) {
                if (!name.startsWith(prefix)) continue
                val file = "$DIRECTORY/${bucket.name}/$name"
                val old = through == Long.MAX_VALUE || try {
                    (load(file)?.getLong("time") ?: 0L) <= through
                } catch (_: Exception) { true }
                if (old) delete(file)
            }
        }
    }

    override fun toString() = "AutomaticHistoryReceipts(private)"
}
