// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerSealedPayloadTest {
    private val now = System.currentTimeMillis()
    private val note = "fixture.test/log\n1\nfixture-checkpoint\n\nsigned note fixture\n"
    private val room = "!room:fixture.test"
    private val a = "@alpha:fixture.test"
    private val b = "@bravo:fixture.test"
    private val c = "@charlie:fixture.test"
    private val invited = "@invited:fixture.test"
    private val joined = MessengerMembership.Joined
    private val group = MessengerRoom(room,"Group",null,joined,true,true,true,
        listOf(a,b,c).mapIndexed { i,id ->
            MessengerGroupMember(id,joined,true,"\$join$i",contactRevision = ContactKeyRevision(id))
        } + MessengerGroupMember(invited,MessengerMembership.Invited,true,contactRevision = ContactKeyRevision(invited)),
        canReadHistory = true)
    private val roster = sealedGroupBinding(group,a)
    private val direct = MessengerRoom(room,"Direct",b,joined,true,true)
    private var index = 0

    private fun text(body: String) = JSONObject().put("msgtype","m.text").put("body",body)
    private fun reject(block: () -> Unit) {
        try { block(); fail("Invalid delivery accepted") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
    }
    private fun relay(from: AutomaticConversation, to: AutomaticConversation, packet: AutomaticPacket) {
        val event = AutomaticEvent(packet, "\$event" + index++, now, Long.MAX_VALUE, false)
        from.delivered(packet)
        to.ingest(listOf(event), now)
        assertNull(to.clear(event, now))
        assertFalse(to.incomplete)
    }
    private fun pair(other: String = b): Pair<AutomaticConversation,AutomaticConversation> {
        val tag = protectedDigest(room + other)
        val left = AutomaticConversation.start(ProtectedPair(a,other,room,"A","B",tag,protectedDigest(other)))
        val right = AutomaticConversation.start(ProtectedPair(other,a,room,"B","A",tag,protectedDigest(other)))
        repeat(5) {
            left.next(now)?.let { relay(left, right, it) }
            right.next(now)?.let { relay(right, left, it) }
        }
        assertTrue(left.ready && right.ready)
        return left to right
    }

    private fun share(from: AutomaticConversation, to: AutomaticConversation, binding: String = "") {
        val read = from.sealedMailbox().provision().getString("read")
        val packet = from.sealedSetup(now, note, binding)
        assertEquals("mailbox", packet.kind)
        assertFalse(packet.content().contains(note) || packet.content().contains(read))
        relay(from,to,packet)
    }

    private fun activate(left: AutomaticConversation, right: AutomaticConversation, binding: String = "") {
        share(left,right,binding)
        share(right,left,binding)
    }

    private fun AutomaticConversation.reload() = AutomaticConversation.open(pair, save())
    private fun AutomaticConversation.accept(mail: SealedMail, at: Long = now, binding: String = mail.roster,
        verify: (String) -> Unit = { assertEquals(note,it) }) {
        val item = JSONObject().put("id",mail.id).put("data",mail.body.getString("data"))
        val response = JSONObject().put("messages",JSONArray().put(item)).put("more",false)
        val box = sealedMailbox()
        val request = checkNotNull(box.poll(binding))
        val ack = checkNotNull(box.receiveChecked(response,at,request,binding,verify))
        assertEquals(mail.id,ack.getJSONArray("ids").getString(0))
    }

    @Test fun upgradedSetupDoesNotConsentToManualTextAndManualClosureSurvivesReprovisioning() {
        val (left,right) = pair()
        for ((source,destination) in listOf(left to right,right to left)) {
            source.sealedMailbox().provision()
            relay(source,destination,source.sealedIntroduction(now,note))
        }
        assertTrue(left.sealedMailbox().status().ready)
        assertFalse(left.sealedMailbox().status().automaticReady)
        reject { left.sealedMailbox().prepare(text("upgrade"),now,note,"","first") }
        activate(left,right)
        assertTrue(left.sealedMailbox().status().automaticReady && right.sealedMailbox().status().ready)
        reject { left.sealedSetup(now,note,"") }
        val old = checkNotNull(right.sealedMailbox().revoke())
        right.sealedMailbox().revoked()
        share(right,left)
        assertNotEquals(old.getString("mailbox"),right.sealedMailbox().poll()?.getString("mailbox"))
        for (side in listOf(left.reload(),right.reload())) {
            val box = side.sealedMailbox()
            assertTrue(box.status().automaticReady)
            assertFalse(box.status().ready)
            reject { box.send(text("no manual permission"),now,note) }
        }
        right.accept(left.sealedMailbox().prepare(text("automatic"),now,note,"","new"))
        assertTrue(right.sealedMailbox().lines(now).isEmpty())
        right.sealedMailbox().filter(now) { false }
        assertEquals("automatic",right.sealedMailbox().rows(now).single().content.get("body"))
    }

    @Test fun lostAcknowledgmentReusesIdenticalBytesAndNeverResurrectsDeletedRows() {
        val (left,right) = pair()
        activate(left,right)
        val reply = text("hello").put("m.relates_to",JSONObject().put("m.in_reply_to",
            JSONObject().put("event_id","\$original")))
        val channel = SealedChannel(direct,a,mapOf(b to left))
        val mail = channel.prepare(reply,now,note,"draft").getValue(b)
        val event = sealedEventId(room,a,"draft")
        assertEquals(event, mail.eventId)
        assertNotEquals(event, sealedEventId(room,b,"draft"))
        assertEquals(4,mail.body.length())
        for (value in listOf("hello",a,b,event,room,"draft",note)) assertFalse(mail.body.toString().contains(value))
        reply.put("body","changed")
        val sender = left.reload()
        val resumed = SealedChannel(direct,a,mapOf(b to sender))
        val retry = resumed.pending(now).getValue(b)
        assertTrue(mail.same(retry) && resumed.canSend(b,retry,now))
        assertFalse(resumed.matches(reply,now))
        assertTrue(resumed.matches(reply.put("body","hello"),now))
        assertTrue(resumed.matches(reply,now,"draft"))
        assertFalse(resumed.matches(reply,now,"other"))
        assertFalse(resumed.matches(text("hello"),now))
        reply.getJSONObject("m.relates_to").getJSONObject("m.in_reply_to").put("event_id","\$other")
        assertFalse(resumed.matches(reply,now))
        reject { resumed.prepare(reply,now,note,"other") }
        val before = right.save()
        reject { right.accept(retry) { error("checkpoint unavailable") } }
        assertArrayEquals(before,right.save())
        right.accept(retry)
        val recipient = right.reload()
        recipient.accept(mail)
        val received = recipient.sealedMailbox().rows(now).single()
        assertFalse(received.own)
        assertEquals(event,received.id)
        assertEquals(a,received.peer)
        received.content.put("body","mutated")
        assertEquals("hello",recipient.sealedMailbox().rows(now).single().content.get("body"))
        recipient.forget(event)
        recipient.accept(mail)
        assertTrue(recipient.reload().sealedMailbox().rows(now).isEmpty())
        sender.sealedMailbox().sent(mail.id,now)
        sender.sealedMailbox().discard(mail.id)
        assertTrue(resumed.pending(now).isEmpty())
        assertEquals(event,resumed.rows(now).single().id)
        resumed.prune(now) { false }
        assertTrue(sender.reload().sealedMailbox().rows(now).isEmpty())
    }

    @Test fun exactGroupFanoutHasSeparateWireIdsOneEventAndOnlyRetriesUnsentRecipients() {
        val (left,right) = pair()
        val (second,other) = pair(c)
        activate(left,right,roster)
        val channels = mapOf(b to left,c to second)
        val groupChannel = SealedChannel(group,a,channels)
        val body = text("private announcement")
        val before = left.save()
        reject { groupChannel.prepare(body,now,note,"test") }
        assertArrayEquals(before,left.save())
        share(second,other,roster)
        other.sealedMailbox().provision()
        val setup = other.sealedSetup(now,note,roster)
        val delivered = checkNotNull(readSetupReply(setup.setupReply(room),c,a))
        assertFalse(second.acceptSetupReply(delivered.second,c,"wrong",now))
        assertTrue(second.acceptSetupReply(delivered.second,c,other.pair.mine,now))
        other.delivered(setup)
        val prior = second.save()
        val messages = groupChannel.prepare(body,now,note,"test")
        assertEquals(setOf(b,c),messages.keys)
        val first = messages.getValue(b)
        val last = messages.getValue(c)
        assertEquals(first.eventId,last.eventId)
        assertNotEquals(first.id,last.id)
        assertNotEquals(first.body.getString("data"),last.body.getString("data"))
        assertNotEquals(first.body.getString("mailbox"),last.body.getString("mailbox"))
        val partial = SealedChannel(group,a,mapOf(b to left.reload(),c to AutomaticConversation.open(second.pair,prior)))
        assertFalse(partial.matches(body,now))
        assertFalse(SealedChannel(group.copy(canPost=false),a,channels).canSend(b,first,now))
        assertFalse(groupChannel.canSend(c,first,now))
        right.accept(first)
        left.sealedMailbox().sent(first.id,now)
        val recovered = SealedChannel(group,a,mapOf(b to left.reload(),c to second.reload()))
        assertEquals(setOf(c),recovered.pending(now).keys)
        assertTrue(recovered.matches(body,now))
        assertFalse(recovered.matches(text("different"),now))
        other.accept(last)
        second.sealedMailbox().sent(last.id,now)
        assertEquals(first.eventId,groupChannel.rows(now).single().id)
        for (recipient in listOf(right,other)) {
            val received = recipient.sealedMailbox().rows(now).single()
            assertEquals(first.eventId,received.id)
            assertEquals(roster,received.roster)
            assertTrue(sealedContentMatches(received.content, body))
        }
    }

    @Test fun changedJoinEventCannotReleaseReadOrAcknowledgeEarlierGroupPayload() {
        val (left,right) = pair()
        activate(left,right,roster)
        val mail = left.sealedMailbox().prepare(text("old membership"),now,note,roster,"prior")
        val changed = group.copy(members = group.members.map {
            if (it.userId == c) it.copy(membershipEvent="\$rejoined") else it
        })
        val next = sealedGroupBinding(changed,b)
        assertNotEquals(roster,next)
        assertFalse(SealedChannel(changed,a,mapOf(b to left)).canSend(b,mail,now))
        assertNull(right.sealedMailbox().poll(next))
        activate(left,right,next)
        val before = right.save()
        reject { right.accept(mail,binding = next) }
        assertArrayEquals(before,right.save())
        left.sealedMailbox().discard(mail.id)
        val fresh = left.sealedMailbox().prepare(text("new membership"),now,note,next,"current")
        right.accept(fresh)
        assertEquals(fresh.eventId,right.sealedMailbox().rows(now).single().id)
    }

    @Test fun timedDeliveryIsBoundToSendTimeAcrossReconnectAndMissingReceipts() {
        val (left,right) = pair()
        activate(left,right)
        val body = timedTextContent("temporary",ChatExpiry("brief",1000))
        val mail = left.sealedMailbox().prepare(body,now,note,"","early")
        assertFalse(SealedChannel(direct,a,mapOf(b to left)).matches(timedTextContent("temporary",ChatExpiry.Day),now))
        right.accept(mail,now+800)
        assertEquals(now+1000,right.reload().sealedMailbox().rows(now+999).single().expires)
        assertTrue(right.sealedMailbox().rows(now+1000).isEmpty())
        assertNull(left.sealedMailbox().automaticPending(now+1000))
        val late = left.sealedMailbox().prepare(body,now+1100,note,"","late")
        right.accept(late,now+2100)
        assertTrue(right.reload().sealedMailbox().rows(now+2100).isEmpty())
        left.forgetThrough(now+1100)
        assertNull(left.reload().sealedMailbox().automaticPending(now+1100))
    }

    @Test fun attachmentDescriptorsViewOnceTimersLocationsPollsAndReceiptsSurviveTheSameTransport() {
        val (left,right) = pair()
        activate(left,right)
        val source = ByteArray(96) { it.toByte() }
        val upload = MatrixMediaUpload.seal(source)
        val file = upload.fileAt("mxc://fixture.test/example")
        val image = attachmentMetadata("demo.jpg","image/jpeg",source.size.toLong(),false,null)
        val point = MessengerLocation(11.1,22.2)
        val poll = checkNotNull(newMessengerPoll("Question",listOf("One","Two"),true))
        val messages = listOf(
            mediaContent(image,"caption",file), timedMediaContent(image,"disappears",file,ChatExpiry.Hour,"fixture.test"),
            viewOnceContent(image,file,"A".repeat(43)), point.content(), timedLocationContent(point,ChatExpiry.Day),
            poll.toStartContent(), timedPollContent(poll,ChatExpiry.Week), encryptedDeliveryContent(listOf("\$delivery")),
            text("forwarded").put(FORWARDED_FIELD,true), text("profile").put(PROFILE_SHARE_FIELD,true)
        )
        for ((i,content) in messages.withIndex()) {
            val from = if (i % 2 == 0) left else right
            val to = if (from === left) right else left
            val mail = from.sealedMailbox().prepare(content,now+i,note,"","draft-$i")
            assertFalse(mail.body.toString().contains("mxc://"))
            to.accept(mail,now+i)
            from.sealedMailbox().sent(mail.id,now+i)
            val item = to.sealedMailbox().rows(now+i).last()
            assertTrue(sealedContentMatches(item.content,content))
            assertEquals(automaticExpiry(content,now+i),item.expires)
            if (isProtectedMediaContent(content)) {
                val media = checkNotNull(parseProtectedMedia(item.content,item.at,"fixture.test",item.at))
                assertArrayEquals(source,media.media.file.decrypt(upload.bytes))
            }
        }
        assertEquals(messages.size,left.reload().sealedMailbox().rows(now+20).size)
        assertEquals(messages.size,right.reload().sealedMailbox().rows(now+20).size)
    }

    @Test fun privateGroupMembershipAndPostsUseTheExistingProtectedRosterProtocol() {
        val (left,right) = pair()
        activate(left,right)
        val host = PrivateRosterBook.memory(a)
        val member = PrivateRosterBook.memory(b)
        val id = host.create("Test",listOf(b))
        fun route(from: AutomaticConversation, to: AutomaticConversation, out: PrivateRosterBook, into: PrivateRosterBook) {
            val copy = out.nextOutgoing(now).single()
            val mail = from.sealedMailbox().prepare(copy.content,now,note,"",copy.id)
            assertEquals(sealedEventId(room,from.pair.owner,copy.id),mail.eventId)
            to.accept(mail)
            from.sealedMailbox().sent(mail.id,now)
            assertTrue(out.delivered(copy))
            val event = to.reload().pendingRosterEvents(now).single { it.id == mail.eventId }
            assertTrue(into.receive(from.pair.owner,event.content,event.at))
            assertFalse(into.receive(from.pair.owner,event.content,event.at))
        }
        route(left,right,host,member)
        member.accept(id)
        route(right,left,member,host)
        route(left,right,host,member)
        host.post(id,text("hello group"),now,now+60_000L)
        route(left,right,host,member)
        assertEquals("hello group",member.groups(now).single().messages.single().content.get("body"))
        assertTrue(member.groups(now+60_000L).single().messages.isEmpty())
    }

    @Test fun unsupportedControlsAndInvalidMediaCannotConsumeAPendingSlotOrAdvanceKeys() {
        val (left,right) = pair()
        activate(left,right)
        val before = left.save()
        val controls = listOf(GROUP_LABEL_FIELD,GROUP_PROFILE_FIELD,CALL_INVITE_KEY,GROUP_CALL_FIELD,
            SHARED_TIMER_FIELD,SEALED_CONTROL,PROTECTED_FIELD,AUTOMATIC_FIELD,AUTOMATIC_GROUP_FIELD,AUTOMATIC_NOTE_FIELD)
        for (field in controls) {
            val body = text("invalid").put(field,JSONObject())
            assertFalse(sealedPayloadAllowed(body))
            reject { left.sealedMailbox().prepare(body,now,note,"","rejected") }
        }
        for (body in listOf(text("   "),text("a".repeat(AUTOMATIC_MAX_CONTENT)),text("file").put("msgtype","m.file"),
            text("caption").put("url","https://fixture.test/file"),text("card").put("msgtype","m.location"),
            timedTextContent("text", ChatExpiry.Day).apply { getJSONObject(EXPIRY_FIELD).put("version",9) })) {
            reject { left.sealedMailbox().prepare(body,now,note,"","invalid") }
        }
        assertArrayEquals(before,left.save())
        assertNull(left.sealedMailbox().automaticPending(now))
    }
}
