// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

private const val CLOCK = 1_800_000_000_000L
private const val ANNE = "@anne:test"
private const val BOB = "@bob:test"
private const val ROOM = "!room:test"

private fun newSessions(owner: String = ANNE, peer: String = BOB, room: String = ROOM):
    Pair<AutomaticConversation,AutomaticConversation> {
    val tag = protectedDigest((listOf(owner,peer).sorted() + room).joinToString("\n"))
    fun side(a: String, b:String) = AutomaticConversation.start(ProtectedPair(a,b,room,"dev-$a","dev-$b",tag))
    return side(owner,peer) to side(peer,owner)
}

private fun AutomaticConversation.reopen(): AutomaticConversation {
    val bytes = save()
    return try { AutomaticConversation.open(pair,bytes).also { check(!it.changed) } }
    finally { bytes.fill(0) }
}

private fun AutomaticPacket.event(time: Long = CLOCK, own: Boolean = false, device: Boolean = false,
    id: String = "$" + UUID.randomUUID(), expires: Long = Long.MAX_VALUE) =
    AutomaticEvent(checkNotNull(AutomaticPacket.read(JSONObject(content()))),id,time,expires,own,device)

internal fun pairedAutomaticSessions(owner: String, peer: String, room: String):
    Pair<AutomaticConversation,AutomaticConversation> {
    val (a,b) = newSessions(owner,peer,room)
    val left = checkNotNull(a.next(CLOCK))
    val right = checkNotNull(b.next(CLOCK))
    a.delivered(left)
    b.delivered(right)
    a.ingest(listOf(right.event()),CLOCK)
    b.ingest(listOf(left.event()),CLOCK)
    val (first,second) = if (a.pair.initiator) a to b else b to a
    check(second.next(CLOCK) == null)
    for ((sender,recipient) in listOf(first to second,second to first)) {
        val packet = checkNotNull(sender.next(CLOCK))
        check(packet.kind == if (sender === first) "start" else "ack")
        sender.delivered(packet)
        recipient.ingest(listOf(packet.event()),CLOCK)
    }
    check(a.ready && b.ready && !a.pending && !b.pending && !a.incomplete && !b.incomplete)
    return a.reopen() to b.reopen()
}

class MessengerAutomaticDeviceTest {
    @Test fun privateConferenceProtectsEveryActivePairAndRejectsReplacedSeats() = kotlinx.coroutines.runBlocking<Unit> {
        var tick = CLOCK
        var active = true
        val members = List(100) { "@member" + it + ":test" }
        val scope = privateCallScope("private-id",members.first(),members,3)
        val invite = PrivateCallInvite.create(scope,true,tick)
        val devices = members.take(20).mapIndexed { i,name -> ConferenceDevice(name,"phone-$i") }
        val seats = devices.associate { it.user to "seat-" + it.device }.toMutableMap()
        val seen = mutableSetOf<String>()
        fun roster(me: ConferenceDevice) = ConferenceWidgetRoster(invite.proofId,
            ConferenceAudience("epoch",seats.getValue(me.user),seats.toMap()),devices.toSet())
        val keys = devices.associateWith { me ->
            PrivateConferenceKeys(me,invite,members,directory = { list ->
                list.associate { peer ->
                    seen.add(peer.user)
                    val tag = protectedDigest(listOf(me.user,peer.user).sorted().joinToString("|"))
                    peer.user to ProtectedPair(me.user,peer.user,invite.proofId,me.device,peer.device,tag)
                }
            },current = { active },wall = { tick },elapsed = { tick })
        }
        suspend fun exchange(me: ConferenceDevice) = keys.getValue(me).prepare(roster(me)) { target, setup ->
            assertFalse(setup.toString().contains("media-key-"))
            keys.getValue(target).acceptSetup(me,setup)
            true
        }
        repeat(6) {
            for (me in devices) exchange(me)
            tick += 2_500L
        }
        assertEquals(devices.map { it.user }.toSet(),seen)
        for (me in devices) assertEquals(20,exchange(me).devices.size)
        var directions = 0
        for (me in devices) for (recipient in devices.filter { it != me }) {
            val key = "media-key-" + UUID.randomUUID()
            val body = JSONObject().put("room_id",invite.proofId).put("media_key",key)
            val sent = keys.getValue(me).send(recipient,body) { sealed ->
                assertFalse(sealed.toString().contains(key))
                val opened = keys.getValue(recipient).open(me,sealed)
                assertEquals(key,opened?.getString("media_key"))
                assertNull(keys.getValue(recipient).open(me,sealed))
                true
            }
            assertTrue(sent)
            directions++
        }
        assertEquals(380,directions)
        val first = devices.first()
        val last = devices.last()
        val body = JSONObject().put("room_id",invite.proofId)
        seats[last.user] = "replacement"
        assertFalse(last in exchange(first).devices)
        assertFalse(keys.getValue(first).send(last,body) { error("Old seat obtained a key") })
        active = false
        assertFalse(keys.getValue(first).send(devices[1],body) { error("Departed member retained access") })
        keys.values.forEach { it.close() }
    }

