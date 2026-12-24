// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.security.MessageDigest
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerSealedMailboxTest {
    private val now = System.currentTimeMillis()
    private val room = "!pair:local.test"
    private val tag = protectedDigest("bound room")
    private val note = "example.test/log\n2\ncheckpoint\n\nsigned note fixture\n"
    private val owner = "@alpha:local.test"
    private val peer = "@bravo:local.test"
    private val a = ProtectedPair(owner, peer, room, "A", "B", tag, protectedDigest("devices"))
    private val b = ProtectedPair(peer, owner, room, "B", "A", tag, protectedDigest("devices"))
    private lateinit var alice: AutomaticConversation
    private lateinit var bob: AutomaticConversation
    private var index = 0

    private fun relay(from: AutomaticConversation, to: AutomaticConversation, packet: AutomaticPacket): AutomaticEvent {
        val sent = AutomaticEvent(packet, "\$event" + index++, now, Long.MAX_VALUE, false)
        from.delivered(packet)
        to.ingest(listOf(sent), now)
        assertFalse(to.incomplete)
        return sent
    }
    private fun setup() {
        alice = AutomaticConversation.start(a)
        bob = AutomaticConversation.start(b)
        repeat(5) {
            alice.next(now)?.let { packet -> relay(alice, bob, packet) }
            bob.next(now)?.let { packet -> relay(bob, alice, packet) }
        }
        assertTrue(alice.ready && bob.ready)
    }
    private fun share(from: AutomaticConversation, to: AutomaticConversation, checkpoint: String = note) {
        from.sealedMailbox().provision()
        val packet = from.sealedIntroduction(now, checkpoint)
        assertFalse(packet.content().contains("checkpoint"))
        val received = relay(from, to, packet)
        assertNull(to.clear(received, now))
        assertNull(from.clear(AutomaticEvent(packet, received.id, now, Long.MAX_VALUE, true), now))
        assertEquals(checkpoint, to.sealedMailbox().status().checkpoint)
    }
    private fun activate() {
        setup()
        share(alice, bob)
        share(bob, alice)
    }

    private fun reopened(c: AutomaticConversation): AutomaticConversation {
        val data = c.save()
        return try { AutomaticConversation.open(c.pair, data) } finally { data.fill(0) }
    }
    private fun String.bytes() = Base64.getUrlDecoder().decode(this)
    private fun text(value: String) = JSONObject().put("msgtype", "m.text").put("body", value)
    private fun item(mail: SealedMail) = JSONObject().put("id", mail.id).put("data", mail.body.getString("data"))
    private fun response(vararg items: JSONObject) =
        JSONObject().put("messages", JSONArray(items.toList())).put("more", false)
    private fun SealedMailbox.accept(mail: SealedMail, at: Long = now) =
        checkNotNull(receive(response(item(mail)), at, checkNotNull(poll())))
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Invalid request accepted") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
    }

    @Test fun verifiedSetupIsPrivateAndDepositsHaveNoReadAuthority() {
        setup()
        val box = alice.sealedMailbox().provision()
        assertEquals(3, box.length())
        val read = box.getString("read").bytes()
        assertEquals(32, read.size)
        assertEquals(32, box.getString("access").bytes().size)
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(read), box.getString("mailbox").bytes())
        assertNotEquals(box.getString("access"), box.getString("read"))
        assertEquals(box.getString("read"), reopened(alice).sealedMailbox().provision().getString("read"))
        val control = alice.sealedMailbox().introduction(note)
        assertFalse(control.toString().contains(box.getString("read")))
        rejected { alice.seal(control, now, Long.MAX_VALUE) }
        assertFalse(alice.sealedMailbox().status().ready)
        share(alice, bob)
        rejected { bob.sealedMailbox().send(text("wait"), now, note) }
        share(bob, alice)
        val mail = bob.sealedMailbox().send(text("fictional message"), now, note)
        val json = mail.body
        assertEquals(4, json.length())
        assertEquals(box.getString("mailbox"), json.getString("mailbox"))
        assertEquals(box.getString("access"), json.getString("access"))
        assertEquals(16, json.getString("id").bytes().size)
        assertTrue(json.getString("data").bytes().size in 32..65_536)
        for (s in listOf(owner, peer, room, "fictional message", "checkpoint", box.getString("read"))) {
            assertFalse(json.toString().contains(s))
            assertFalse(mail.toString().contains(s))
        }
        json.put("id", "changed").put("data", "changed")
        assertNotEquals("changed", mail.body.getString("id"))
        assertEquals(1, alice.sealedMailbox().accept(mail).getJSONArray("ids").length())
        val received = alice.sealedMailbox().lines(now).single()
        assertEquals("fictional message", received.text)
        assertFalse(received.own)
        assertEquals(note, received.checkpoint)
        assertFalse(received.toString().contains(received.text))
    }

    @Test fun restartRetryAckAndRegularRatchetStayConsistentInBothDirections() {
        activate()
        repeat(6) { i ->
            val forward = i % 2 == 0
            var from = if (forward) alice else bob
            var to = if (forward) bob else alice
            val message = "sealed $i"
            val original = from.sealedMailbox().send(text(message), now + i, note + i)
            from = reopened(from)
            val retry = checkNotNull(from.sealedMailbox().pending(now + i))
            assertTrue(original.same(retry))
            val first = to.sealedMailbox().accept(retry, now + i)
            to = reopened(to)
            val again = to.sealedMailbox().accept(original, now + i)
            assertEquals(first.getString("read"), again.getString("read"))
            assertEquals(first.getString("mailbox"), again.getString("mailbox"))
            assertEquals(original.id, again.getJSONArray("ids").getString(0))
            assertEquals(i + 1, to.sealedMailbox().lines(now + i).size)
            assertEquals(note + i, to.sealedMailbox().lines(now + i).last().checkpoint)
            from.sealedMailbox().sent(original.id, now + i)
            assertNull(from.sealedMailbox().pending(now + i))
            assertEquals(message, from.sealedMailbox().lines(now + i).last().text)
            val packet = from.seal(text("regular $i"), now, Long.MAX_VALUE)
            val received = relay(from, to, packet)
            assertEquals("regular $i", to.clear(received, now)?.opt("body"))
            if (forward) { alice = from; bob = to } else { alice = to; bob = from }
        }
    }

    @Test fun aFailedEnvelopeNeverMovesTheTrustedRatchetAndOnlyValidIdsAreAcknowledged() {
        activate()
        val good = alice.sealedMailbox().send(text("first"), now, note)
        val malformed = item(good).put("data", Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(99)))
        val before = bob.save()
        val box = bob.sealedMailbox()
        val request = checkNotNull(box.poll())
        rejected { box.receive(response(malformed), now, request) }
        assertArrayEquals(before, bob.save())
        val switched = item(good).put("id", Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16)))
        rejected { box.receive(response(switched), now, request) }
        assertArrayEquals(before, bob.save())
        rejected { box.receive(response(item(good), item(good)), now, request) }
        assertArrayEquals(before, bob.save())
        val ack = checkNotNull(box.receive(response(switched, item(good)), now, request))
        assertEquals(1, ack.getJSONArray("ids").length())
        assertEquals(good.id, ack.getJSONArray("ids").getString(0))
        rejected { box.receive(response(malformed), now, request) }
        assertEquals("first", box.lines(now).single().text)
    }

    @Test fun revocationAndNewEpochDisablePendingSendsAndOldPollResponses() {
        activate()
        val source = checkNotNull(bob.sealedMailbox().poll())
        val old = alice.sealedMailbox().send(text("old"), now, note)
        val request = checkNotNull(bob.sealedMailbox().revoke())
        assertEquals(source.getString("read"), request.getString("read"))
        bob = reopened(bob)
        assertTrue(bob.sealedMailbox().status().revoking)
        assertNull(bob.sealedMailbox().poll())
        rejected { bob.sealedMailbox().provision() }
        bob.sealedMailbox().revoked()
        share(bob, alice, note + "new")
        assertNull(alice.sealedMailbox().pending(now))
        val fresh = checkNotNull(bob.sealedMailbox().poll())
        assertNotEquals(source.getString("mailbox"), fresh.getString("mailbox"))
        val current = alice.sealedMailbox().send(text("new"), now + 1, note)
        rejected { bob.sealedMailbox().receive(response(item(current)), now + 1, source) }
        rejected { bob.sealedMailbox().accept(old) }
        bob.sealedMailbox().accept(current, now + 1)
        assertEquals("new", bob.sealedMailbox().lines(now + 1).single().text)
    }

    @Test fun timedTextCannotReturnAfterExpiryOrForgetting() {
        activate()
        val first = alice.sealedMailbox().send(timedTextContent("brief", ChatExpiry("short", 1000)), now, note)
        bob.sealedMailbox().accept(first)
        alice.sealedMailbox().sent(first.id, now)
        assertEquals(now + 1000, bob.sealedMailbox().lines(now).single().expires)
        assertTrue(bob.sealedMailbox().lines(now + 1000).isEmpty())
        assertTrue(alice.sealedMailbox().lines(now + 1000).isEmpty())
        bob = reopened(bob)
        bob.sealedMailbox().accept(first, now + 1001)
        assertTrue(bob.sealedMailbox().lines(now + 1001).isEmpty())
        val late = alice.sealedMailbox().send(timedTextContent("late", ChatExpiry("short", 1000)), now, note)
        assertNull(alice.sealedMailbox().pending(now + 1000))
        bob.sealedMailbox().accept(late, now + 1000)
        assertTrue(bob.sealedMailbox().lines(now + 1000).isEmpty())
        val next = alice.sealedMailbox().send(text("forget"), now + 2000, note)
        bob.sealedMailbox().accept(next, now + 2000)
        bob.forgetThrough(now + 2000)
        alice.forget("sealed-" + next.id)
        assertNull(alice.sealedMailbox().pending(now + 2000))
        assertTrue(reopened(bob).sealedMailbox().lines(now + 2000).isEmpty())
    }

    @Test fun missingCheckpointsUnpairedRecipientsWrongRoomsAndInvalidTextAreRejected() {
        setup()
        val unbound = AutomaticConversation.start(a)
        rejected { unbound.sealedMailbox() }
        rejected { AutomaticConversation.open(ProtectedPair(owner, peer, "!different:test", "A", "B",
            protectedDigest("other tag"), a.continuity), alice.save()) }
        alice.sealedMailbox().provision()
        for (value in listOf("", " ", "a".repeat(4097), "ø".repeat(2100)))
            rejected { alice.sealedIntroduction(now, value) }
        share(alice, bob)
        share(bob, alice)
        val before = alice.save()
        for (body in listOf(text("  "), text("ø".repeat(2100)), text("body").put("extra", "value"),
            text("body").put("msgtype", "m.file"), text("body").put(EXPIRY_FIELD, JSONObject())))
            rejected { alice.sealedMailbox().send(body, now, note) }
        rejected { alice.sealedMailbox().send(text("message"), now, "") }
        assertArrayEquals(before, alice.save())
        val valid = alice.sealedMailbox().send(text("message"), now, note)
        rejected { bob.sealedMailbox().accept(valid, now + 604_800_000L + 300_001L) }
        assertTrue(bob.sealedMailbox().lines(now).isEmpty())
    }

    @Test fun checkpointRejectionCannotAcknowledgeAdvanceOrForgetPendingBytes() {
        activate()
        val outgoing = alice.sealedMailbox().send(text("hold"), now, note)
        alice.sealedMailbox().filter(now) { false }
        assertTrue(checkNotNull(alice.sealedMailbox().pending(now)).same(outgoing))
        val box = bob.sealedMailbox()
        val request = checkNotNull(box.poll())
        val before = bob.save()
        var calls = 0
        rejected {
            box.receive(response(item(outgoing)), now, request) {
                calls++
                check(it != note)
            }
        }
        assertEquals(1, calls)
        assertArrayEquals(before, bob.save())
        box.accept(outgoing)
        assertEquals("hold", box.lines(now).single().text)
        val broken = alice.sealedMailbox().introduction(note)
        broken.getJSONObject(SEALED_CONTROL).remove("checkpoint")
        rejected { box.offered(broken) }
        assertFalse(reopened(bob).sealedMailbox().status().ready)
        rejected { box.send(text("blocked"), now, note) }
    }
}
