// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import com.google.crypto.tink.subtle.AesGcmJce
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessengerAutomaticHistoryTest {
    @get:Rule val files = TemporaryFolder()
    private val cipher = AesGcmJce(ByteArray(32).also(SecureRandom()::nextBytes))
    private val room = "!chat:test"
    private val account = "local-store"
    private val body get() = JSONObject().put("msgtype","m.text").put("body","encrypted local history")
    private fun event(id: String = "one", at: Long = 100L, own: Boolean = false, data: String = "message",
        toDevice: Boolean = false, tag: String = "tag") = AutomaticEvent(
            AutomaticPacket("data","@alice:test","@bob:test",protectedDigest(tag),protectedDigest(data)),
            "$" + id,at,Long.MAX_VALUE,own,toDevice)

    // Use the same authenticated paths on a disposable filesystem. The device
    // suite separately exercises the real account and Android Keystore.
    private fun open(id: String = room, store: String = account, writable: Boolean = true): AutomaticHistoryReceipts {
        fun path(name: String) = File(files.root,"$name-v1.gcm")
        return AutomaticHistoryReceipts(files.root,store,id,
            load = { name ->
                path(name).takeIf { it.exists() }?.let {
                    JSONObject(cipher.decrypt(it.readBytes(),name.encodeToByteArray()).decodeToString())
                }
            },
            write = { name, bytes ->
                check(writable)
                val target = path(name)
                target.parentFile!!.mkdirs()
                target.writeBytes(cipher.encrypt(bytes,name.encodeToByteArray()))
            },
            delete = { name -> path(name).delete() })
    }

    @Test fun exactAuthenticatedReceiptIsBoundToOriginalRoomPeerTimeAndPacket() {
        val history = open()
        val message = event()
        assertFalse(history.save(message,body,Long.MAX_VALUE))
        message.authenticated(room,body,Long.MAX_VALUE)
        assertFalse(open(writable = false).save(message,body,Long.MAX_VALUE))
        assertFalse(history.save(message,body.put("body","changed"),Long.MAX_VALUE))
        assertFalse(open("!other:test").save(message,body,Long.MAX_VALUE))
        assertTrue(history.save(message,body,Long.MAX_VALUE))
        assertTrue(history.save(message,body,Long.MAX_VALUE))
        val file = files.root.walk().single { it.isFile }
        assertFalse(file.name.contains("one"))
        assertFalse(file.readBytes().decodeToString().contains("encrypted local history"))
        assertEquals("encrypted local history",open().read(event(),200L)?.getString("body"))
        for (bad in listOf(event("copy"),event(at = 101L),event(own = true),event(data = "different"),
            event(toDevice = true),event(tag = "another device"))) assertNull(history.read(bad,200L))
        assertNull(open("!other:test").read(message,200L))
        assertNull(open(store = "another account").read(message,200L))
        val bytes = file.readBytes()
        bytes[0] = (bytes[0].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertNull(history.read(message,200L))
        assertFalse(history.save(message,body,Long.MAX_VALUE))
    }

    @Test fun ownLabelContinuityIsLocalToThisJoinAndSurvivesRestart() {
        val join = "$" + "joined"
        val a = "$" + "change1"
        val b = "$" + "change2"
        open().ownLabelChanged(join,a)
        open().ownLabelChanged(a,b)
        assertEquals(setOf(join,a),open().previousLabels(b))
        assertTrue(open().previousLabels("$" + "rejoined").isEmpty())
        assertTrue(open("!other:test").previousLabels(b).isEmpty())
        assertTrue(open(store = "different").previousLabels(b).isEmpty())
        open().leftRoom()
        assertTrue(open().previousLabels(b).isEmpty())
    }

    @Test fun excludesFiniteLifetimesViewOnceCallsCommandsAndUnverifiedGroupWraps() {
        val history = open()
        val key = JSONObject().put("com.vellivex.automatic.group-key.v1",
            JSONObject().put("digest",protectedDigest("bundle")).put("key",protectedDigest("key")))
        val message = event()
        message.authenticated(room,body,20_000)
        assertFalse(history.save(message,body,Long.MAX_VALUE))
        message.authenticated(room,body,Long.MAX_VALUE)
        assertFalse(history.save(message,body,20_000))
        val device = event(toDevice = true)
        device.authenticated(room,body,Long.MAX_VALUE)
        assertFalse(history.save(device,body,Long.MAX_VALUE))
        for (field in listOf(EXPIRY_FIELD,VIEW_ONCE_FIELD,"com.vellivex.call","com.vellivex.group_call",
            "com.vellivex.delivery.v1","com.vellivex.hide.v1","unknown.feature")) {
            val suppressed = body.put(field,JSONObject())
            message.authenticated(room,suppressed,Long.MAX_VALUE)
            assertFalse(history.save(message,suppressed,Long.MAX_VALUE))
            message.authenticated(room,key,Long.MAX_VALUE)
            assertFalse(history.save(message,key,Long.MAX_VALUE,suppressed))
        }
        assertFalse(history.save(message,key,Long.MAX_VALUE))
        assertTrue(history.save(message,key,Long.MAX_VALUE,body))
        assertEquals(key.toString(),open().read(event(),300L)?.toString())
    }

    @Test fun singleDeletionAndCutoffPreserveNewerEventsAndOtherRooms() {
        val first = open()
        val second = open("!second:test")
        val old = event()
        val later = event("later",200)
        for (message in listOf(old,later)) {
            message.authenticated(room,body,Long.MAX_VALUE)
            assertTrue(first.save(message,body,Long.MAX_VALUE))
        }
        val elsewhere = event()
        elsewhere.authenticated("!second:test",body,Long.MAX_VALUE)
        assertTrue(second.save(elsewhere,body,Long.MAX_VALUE))
        first.clear(100)
        assertNull(first.read(old,300L))
        assertNotNull(first.read(later,300L))
        first.remove(later.id)
        assertNull(first.read(later,300L))
        assertNotNull(second.read(elsewhere,300L))
        second.clear()
        assertTrue(files.root.walk().none { it.isFile })
    }

    @Test fun perAccountCapacityIsBoundedEvenForOneBusyBucket() {
        val history = open()
        val prefix = protectedDigest(account + "\n" + room).replace('/','_').replace('+','-').removeSuffix("=") + "."
        val ids = (0..100_000).asSequence().map { "event-$it" }.filter {
            Base64.getDecoder().decode(protectedDigest(prefix + "$" + it)).first() == 0.toByte()
        }.take(85).toList()
        assertEquals(85,ids.size)
        for ((index,id) in ids.withIndex()) {
            val message = event(id)
            val data = if (index < 65) body else body.put("body","x".repeat(23_000))
            message.authenticated(room,data,Long.MAX_VALUE)
            assertTrue(history.save(message,data,Long.MAX_VALUE))
            if (index == 64) assertEquals(64,files.root.walk().count { it.isFile })
        }
        assertTrue(files.root.walk().filter { it.isFile }.sumOf(File::length) <= 256 * 1024)
        assertNotNull(history.read(event(ids.last()),300L))
    }
}