    @Test fun readOnlyGroupSetupAcceptsOnlyAddressedControlsFromTheCurrentMemberDevice() {
        for (reverse in listOf(false,true)) {
            val (a,b) = newSessions()
            val (admin,reader) = if (reverse) b to a else a to b
            assertFalse(reader.hasPeerOffer)
            repeat(4) {
                admin.next(CLOCK)?.let { control ->
                    admin.delivered(control)
                    reader.ingest(listOf(control.event()),CLOCK)
                }
                assertTrue(reader.hasPeerOffer)
                reader.next(CLOCK)?.let { control ->
                    val from = reader.pair.owner
                    val to = admin.pair.owner
                    val wire = control.setupReply(ROOM)
                    val (room,packet) = requireNotNull(readSetupReply(wire,from,to))
                    assertEquals(ROOM,room)
                    assertNull(readSetupReply(wire,to,from))
                    assertNull(readSetupReply(wire,from,"@else:test"))
                    assertNull(readSetupReply(JSONObject(wire).put("message","forbidden").toString(),from,to))
                    assertFalse(admin.acceptSetupReply(packet,from,"different",CLOCK))
                    assertFalse(admin.acceptSetupReply(packet,to,reader.pair.mine,CLOCK))
                    assertTrue(admin.acceptSetupReply(packet,from,reader.pair.mine,CLOCK))
                    reader.delivered(control)
                }
            }
            assertTrue(admin.ready && reader.ready)
            val post = admin.seal(JSONObject().put("body","admin message"),CLOCK,Long.MAX_VALUE)
            admin.delivered(post)
            val event = post.event()
            reader.ingest(listOf(event),CLOCK)
            assertEquals("admin message",reader.clear(event,CLOCK)?.get("body"))
            val forbidden = reader.seal(JSONObject().put("body","not setup"),CLOCK,Long.MAX_VALUE)
            assertTrue(runCatching { forbidden.setupReply(ROOM) }.isFailure)
            assertFalse(admin.acceptSetupReply(forbidden,reader.pair.owner,reader.pair.mine,CLOCK))
            assertNull(readSetupReply(JSONObject().put("room",ROOM).put("setup",JSONObject(forbidden.content()))
                .toString(),reader.pair.owner,admin.pair.owner))
        }
    }

    @Test fun optionalComparisonReplaysMissingSetupButNeverContent() {
        val (a,b) = newSessions()
        val first = checkNotNull(a.next(CLOCK))
        a.delivered(first)
        assertNull(a.next(CLOCK + 1))
        a.afterVerification()
        val offer = checkNotNull(a.next(CLOCK + 2))
        assertEquals(first.reference,offer.reference)
        a.delivered(offer)
        b.ingest(listOf(offer.event()),CLOCK + 2)
        val other = checkNotNull(b.next(CLOCK + 3))
        b.delivered(other)
        a.ingest(listOf(other.event()),CLOCK + 3)
        val start = checkNotNull(a.next(CLOCK + 4))
        a.delivered(start)
        b.ingest(listOf(start.event(time = CLOCK + 4)),CLOCK + 4)
        val ack = checkNotNull(b.next(CLOCK + 5))
        b.delivered(ack)
        // The old acknowledgement never arrived through the earlier transport.
        a.afterVerification()
        b.afterVerification()
        val again = checkNotNull(a.next(CLOCK + 6))
        assertEquals(start.reference,again.reference)
        a.delivered(again)
        b.ingest(listOf(again.event(time = CLOCK + 6)),CLOCK + 6)
        val reply = checkNotNull(b.next(CLOCK + 7))
        assertEquals(ack.reference,reply.reference)
        b.delivered(reply)
        a.ingest(listOf(reply.event(time = CLOCK + 7)),CLOCK + 7)
        assertTrue(a.ready && b.ready)
        val msg = a.seal(JSONObject().put("body","one message"),CLOCK + 8,Long.MAX_VALUE)
        a.delivered(msg)
        a.afterVerification()
        assertNull(a.next(CLOCK + 9))
        val delivered = msg.event(time = CLOCK + 8)
        b.ingest(listOf(delivered),CLOCK + 9)
        assertEquals("one message",b.clear(delivered,CLOCK + 9)?.getString("body"))
    }

