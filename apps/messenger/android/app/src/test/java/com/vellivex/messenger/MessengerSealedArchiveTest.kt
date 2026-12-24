// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerSealedArchiveTest {
    private val owner = "@owner:local.test"
    private val other = "@friend:local.test"
    private val joined = MessengerMembership.Joined
    private val room = MessengerRoom("!room:local.test","Chat",other,joined,true,true,
        contactKeyRevision = ContactKeyRevision("first"))
    private val normal = MessengerSafetyPolicy()
    private val disk = mutableMapOf<String,ByteArray>()
    private var writes = 0
    private var reads = 0
    private var failed = false
    private var lastBytes: ByteArray? = null

    private fun archive(store: String = "account", roomId: String = room.id, namespace: String? = null) =
        SealedArchive(store,roomId,namespace = namespace,load = { key ->
            reads++
            disk[key]?.let { JSONArray(it.decodeToString()) }
        }, write = { key, bytes ->
            lastBytes = bytes
            if (!failed) { writes++; disk[key] = bytes.copyOf() }
            !failed
        }, delete = { disk.remove(it) })

    private fun text(body: String) = JSONObject().put("msgtype","m.text").put("body",body)
    private fun row(i: Int, content: JSONObject = text("message $i"), own: Boolean = false,
        expires: Long = Long.MAX_VALUE, peer: String = other, roster: String = "") =
        SealedRow(sealedEventId(room.id,if (own) owner else peer,"event-$i"),peer,content,own,
            1_000L + i,expires,"verified",roster)
    private fun reopen(info: MessengerRoom = room, policy: MessengerSafetyPolicy = normal) =
        archive().update(info,owner,policy,emptyList())

    @Test fun mailboxEvictionRestartPendingAndMutableJsonAreIndependent() {
        val recent = (1..320).map { row(it,own = it % 2 == 0) }
        val history = archive()
        assertEquals(319,history.update(room,owner,normal,recent,setOf(recent.last().id)).size)
        assertEquals(1,writes)
        assertTrue(lastBytes!!.all { it == 0.toByte() })
        assertEquals(1,reads)
        val merged = history.merged(room,owner,normal,recent.takeLast(3),setOf(recent.last().id))
        assertEquals(319,merged.size)
        assertEquals(1,reads)
        assertSame(recent[318],merged.last())
        merged.first().content.put("body","tampered")
        recent.first().content.put("body","different")
        assertEquals("message 1",history.merged(room,owner,normal,emptyList()).first().content.get("body"))
        history.update(room,owner,normal,recent.drop(1).dropLast(1))
        assertEquals(1,writes)
        val restored = reopen()
        assertEquals(recent.dropLast(1).map { it.id },restored.map { it.id })
        assertEquals("message 1",restored.first().content.get("body"))
        assertTrue(disk.keys.single().contains("sealed-history"))
        assertFalse(disk.keys.single().contains("room"))
        assertFalse(history.toString().contains(owner))
    }

    @Test fun missingRevisionDifferentIdentityAccountAndRoomNeverExposeOrReplaceHistory() {
        archive().update(room,owner,normal,listOf(row(1)))
        val old = disk.values.single().copyOf()
        for (changed in listOf(room.copy(peerVerified=false),room.copy(contactKeyRevision=null),
            room.copy(contactKeyChanged=true),room.copy(sharedTimerUnavailable=true),
            room.copy(earlierTimersUnavailable=true),room.copy(membership=MessengerMembership.Invited),
            room.copy(sharedTextMillis=1_000L))) {
            assertTrue(reopen(changed).isEmpty())
            archive().update(changed,owner,normal,listOf(row(2)))
            assertArrayEquals(old,disk.values.single())
        }
        assertTrue(archive().update(room,"@other:local.test",normal,emptyList()).isEmpty())
        assertTrue(archive("other").update(room,owner,normal,emptyList()).isEmpty())
        val otherRoom = room.copy(id="!different:local.test")
        assertTrue(archive(roomId=otherRoom.id).update(otherRoom,owner,normal,emptyList()).isEmpty())
        val rotated = room.copy(contactKeyRevision=ContactKeyRevision("new"))
        assertTrue(reopen(rotated).isEmpty())
        archive().update(rotated,owner,normal,listOf(row(2)))
        assertEquals(row(2).id,reopen(rotated).single().id)
        assertEquals(row(1).id,reopen().single().id)
        archive().prune(normal.clear(room.id,row(2).at))
        assertTrue(disk.isEmpty())
    }

    @Test fun groupRosterAndEveryMembersKeyAreRequired() {
        val a = MessengerGroupMember(owner,joined,true,"\$a")
        val b = MessengerGroupMember(other,joined,true,"\$b",contactRevision=ContactKeyRevision("first"))
        val c = MessengerGroupMember("@third:local.test",joined,true,"\$c",contactRevision=ContactKeyRevision("next"))
        val group = room.copy(peerId=null,contactKeyRevision=null,isGroup=true,canReadHistory=true,members=listOf(a,b,c))
        val roster = sealedGroupBinding(group,owner)
        val body = text("hello $other").addGroupMentions(group,"hello $other")
        archive().update(group,owner,normal,listOf(row(1,body,roster=roster),row(2),row(3,roster="different")))
        assertEquals(row(1).id,reopen(group.copy(members=listOf(b,c,a))).single().id)
        assertTrue(reopen(group.copy(members=listOf(a,b,c.copy(membershipEvent="\$rejoined")))).isEmpty())
        assertTrue(reopen(group.copy(members=listOf(a,b,c.copy(contactRevision=ContactKeyRevision("new"))))).isEmpty())
        assertTrue(reopen(group.copy(members=listOf(a,b,c.copy(contactRevision=null)))).isEmpty())
        assertTrue(reopen(group,normal.phoneBlock(c.userId,false,true)).isEmpty())
        assertEquals(1,reopen(group).size)
    }

    @Test fun neverStoresUnknownPrivateThreadedTimedOrOneTimeContent() {
        val file = MatrixMediaUpload.seal(ByteArray(96)).fileAt("mxc://local.test/synthetic")
        val meta = attachmentMetadata("sample","image/jpeg",96L,false,null)
        val values = listOf(
            row(1,text("unknown").put("future-control",true)),
            row(2,text("fallback").put(PRIVATE_ROSTER_FIELD,JSONObject())),
            row(3,text("fallback").put(PRIVATE_THREAD_FIELD,JSONObject())),
            row(4,text("reply").put("m.relates_to",JSONObject().put("m.in_reply_to",JSONObject().put("event_id",row(1).id)))),
            row(5,timedTextContent("timed",ChatExpiry.Hour)),
            row(6,expires = 60_000L),
            row(7,viewOnceContent(meta,file,"A".repeat(43))),
            row(8,timedMediaContent(meta,"timed",file,ChatExpiry.Hour,"local.test")),
            row(9,text("receipt").put(DEVICE_DELIVERY_FIELD,JSONObject())),
            row(10,text("text").put(VIEW_ONCE_FIELD,JSONObject())),
            row(11,mediaContent(meta,"plain",file)),row(12))
        archive().update(room,owner,normal.hide(room.id,row(1).id),values)
        assertEquals(listOf(row(11).id,row(12).id),reopen().map { it.id })
        val mediaTimer = normal.copy(incomingTimers = IncomingTimers().changeMedia(room.id,ChatExpiry.Hour,1L))
        archive().prune(mediaTimer)
        assertEquals(row(12).id,reopen().single().id)
        assertFalse(disk.values.single().decodeToString().contains("synthetic"))
    }

    @Test fun hiddenClearedBlockedAndTimerRulesApplyColdAndWarm() {
        val values = (1..6).map { row(it,own = it == 6) }
        val history = archive()
        history.update(room,owner,normal,values)
        val restrictions = normal.clear(room.id,values[1].at).hide(room.id,values[2].id).copy(
            incomingTimers = IncomingTimers().change(room.id,null,values[4].at,afterReading=ChatExpiry.Hour))
        val expected = listOf(values[3].id,values[5].id)
        assertEquals(expected,history.merged(room,owner,restrictions,emptyList()).map { it.id })
        assertTrue(history.merged(room,owner,normal.phoneBlock(other,false,true),emptyList()).isEmpty())
        archive().prune(restrictions)
        assertEquals(expected,reopen().map { it.id })
        val shared = restrictions.copy(sharedTimers=mapOf(room.id to SharedTextTimer("\$rule",1L,ChatExpiry.Hour)))
        archive().prune(shared)
        assertTrue(disk.isEmpty())
        val active = room.copy(sharedTextMillis=ChatExpiry.Hour.millis)
        archive().update(active,owner,shared,values)
        assertTrue(disk.isEmpty())
        history.clear()
        assertTrue(history.merged(room,owner,normal,emptyList()).isEmpty())
    }

    @Test fun retractionOfEvictedOriginalRequiresTheSameSenderAndHonoursTheWindow() {
        val original = row(1)
        archive().update(room,owner,normal,listOf(original))
        val late = row(MESSAGE_RETRACTION_MILLIS.toInt()+1,sealedRemoval(original.id))
        for (bad in listOf(late,row(2,sealedRemoval(original.id),own=true),row(3,sealedRemoval(original.id).put("extra",true)))) {
            val union = archive().update(room,owner,normal,listOf(bad))
            assertTrue(sealedRemovals(union).isEmpty())
            assertEquals(original.id,reopen().single().id)
        }
        val control = row(4,sealedRemoval(original.id))
        val union = archive().update(room,owner,normal,listOf(control))
        assertEquals(setOf(original.id),sealedRemovals(union))
        assertTrue(disk.isEmpty())
        assertTrue(reopen().isEmpty())
    }

    @Test fun cannotRestoreOverwrittenTextAfterEditLeavesRecentCache() {
        val original = row(1)
        val payload = text("* updated").put("m.new_content",text("updated")).put("m.relates_to",
            JSONObject().put("rel_type","m.replace").put("event_id",original.id))
        archive().update(room,owner,normal,listOf(original))
        archive().update(room,owner,normal,listOf(row(2,payload,own=true)))
        assertEquals(original.id,reopen().single().id)
        archive().update(room,owner,normal,listOf(row(2,payload)))
        assertTrue(disk.isEmpty())
    }

    @Test fun quotaCorruptRecordAndFailedGrowthDoNotReplaceExistingHistory() {
        val history = archive()
        history.update(room,owner,normal,listOf(row(1)))
        failed = true
        history.update(room,owner,normal,listOf(row(2)))
        assertEquals(row(1).id,reopen().single().id)
        assertTrue(lastBytes!!.all { it == 0.toByte() })
        failed = false
        disk[disk.keys.single()] = byteArrayOf(1,2,3)
        assertEquals(row(3).id,archive().update(room,owner,normal,listOf(row(3))).single().id)
        assertArrayEquals(byteArrayOf(1,2,3),disk.values.single())
        archive().prune(normal.hide(room.id,row(1).id))
        assertTrue(disk.isEmpty())
        val tmp = Files.createTempDirectory("archive-test").toFile()
        try {
            val old = File(tmp,"existing")
            RandomAccessFile(old,"rw").use { it.setLength(64L * 1024 * 1024) }
            assertFalse(sealedArchiveFits(File(tmp,"new"),256))
            assertTrue(sealedArchiveFits(old,256))
            assertFalse(sealedArchiveFits(File(tmp,"new"),1_048_576))
        } finally { tmp.deleteRecursively() }
    }

    @Test fun dropsOldestByTimeAtEitherRoomBound() {
        archive().update(room,owner,normal,(1..2100).map { row(it) }.reversed())
        val byCount = reopen()
        assertEquals(2048,byCount.size)
        assertEquals(row(53).id,byCount.first().id)
        archive().clear()
        archive().update(room,owner,normal,(1..300).map { row(it,text("é".repeat(2_000))) })
        val bySize = reopen()
        assertTrue(disk.values.single().size <= 896 * 1024)
        assertTrue(bySize.size in 1..299)
        assertEquals(row(300).id,bySize.last().id)
    }

    @Test fun anotherSessionHandleCannotReviveDeletedRowsOrKeepACopyAfterSignOut() {
        val first = archive(namespace="qa")
        val second = archive(namespace="qa")
        first.update(room,owner,normal,listOf(row(1),row(2)))
        second.prune(normal.hide(room.id,row(1).id))
        assertTrue(first.merged(room,owner,normal,emptyList()).isEmpty())
        assertEquals(row(2).id,first.update(room,owner,normal,emptyList()).single().id)
        SealedArchive.revoke("qa")
        disk.clear()
        assertTrue(first.merged(room,owner,normal,emptyList()).isEmpty())
        assertTrue(second.merged(room,owner,normal,emptyList()).isEmpty())
        first.update(room,owner,normal,listOf(row(3)))
        assertTrue(disk.isEmpty())
    }
}
