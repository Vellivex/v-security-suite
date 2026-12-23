package com.vellivex.messenger

import java.util.concurrent.CancellationException
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessengerRestoredChatScopeTest {
    @get:Rule val temp = TemporaryFolder()
    private val me = "@me:example.test"
    private val peer = "@friend:example.test"
    private val one = MessengerRoom("!first:example.test", "Chat", peer, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("first key"))
    private val two = one.copy(id = "!second:example.test")
    private val active = MessengerState(me, connection = MessengerConnection.Synced,
        recovery = MessengerRecovery.Ready, rooms = listOf(one, two), selectedRoomId = one.id)
    private val policy = MessengerSafetyPolicy(accountBlocks = AccountBlocks(emptySet(), emptySet()))
    private fun line(n: Int, room: MessengerRoom = one) =
        HistoryLine(room.id, "Old title", "\$event$n", peer, n.toLong(), "Local copy $n")
    private fun index(vararg rows: HistoryLine) = HistoryIndex(rows.toList(), HistoryCount(rows.size,
        rows.count { it.attachment != null }, 0), me, "store")
    private fun consent(state: MessengerState = active) =
        RestoredChatScope.active(state, "store", policy, true)
    private fun live(n: Int, time: Long = n.toLong()) =
        MessengerMessage("\$event$n", peer, "Current $n", time, false, MessengerDelivery.Received)

    @Test fun explicitUnlockProjectsOnlyTheActiveVerifiedRoomAndKeepsAttachmentProof() {
        val file = temp.newFile()
        val key = newHistoryCode()
        val data = byteArrayOf(4, 3, 2, 1)
        val attachment = HistoryLine(one.id, "Old name", "\$file", peer, 3, "Report",
            MessengerAttachment(MessengerAttachmentKind.File, "report.txt", "text/plain", data.size.toLong()))
        HistoryWriter(file.outputStream(), me, key).use {
            it.append(line(2, two), null)
            it.append(attachment, data)
            it.append(line(2), null)
            it.finish(0)
        }
        val opened = readHistoryIndex(file, me, key)
        val grant = checkNotNull(RestoredChatScope.active(active, opened.storeId, policy, true))
        val projected = checkNotNull(grant.project(opened, policy))
        assertEquals(one.id, grant.onlyRoom)
        assertFalse(grant.includes(two.id))
        assertEquals(2, projected.counts.messages)
        assertEquals(1, projected.counts.attachments)
        val rows = projected.chatRows(me, opened.storeId, one, policy)
        assertEquals(listOf(2L, 3L), rows.map { it.time })
        assertTrue(projected.chatRows(me, opened.storeId, two, policy).isEmpty())
        assertSame(opened.rows[1], rows.last())
        assertArrayEquals(data, readHistoryAttachment(file, me, key, rows.last()))
        val target = checkNotNull(RestoredChatTarget.from(projected, rows.last(), active, opened.storeId, policy, true))
        val combined = RestoredTimelineRows(rows).merge(listOf(live(1)))
        assertEquals(2, target.match(projected, combined))
        assertEquals(-1, target.match(opened, combined))
        assertFalse(grant.toString().contains(peer))
        assertFalse(grant.toString().contains(one.id))
    }

    @Test fun consentCannotFollowAChatSwitchRecoveryOrChangedContact() {
        val grant = checkNotNull(consent())
        fun valid(state: MessengerState = active, rules: MessengerSafetyPolicy? = policy,
            store: String? = "store", ready: Boolean = true) = grant.current(state, store, rules, ready)
        assertTrue(valid(active.copy(rooms = listOf(one.copy(title = "New title", unread = true)))))
        assertFalse(valid(active.copy(selectedRoomId = two.id)))
        assertFalse(valid(active.copy(selectedRoomId = null)))
        assertFalse(valid(active.copy(userId = peer)))
        assertFalse(valid(active.copy(connection = MessengerConnection.SignedOut)))
        assertFalse(valid(active.copy(recovery = MessengerRecovery.Checking)))
        assertFalse(valid(active.copy(rooms = listOf(one, one))))
        assertFalse(valid(store = null))
        assertFalse(valid(store = "new store"))
        assertFalse(valid(ready = false))
        assertFalse(valid(rules = null))
        assertFalse(valid(rules = policy.phoneBlock(peer, false, true)))
        assertFalse(valid(rules = policy.phoneBlock(one.id, true, true)))
        assertNull(consent(active.copy(selectedRoomId = null)))
        assertNull(consent(active.copy(rooms = listOf(one, one))))
        for (changed in listOf(one.copy(encrypted = false), one.copy(peerVerified = false),
            one.copy(membership = MessengerMembership.Invited), one.copy(contactComparison = ContactComparison.Changed),
            one.copy(contactKeyRevision = null), one.copy(contactKeyChanged = true))) {
            val state = active.copy(rooms = listOf(changed))
            assertNull(consent(state))
            assertFalse(valid(state))
        }
        for (changed in listOf(one.copy(peerId = "@new:example.test"),
            one.copy(contactKeyRevision = ContactKeyRevision("replacement")), one.copy(contactComparison = ContactComparison.Same)))
            assertFalse(valid(active.copy(rooms = listOf(changed))))
        for (person in listOf(me, peer)) assertFalse(valid(active.copy(
            verification = MessengerVerification(person, MessengerVerificationStage.Compare))))
        assertNull(grant.project(HistoryIndex(listOf(line(1)), HistoryCount(1, 0, 0), me, "wrong"), policy))
        assertNull(grant.project(HistoryIndex(listOf(line(1)), HistoryCount(1, 0, 0), peer, "store"), policy))
    }

    @Test fun globalOptInExcludesNewlyVerifiedPeersAndRevokesOnRosterChanges() {
        val roster = listOf(me, peer).map { MessengerGroupMember(it, MessengerMembership.Joined, true, "\$joined") }
        val group = one.copy(isGroup = true, members = roster, peerId = null, canReadHistory = true)
        val initial = active.copy(rooms = listOf(group, two.copy(peerVerified = false)), selectedRoomId = null)
        val grant = checkNotNull(RestoredChatScope.verifiedChats(initial, "store", policy, true))
        assertNull(grant.onlyRoom)
        assertTrue(grant.current(active.copy(rooms = listOf(group, two)), "store", policy, true))
        assertFalse(grant.includes(two.id))
        assertEquals(listOf(one.id), grant.project(index(line(1), line(2, two)), policy)?.rows?.map { it.room })
        for (changed in listOf(group.copy(canReadHistory = false), group.copy(members = roster.reversed()),
            group.copy(members = roster.map { it.copy(membershipEvent = "\$rejoined") }),
            group.copy(members = roster.map { it.copy(verified = false) })))
            assertFalse(grant.current(initial.copy(rooms = listOf(changed)), "store", policy, true))
    }

    @Test fun incomingCapsViewOnceClearAndHideStayInForceForSingleRoomAndGlobal() {
        val media = MessengerAttachment(MessengerAttachmentKind.File, "report.txt", "text/plain", 1)
        val attachment = HistoryLine(one.id, "Title", "\$file", peer, 10, "file", media)
        val once = HistoryLine(one.id, "Title", "\$once", peer, 9, "once", media.copy(viewOnce = true))
        val foreign = HistoryLine(one.id, "Title", "\$foreign", "@else:example.test", 12, "stranger")
        val file = index(line(1), line(2), line(3), attachment, once, foreign)
        val restrictions = policy.clear(one.id, 1).hide(one.id, line(2).id)
        val noMedia = restrictions.copy(incomingTimers = IncomingTimers().changeMedia(one.id, ChatExpiry.Hour, 1))
        val noText = restrictions.copy(incomingTimers = IncomingTimers().change(one.id, ChatExpiry.Hour, 1))
        val timed = restrictions.copy(incomingTimers = noMedia.incomingTimers.change(one.id, ChatExpiry.Hour, 1))
        for (scope in listOf(checkNotNull(consent()),
            checkNotNull(RestoredChatScope.verifiedChats(active, "store", policy, true)))) {
            assertEquals(listOf(3L, 10L), scope.project(file, restrictions)?.rows?.map { it.time })
            assertEquals(listOf(3L), scope.project(file, noMedia)?.rows?.map { it.time })
            assertEquals(listOf(10L), scope.project(file, noText)?.rows?.map { it.time })
            assertNull(scope.project(file, timed))
            assertNull(scope.project(index(once, foreign), policy))
        }
    }

    @Test fun indexedMergeMatchesStableInterleavingAcrossReordersEditsAndRemovedPages() {
        val random = Random(15)
        repeat(150) {
            val rows = (1..70).map { n -> line(n) }.filter { random.nextBoolean() }
            val current = (1..80).shuffled(random).take(random.nextInt(35)).map { n ->
                live(n, random.nextLong(0, 80)) }
            val seen = rows.filter { random.nextInt(5) == 1 }.mapTo(hashSetOf()) { it.id }
            val superseded = seen + current.map { it.id }
            val remaining = rows.filterNot { it.id in superseded }.toMutableList()
            val expected = mutableListOf<String>()
            for (message in current) {
                while (remaining.firstOrNull()?.let { it.time <= message.timestampMillis } == true)
                    expected.add("restored:" + remaining.removeAt(0).id)
                expected.add(message.id)
            }
            expected.addAll(remaining.map { "restored:" + it.id })
            val merged = RestoredTimelineRows(rows).merge(current, seen)
            assertEquals(expected, merged.map { it.id })
            for ((position, id) in expected.withIndex()) {
                assertEquals(position, merged.chatPosition(id))
                assertSame(merged[position], merged[position])
            }
            for (excluded in superseded) assertEquals(-1, merged.chatPosition("restored:$excluded"))
            assertEquals(current, merged.filterIsInstance<ChatTimelineItem.Live>().map { it.message })
        }
        val bad = RestoredTimelineRows(listOf(line(2), line(2))).merge(listOf(live(1)))
        assertTrue(bad.single() is ChatTimelineItem.Live)
        val collision = live(3).copy(id = "restored:" + line(1).id)
        assertSame(collision, (RestoredTimelineRows(listOf(line(1))).merge(listOf(collision)).single() as ChatTimelineItem.Live).message)
    }

    @Test fun fullArchiveSupportsDeepSeekLivePrecedenceCancellationAndReadOnlyFocus() {
        val rows = (50_000 downTo 1).map { line(it) }
        val index = HistoryIndex(rows, HistoryCount(rows.size, 0, 0), me, "store")
        val grant = checkNotNull(consent())
        var calls = 0
        assertThrows(CancellationException::class.java) {
            grant.project(index, policy) { if (++calls >= 101) throw CancellationException() }
        }
        assertEquals(101, calls)
        val projected = checkNotNull(grant.project(index, policy))
        val ordered = projected.chatRows(me, "store", one, policy)
        val prepared = RestoredTimelineRows(ordered)
        val edited = live(25_000)
        val merged = prepared.merge(listOf(edited, live(50_001)), setOf(line(2).id, line(3).id))
        assertEquals(49_999, merged.size)
        assertEquals(1L, merged.first().timestampMillis)
        assertEquals(4L, merged[1].timestampMillis)
        assertSame(edited, (merged[24_997] as ChatTimelineItem.Live).message)
        assertEquals(-1, merged.chatPosition("restored:" + edited.id))
        assertEquals(49_997, merged.chatPosition("restored:" + line(50_000).id))
        assertEquals(50_001L, merged.last().timestampMillis)
        val target = checkNotNull(RestoredChatTarget.from(projected, ordered.last(), active, "store", policy, true))
        assertEquals(49_997, target.match(projected, merged))
        val paged = prepared.merge(emptyList(), setOf(edited.id))
        assertEquals(-1, paged.chatPosition("restored:" + edited.id))
        assertEquals(49_999, paged.size)
    }
}