    @Test fun simultaneousOffersThenAlternatingSendsSurviveStateReloads() {
        var (a,b) = pairedAutomaticSessions(BOB,ANNE,ROOM)
        for (i in 1..24) {
            val body = "automatic round $i 💬"
            val sent = a.seal(JSONObject().put("body",body),CLOCK,Long.MAX_VALUE)
            assertFalse(sent.content().contains(body))
            a = a.reopen()
            assertEquals(sent.reference,a.next(CLOCK)?.reference)
            val theirs = sent.event()
            val ours = sent.event(own = true,id = theirs.id)
            val replay = sent.event(time = CLOCK+1)
            a.ingest(listOf(ours),CLOCK)
            b.ingest(listOf(replay,theirs),CLOCK)
            assertFalse(a.pending)
            assertNull(b.clear(replay,CLOCK))
            val later = CLOCK + 7L * 86_400_000
            assertEquals(body,a.clear(ours,later)?.getString("body"))
            assertEquals(body,b.clear(theirs,later)?.getString("body"))
            assertFalse(b.incomplete)
            val old = a
            a = b.reopen()
            b = old.reopen()
        }
    }

    @Test fun lostOfferLostAckAndInterruptedControlResumeWithoutCreatingAnotherSession() {
        var (a,b) = newSessions()
        val lostOffer = checkNotNull(a.next(CLOCK))
        a.abandonData(CLOCK)
        a.abandon(lostOffer)
        assertTrue(a.pending)
        a.delivered(lostOffer)
        val offer = checkNotNull(b.next(CLOCK))
        a.ingest(listOf(offer.event()),CLOCK)
        val start = checkNotNull(a.next(CLOCK))
        assertEquals("start",start.kind)
        a = a.reopen()
        assertEquals(start.reference,a.next(CLOCK)?.reference)
        a.delivered(start)
        val first = start.event()
        b.ingest(listOf(first),CLOCK)
        b = b.reopen()
        val ack = checkNotNull(b.next(CLOCK))
        assertEquals("ack",ack.kind)
        b.delivered(ack)
        val later = CLOCK + 65_000
        val again = checkNotNull(a.next(later))
        assertEquals(start.reference,again.reference)
        val second = again.event(later)
        b.ingest(listOf(second,first),later)
        val resent = checkNotNull(b.next(later))
        assertEquals(ack.reference,resent.reference)
        b.delivered(resent)
        a.ingest(listOf(resent.event(later)),later)
        assertTrue(a.ready && !a.pending && b.ready && !b.pending)
        b.ingest(listOf(first,second),later + 65_000)
        assertNull(b.next(later + 65_000))
    }

    @Test fun refusesReplacementAndCrossRoomOrOtherRecipientDelivery() {
        val (a,b) = pairedAutomaticSessions(ANNE,BOB,ROOM)
        val stranger = "@carol:test"
        val other = "!another:test"
        val wrongDevice = ProtectedPair(ANNE,BOB,ROOM,a.pair.mine,"new",a.pair.tag)
        val wrongRoom = ProtectedPair(ANNE,BOB,other,a.pair.mine,a.pair.other,a.pair.tag)
        val wrongKey = ProtectedPair(ANNE,BOB,ROOM,a.pair.mine,a.pair.other,protectedDigest("other-key"))
        for (change in listOf(wrongDevice,wrongRoom,wrongKey))
            assertTrue(runCatching { AutomaticConversation.open(change,a.save()) }.isFailure)
        val replaced = checkNotNull(newSessions().first.next(CLOCK))
        assertTrue(runCatching { b.ingest(listOf(replaced.event()),CLOCK) }.isFailure)
        val sent = a.seal(JSONObject().put("body","kept safe"),CLOCK,Long.MAX_VALUE)
        val wrongTarget = AutomaticPacket("data",ANNE,stranger,sent.tag,sent.data).event()
        val misbound = AutomaticPacket("data",ANNE,BOB,protectedDigest(other),sent.data).event()
        b.ingest(listOf(wrongTarget,misbound),CLOCK)
        assertNull(b.clear(wrongTarget,CLOCK))
        assertNull(b.clear(misbound,CLOCK))
        val correct = sent.event()
        b.ingest(listOf(correct),CLOCK)
        assertEquals("kept safe",b.clear(correct,CLOCK)?.getString("body"))
    }

