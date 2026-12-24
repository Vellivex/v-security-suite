// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerAutomaticTest {
    private val owner = "@anna:test"
    private val peer = "@bea:test"
    private val room = "!alpha:test"
    private val master = protectedDigest("owner master")
    private val phone = SafetyDevice("PHONE","primary",true,null)

    @Test fun strictWireRejectsAmbiguousShapesAndInvalidRouting() {
        val packet = AutomaticPacket("data",owner,peer,protectedDigest("tag"),protectedDigest("cipher"))
        fun outer() = JSONObject(packet.content())
        assertEquals(packet.reference,AutomaticPacket.read(outer())?.reference)
        assertFalse(packet.toString().contains(owner))
        assertNull(AutomaticPacket.read(outer().put("m.relates_to",JSONObject())))
        assertNull(AutomaticPacket.read(outer().put("body","changed")))
        assertNull(AutomaticPacket.read(outer().put("msgtype","m.file")))
        for ((field,bad) in listOf("sender" to peer,"recipient" to "unknown","recipient" to 1,
            "kind" to "plain", "extra" to true, "data" to "A===", "tag" to "AA==")) {
            val wire = outer()
            wire.getJSONObject(AUTOMATIC_FIELD).put(field,bad)
            assertNull(AutomaticPacket.read(wire))
        }
    }

    @Test fun recordNamesAreSeparateAndStable() {
        assertEquals(automaticStoreRoom(room,peer),automaticStoreRoom(room,peer))
        assertNotEquals(automaticStoreRoom(room,peer),automaticStoreRoom(room,owner))
        assertNotEquals(automaticStoreRoom(room,peer),automaticStoreRoom("!other:test",peer))
        assertNotEquals(automaticNotesRoom(room),automaticStoreRoom(room,peer))
        assertFalse(automaticStoreRoom(room,peer).contains(peer))
    }

    @Test fun notesBindToSoleCurrentVerifiedIdentityAndRoom() {
        fun identity(id: String = room, key: String = master, devices: List<SafetyDevice> = listOf(phone)) =
            checkedAutomaticNotes(owner,id,phone.id,key,devices)
        for (bad in listOf(emptyList(),listOf(phone.copy(current = false)),listOf(phone.copy(id = "new")),
            listOf(phone,phone.copy(id = "other",current = false))))
            assertTrue(runCatching { identity(devices = bad) }.isFailure)
        assertTrue(runCatching { identity(key = "untrusted") }.isFailure)
        val notes = AutomaticNotes.start(identity())
        val saved = notes.save()
        assertTrue(runCatching { AutomaticNotes.open(identity(id = "!next:test"),saved) }.isFailure)
        assertTrue(runCatching { AutomaticNotes.open(identity(key = protectedDigest("new")),saved) }.isFailure)
        val restored = AutomaticNotes.open(identity(),saved)
        saved.fill(0)
        val body = JSONObject().put("file",JSONObject().put("k","attachment-secret"))
        val wire = notes.seal(body,10,Long.MAX_VALUE)
        assertFalse(wire.toString().contains("attachment-secret"))
        assertEquals(body.toString(),restored.open(wire,11)?.toString())
        assertNotEquals(wire.toString(),notes.seal(body,10,Long.MAX_VALUE).toString())
        assertNull(AutomaticNotes.start(identity()).open(wire,11))
        assertNull(restored.open(JSONObject(wire.toString()).put("forwarded",true),11))
        val timed = notes.seal(body,10,20)
        assertNotNull(restored.open(timed,19))
        assertNull(restored.open(timed,20))
        val original = wire.getString(AUTOMATIC_NOTE_FIELD)
        wire.put(AUTOMATIC_NOTE_FIELD,(if (original.startsWith("A")) "B" else "A") + original.drop(1))
        assertNull(restored.open(wire,11))
        notes.close()
        assertTrue(runCatching { notes.save() }.isFailure)
        assertTrue(runCatching { notes.seal(body,10,20) }.isFailure)
        assertNull(notes.open(timed,11))
        restored.close()
    }

    @Test fun rosterRecoveryReplaysOnlyIncomingUnexpiredAnchoredPrivateDataAndDetachesIt() {
        val cache = JSONObject()
        fun row(key: String, time: Long = 10): JSONObject {
            val item = JSONObject().put("at",time).put("expires",20L).put("event","\$$key")
                .put("own",false).put("device",false)
                .put("content",JSONObject().put(PRIVATE_ROSTER_FIELD,JSONObject().put("test",key)))
            cache.put(key,item)
            return item
        }
        row("second")
        row("first",9)
        row("expired").put("expires",11L)
        row("outgoing").put("own",true)
        row("device").put("device",true)
        row("transaction").put("event","local")
        row("unanchored").remove("event")
        row("incomplete").remove("at")
        row("chat").put("content",JSONObject().put("body","message"))
        val result = incomingRosterReceipts(cache,11L)
        assertEquals(listOf("\$first","\$second"),result.map { it.id })
        result.first().content.getJSONObject(PRIVATE_ROSTER_FIELD).remove("test")
        assertEquals("first",incomingRosterReceipts(cache,11L).first().content.getJSONObject(PRIVATE_ROSTER_FIELD).getString("test"))
        assertTrue(incomingRosterReceipts(cache,20L).isEmpty())
        assertTrue(incomingRosterReceipts(cache,0L).isEmpty())
    }
}
