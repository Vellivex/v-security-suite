package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessengerRestoredTimelineTest {
    @get:Rule val folder = TemporaryFolder()
    private val owner = "@me:chat.example"
    private val peer = "@friend:chat.example"
    private val room = MessengerRoom("!abc:chat.example", "Changed title", peer, MessengerMembership.Joined, true, true)
    private val policy = MessengerSafetyPolicy()
    private val old = HistoryLine(room.id, "Previous title", "\$a", peer, 10, "First ||hidden text||")
    private val file = HistoryLine(room.id, "Previous title", "\$b", owner, 30, "Image",
        MessengerAttachment(MessengerAttachmentKind.Image, "sample.png", "image/png", 3))
    private val foreign = HistoryLine("!else:chat.example", "Changed title", "\$c", peer, 20, "Other room")
    private val stranger = HistoryLine(room.id, "Changed title", "\$d", "@else:chat.example", 20, "Other user")
    private val index = HistoryIndex(listOf(file, foreign, old, stranger), HistoryCount(4, 1, 0), owner, "store")
    private fun rows(r: MessengerRoom = room, p: MessengerSafetyPolicy = policy) = index.chatRows(owner, "store", r, p)

    @Test fun encryptedRoundTripKeepsRandomAccessAndMatchesOnlyTheCurrentAccountAndSession() {
        val saved = folder.newFile()
        val code = newHistoryCode()
        val bytes = byteArrayOf(1, 2, 3)
        HistoryWriter(saved.outputStream(), owner, code).use {
            for (row in index.rows) it.append(row, if (row === file) bytes else null)
            it.finish(0)
        }
        val restored = readHistoryIndex(saved, owner, code)
        val store = saved.parentFile!!.name
        val eligible = restored.chatRows(owner, store, room, policy)
        assertEquals(listOf(old.id, file.id), eligible.map { it.id })
        assertArrayEquals(bytes, readHistoryAttachment(saved, owner, code, eligible.last()))
        assertTrue(restored.chatRows(peer, store, room, policy).isEmpty())
        assertTrue(restored.chatRows(owner, "other", room, policy).isEmpty())
        assertTrue(restored.chatRows(owner, null, room, policy).isEmpty())
        assertTrue(restored.chatRows(owner, store, room.copy(id = "!namesake:chat.example"), policy).isEmpty())
    }

    @Test fun filteringRevokesOnVerificationBlockClearHideOrTimerChange() {
        assertTrue(rows(room.copy(encrypted = false)).isEmpty())
        assertTrue(rows(room.copy(peerVerified = false)).isEmpty())
        assertTrue(rows(room.copy(contactKeyChanged = true)).isEmpty())
        assertTrue(rows(room.copy(membership = MessengerMembership.Invited)).isEmpty())
        assertTrue(rows(room.copy(peerId = null)).isEmpty())
        assertTrue(rows(p = policy.phoneBlock(peer, false, true)).isEmpty())
        assertTrue(rows(p = policy.phoneBlock(room.id, true, true)).isEmpty())
        assertEquals(listOf(old), rows(p = policy.hide(room.id, file.id)))
        assertEquals(listOf(file), rows(p = policy.clear(room.id, old.time)))
        val timers = IncomingTimers().change(room.id, ChatExpiry.Day, 1)
        assertEquals(listOf(file), rows(p = policy.copy(incomingTimers = timers)))
        assertEquals(listOf(file), rows(room.copy(peerId = null, selfNotes = true)))
    }

    @Test fun groupRequiresVerifiedJoinedSenderAndJoinedOwner() {
        val me = MessengerGroupMember(owner, MessengerMembership.Joined, true)
        val contact = me.copy(userId = peer)
        val group = room.copy(isGroup = true, peerId = null, canReadHistory = true, members = listOf(me, contact))
        assertEquals(listOf(old, file), rows(group))
        assertTrue(rows(group.copy(canReadHistory = false)).isEmpty())
        assertTrue(rows(group.copy(members = listOf(contact))).isEmpty())
        assertTrue(rows(group.copy(members = listOf(me, contact.copy(verified = false)))).isEmpty())
        assertEquals(listOf(file), rows(group.copy(members = listOf(me, contact.copy(membership = MessengerMembership.Invited)))))
    }

    @Test fun liveCopiesWinAndObservedDeletesDoNotResurface() {
        val message = MessengerMessage(old.id, peer, "Current edit", 10, false, MessengerDelivery.Received)
        val timeline = chatTimeline(listOf(message), rows())
        assertEquals(2, timeline.size)
        assertSame(message, (timeline.first() as ChatTimelineItem.Live).message)
        assertSame(file, (timeline.last() as ChatTimelineItem.Restored).line)
        assertEquals(listOf(timeline.last().id), chatTimeline(emptyList(), rows(), setOf(old.id)).map { it.id })
        assertEquals(1, searchChatTimeline(timeline, owner, "current", ChatSearchFilter.All).size)
        assertTrue(searchChatTimeline(timeline, owner, "first", ChatSearchFilter.All).isEmpty())
    }

    @Test fun mergedSearchOrdersAndConcealsPrivateContent() {
        val current = MessengerMessage("\$live", peer, "Current", 20, false, MessengerDelivery.Received)
        val timeline = chatTimeline(listOf(current), rows())
        assertEquals(listOf(10L, 20L, 30L), timeline.map { it.timestampMillis })
        fun search(text: String, filter: ChatSearchFilter = ChatSearchFilter.All) =
            searchChatTimeline(timeline, owner, text, filter).map { it.timestampMillis }
        assertEquals(listOf(20L, 10L), search("FRIEND", ChatSearchFilter.Received))
        assertEquals(listOf(30L), search("Sample", ChatSearchFilter.Media))
        assertEquals(listOf(30L), search("", ChatSearchFilter.Sent))
        assertEquals(listOf(10L), search("first"))
        assertTrue(search("hidden").isEmpty())
        assertTrue(search("other room").isEmpty())
        assertTrue(search("", ChatSearchFilter.Pinned).isEmpty())
    }

    @Test fun browserAndLocalCombinationUseTheChatSenderAndRoomRules() {
        val verified = checkNotNull(RestoredRoomAccess.verified(owner, room, policy))
        assertTrue(verified.allows(file))
        assertTrue(verified.allows(old))
        assertFalse(verified.allows(foreign))
        assertFalse(verified.allows(stranger))
        assertNull(RestoredRoomAccess.verified(owner, room.copy(contactKeyChanged = true), policy))
        assertNull(RestoredRoomAccess.verified(owner, room, policy.phoneBlock(peer, false, true)))
        assertFalse(checkNotNull(RestoredRoomAccess.verified(owner, room, policy.hide(room.id, old.id))).allows(old))
        val me = MessengerGroupMember(owner, MessengerMembership.Joined, true)
        val invited = MessengerGroupMember(peer, MessengerMembership.Invited, true)
        val group = room.copy(isGroup = true, peerId = null, canReadHistory = true, members = listOf(me, invited))
        val membership = checkNotNull(RestoredRoomAccess.verified(owner, group, policy))
        assertFalse(membership.allows(old))
        assertTrue(membership.allows(file))
    }

    @Test fun importedGroupHistoryHonoursEachMembersLocalTimersAndLeavesOwnCopiesAlone() {
        val group = room.copy(isGroup = true, peerId = null, canReadHistory = true,
            members = listOf(owner, peer, stranger.sender).map {
                MessengerGroupMember(it, MessengerMembership.Joined, true)
            })
        val rules = IncomingTimers().change(group.id, null, 15L, afterReading = ChatExpiry.Hour)
            .changeMedia(group.id, ChatExpiry.Day, 1L)
        val local = policy.copy(incomingTimers = rules)
        val access = requireNotNull(RestoredRoomAccess.verified(owner, group, local))
        assertEquals(listOf(old, file), rows(group, local))
        assertFalse(access.allows(peer, file.id, file.time, media = true))
        assertFalse(access.allows(stranger.sender, file.id, file.time, media = true))
        assertTrue(access.allows(owner, stranger.id, stranger.time, media = false))
        assertNull(RestoredRoomAccess.verified(owner, group, local, peer))
        assertNull(RestoredRoomAccess.verified(owner, group, local.phoneBlock(group.id, true, true)))
    }
}