    @Test fun devicePacketsAreSingleUseCannotEnterHistoryAndCannotConsumeTimelineMessages() {
        val (a,b) = pairedAutomaticSessions(ANNE,BOB,ROOM)
        val secret = "Conference key should stay off disk"
        val body = JSONObject().put("keys",secret)
        val sent = a.seal(body,CLOCK,CLOCK+120_000,toDevice = true)
        assertEquals(sent.reference,a.reopen().pendingDevice(CLOCK)?.reference)
        assertNull(a.next(CLOCK))
        assertFalse(a.save().decodeToString().contains(secret))
        val room = sent.event()
        b.ingest(listOf(room),CLOCK)
        assertNull(b.clear(room,CLOCK))
        val received = sent.event(device = true)
        assertEquals(secret,b.receiveDevice(received,CLOCK)?.getString("keys"))
        assertNull(b.reopen().receiveDevice(received,CLOCK))
        assertFalse(b.save().decodeToString().contains(secret))
        a.delivered(sent)
        val chat = a.seal(body,CLOCK,Long.MAX_VALUE)
        assertNull(b.receiveDevice(chat.event(device = true),CLOCK))
        val message = chat.event()
        b.ingest(listOf(message),CLOCK)
        assertEquals(secret,b.clear(message,CLOCK)?.getString("keys"))
    }

    @Test fun typedAttachmentAndExpiryDoNotLeakToOuterBody() {
        val (a,b) = pairedAutomaticSessions(ANNE,BOB,ROOM)
        val body = JSONObject().put("file",JSONObject().put("key",JSONObject().put("k","media-secret")))
            .put("caption","x".repeat(22_000)).put("viewOnce",true)
        assertTrue(runCatching {
            a.seal(JSONObject().put("huge","a".repeat(AUTOMATIC_MAX_CONTENT)),CLOCK,Long.MAX_VALUE)
        }.isFailure)
        val sent = a.seal(body,CLOCK,CLOCK+200)
        assertFalse(sent.content().contains("media-secret"))
        val event = sent.event(expires = CLOCK+100)
        b.ingest(listOf(event),CLOCK)
        val opened = checkNotNull(b.clear(event,CLOCK))
        assertTrue(opened.getBoolean("viewOnce"))
        assertEquals("media-secret",opened.getJSONObject("file").getJSONObject("key").getString("k"))
        assertNull(b.clear(event,CLOCK+100))
        a.ingest(emptyList(),CLOCK+200)
        b.ingest(emptyList(),CLOCK+200)
        assertFalse(a.pending)
        assertFalse(a.save().decodeToString().contains("media-secret"))
        assertFalse(b.save().decodeToString().contains("media-secret"))
    }

    @Test fun ambiguousFailureAndAbortedGroupDoNotResendOrReuseKeys() {
        val (a,b) = pairedAutomaticSessions(ANNE,BOB,ROOM)
        val body = JSONObject().put("body","repeated content")
        val first = a.seal(body,CLOCK,Long.MAX_VALUE)
        a.abandonData(CLOCK)
        assertNull(a.next(CLOCK))
        val echo = first.event(own = true)
        assertEquals("repeated content",a.reopen().clear(echo,CLOCK)?.getString("body"))
        val aborted = a.seal(JSONObject().put("key","unused-key"),CLOCK,Long.MAX_VALUE)
        a.abandon(first)
        assertTrue(a.pending)
        a.abandon(aborted)
        assertFalse(a.pending)
        assertFalse(a.save().decodeToString().contains("unused-key"))
        val final = a.seal(body,CLOCK,Long.MAX_VALUE)
        assertNotEquals(first.reference,final.reference)
        val later = final.event()
        val earlier = first.event()
        b.ingest(listOf(later),CLOCK)
        b.ingest(listOf(earlier),CLOCK)
        assertNotNull(b.clear(later,CLOCK))
        assertNotNull(b.clear(earlier,CLOCK))
    }
}
