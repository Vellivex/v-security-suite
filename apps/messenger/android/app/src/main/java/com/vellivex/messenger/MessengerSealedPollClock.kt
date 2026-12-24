// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

// No network identifiers persisted. Keep a round-robin cursor so an active
// conversation never starves quiet groups or newly established contacts.
internal class SealedPollClock {
    private val due = mutableMapOf<String,Long>()
    private var last: String? = null
    fun next(rooms: List<String>, selected: String?, now: Long): String? {
        due.keys.retainAll(rooms.toSet())
        if (rooms.isEmpty()) return null
        val start = rooms.indexOf(last) + 1
        for (step in rooms.indices) {
            val room = rooms[(start + step) % rooms.size]
            if (now < (due[room] ?: 0L)) continue
            last = room
            due[room] = now + if (room == selected) 3_000L else 20_000L
            return room
        }
        return null
    }
    fun more(room: String) { due.remove(room) }
    fun pause(room: String, now: Long) { due[room] = now + 60_000L }
}
