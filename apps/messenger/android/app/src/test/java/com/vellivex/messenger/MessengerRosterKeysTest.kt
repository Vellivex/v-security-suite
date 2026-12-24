// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerRosterKeysTest {
    private val owner = "@host:test"
    private val a = "@guest:test"
    private val b = "@guest2:test"
    private val roster = listOf(owner,a,b)
    private val keys = roster.associateWith { ContactKeyRevision(it + " master") }
    private val group = PrivateRoster("unique",owner,"Example",roster,emptyList(),emptySet(),
        PrivateRosterStatus.Joined,emptyList(),3L,direct = true)
    private val view = checkNotNull(localRosterView(group,owner,keys))
    private fun post(peer: String, k: RosterKeyView? = view) =
        PrivateRosterMessage("id",peer,JSONObject(),5,120,keyView = k)
    private fun compare(vararg messages: PrivateRosterMessage) =
        compareRosterViews(owner,group.copy(messages = messages.toList()),view,100)

    @Test fun accountsReachSameResultRegardlessOfOrder() {
        val remote = checkNotNull(localRosterView(group.copy(members = roster.reversed()),a,keys))
        assertEquals(view.digest,remote.digest)
        assertEquals(2,compare(post(a,remote),post(a),post(owner),post(b)).matching)
        assertFalse(view.toString().contains(view.digest))
        assertFalse(view.digest.contains(a))
    }

    @Test fun neverTreatMissingKeysOrAnOlderGroupAsConfirmation() {
        assertNull(localRosterView(group.copy(direct = false),owner,keys))
        assertNull(localRosterView(group.copy(paused = true),owner,keys))
        assertNull(localRosterView(group,owner,keys - a))
        assertNull(localRosterView(group,owner,keys + (a to keys.getValue(b))))
        assertNull(localRosterView(group.copy(status = PrivateRosterStatus.Invited),owner,keys))
        assertNull(localRosterView(group,"@stranger:test",keys))
        assertEquals(0,compare(post(a,null),post(a).copy(expires = 100),
            post(a).copy(confirmed = false),post(a).copy(uncertain = true),
            post("@stranger:test"),post(b,RosterKeyView(2,view.digest))).matching)
    }

    @Test fun compareScopeRosterRolesAndKeysAndNeverTrustOnConflict() {
        for (other in listOf(group.copy(id = "different"),group.copy(admins = setOf(owner,b)),
            group.copy(readOnly = setOf(b)))) {
            val key = checkNotNull(localRosterView(other,a,keys))
            assertTrue(compare(post(a,key)).different)
        }
        val split = checkNotNull(localRosterView(group,a,keys + (b to ContactKeyRevision("changed"))))
        assertTrue(compare(post(a,split),post(b)).different)
        assertFalse(compare(post(a,split).copy(expires = 99),post(b)).different)
    }

    @Test fun keyEvidenceLivesOnlyInsideTheProtectedPost() {
        val body = JSONObject().put("msgtype","m.text").put("body","sample")
        val with = withRosterKeys(body,view)
        assertEquals(2,body.length())
        assertEquals(view.digest,rosterKeyView(with)?.digest)
        assertEquals(body.toString(),rosterMessageBody(with).toString())
        assertNull(rosterKeyView(body))
        assertSame(body,withRosterKeys(body,null))
        assertThrows(IllegalArgumentException::class.java) { withRosterKeys(with,view) }
        val big = JSONObject().put("body","x".repeat(12265))
        assertSame(big,withRosterKeys(big,view))
        val invalid = JSONObject(with.toString())
        invalid.getJSONObject("com.vellivex.member_keys.v1").put("rev",3.5)
        assertNull(rosterKeyView(invalid))
        assertSame(invalid,rosterMessageBody(invalid))
    }

    @Test fun twoAuthenticatedWritersCanDisagreeBeforeTheFinalDirectChatIsReady() {
        val other = RosterKeyView(group.revision,protectedDigest("different"))
        val rows = listOf(post(a),post(b,other))
        fun observe(candidate: PrivateRoster) = compareRosterViews(owner,candidate,null,100)
        val different = observe(group.copy(messages = rows))
        assertFalse(different.available)
        assertTrue(different.different)
        assertFalse(observe(group.copy(messages = listOf(post(a),post(a,other)))).different)
        assertFalse(observe(group.copy(messages = rows,readOnly = setOf(b))).different)
        assertFalse(observe(group.copy(messages = rows,direct = false)).different)
        assertFalse(observe(group.copy(messages = rows,paused = true)).different)
        assertEquals(RosterKeyCheck(),observe(group.copy(messages = listOf(post(a),post(b)))))
    }

    // Every in-memory commit decodes the protected ledger format again.
    private val now = 1_800_000_000_000L
    private inner class Circle(direct: Boolean = true) {
        val books = roster.associateWith { PrivateRosterBook.memory(it) }
        val host = books.getValue(owner)
        val writer = books.getValue(a)
        val reader = books.getValue(b)
        val id = host.create("Fixture",listOf(a,b),direct = direct)
        val states = mutableMapOf<String,JSONObject>()
        init {
            flush()
            for (peer in listOf(a,b)) {
                books.getValue(peer).accept(id)
                flush()
            }
        }
        val current = host.groups(now).single()
        val revision = current.revision
        val local = localRosterView(current,owner,keys)
        val split = withRosterKeys(rosterText("Observation"),RosterKeyView(revision,protectedDigest("split")))
        fun flush() {
            repeat(20) {
                var activity = false
                for ((sender,book) in books) for (item in book.outgoing(now)) {
                    if (!book.current(item,now)) continue
                    val packet = JSONObject(item.content.toString())
                    if (packet.getJSONObject(PRIVATE_ROSTER_FIELD).getString("kind") == "state")
                        states[item.peer] = packet
                    assertTrue(book.delivered(item))
                    assertTrue(books.getValue(item.peer).receive(sender,packet,now))
                    activity = true
                }
                if (!activity) return
            }
            fail("Unexpected delivery cycle")
        }
    }

    @Test fun holdSurvivesExpiryMissingKeysAndRestartCancelsOnlyGroupContent() {
        val f = Circle()
        f.writer.post(f.id,f.split,now,now + 500)
        f.flush()
        val call = PrivateCallInvite.create(privateCallScope(f.id,owner,roster,f.revision),false,now)
        f.host.post(f.id,call.content(),now,call.expires)
        val first = f.host.outgoing(now).first()
        assertEquals(f.id,first.directGroup)
        assertTrue(f.host.delivered(first))
        assertTrue(call.fits(f.host.groups(now).single(),owner,now))
        f.host.post(f.id,rosterText("Pending"),now,now + 10_000)
        val queued = f.host.outgoing(now)
        assertEquals(3,queued.size)
        assertFalse(f.host.checkKeys(f.id,f.revision,null,now).different)
        assertTrue(f.host.checkKeys(f.id,f.revision,f.local,now).different)
        val held = f.host.groups(now + 500).single()
        assertTrue(held.messages.all { it.uncertain && it.sender == owner })
        assertTrue(held.keyConflict)
        assertFalse(held.canPost(owner))
        assertFalse(held.acceptsRequests(owner))
        assertFalse(call.fits(held,owner,now + 500))
        assertTrue(f.host.checkKeys(f.id,f.revision,null,now + 500).different)
        assertTrue(f.host.outgoing(now + 500).isEmpty())
        assertTrue(queued.none { f.host.current(it,now + 500) })
        assertFalse(f.host.delivered(queued))
        assertThrows(IllegalArgumentException::class.java) {
            f.host.post(f.id,rosterText("Blocked"),now + 500,now + 900)
        }
        assertThrows(IllegalArgumentException::class.java) {
            f.host.post(f.id,call.content(),now + 500,call.expires)
        }
        assertThrows(IllegalArgumentException::class.java) { f.host.invite(f.id,"@extra:test") }
        f.host.readOnly(f.id,a,true)
        val revised = f.host.groups(now + 600).single()
        assertFalse(revised.keyConflict)
        assertTrue(revised.canPost(owner))
        assertFalse(call.fits(revised,owner,now + 600))
        assertTrue(f.host.outgoing(now + 600).all { it.directGroup == null })
        assertThrows(IllegalArgumentException::class.java) { f.host.checkKeys(f.id,f.revision,f.local,now + 600) }
        f.host.post(f.id,rosterText("New audience"),now + 600,now + 900)
    }

    @Test fun onlyAnAuthenticatedActualRosterChangeClearsTheHoldForOtherMembers() {
        val f = Circle()
        f.writer.post(f.id,f.split,now,now + 10_000)
        f.flush()
        assertTrue(f.reader.checkKeys(f.id,f.revision,f.local,now).different)
        val retry = JSONObject(f.states.getValue(b).toString())
        val state = retry.getJSONObject(PRIVATE_ROSTER_FIELD)
        state.put("attempt",2)
        assertFalse(f.reader.receive(a,retry,now))
        assertTrue(f.reader.receive(owner,retry,now))
        assertTrue(f.reader.groups(now).single().keyConflict)
        state.put("revision",f.revision + 1)
        assertTrue(f.reader.receive(owner,retry,now))
        assertTrue(f.reader.groups(now).single().keyConflict)
        f.host.readOnly(f.id,a,true)
        f.host.admin(f.id,b,true)
        val update = f.host.outgoing(now).single { it.peer == b }
        assertFalse(f.reader.receive(a,update.content,now))
        assertTrue(f.reader.groups(now).single().keyConflict)
        assertTrue(f.reader.receive(owner,update.content,now))
        val revised = f.reader.groups(now).single()
        assertFalse(revised.keyConflict)
        assertTrue(revised.canPost(b))
        assertFalse(f.reader.checkKeys(f.id,revised.revision,localRosterView(revised,b,keys),now).different)
    }

    @Test fun malformedForgedFutureOrExpiredClaimsCannotTriggerAHold() {
        val f = Circle()
        f.writer.post(f.id,f.split,now,now + 500)
        val wire = f.writer.outgoing(now).single { it.peer == b }.content
        fun altered(change: (JSONObject) -> Unit) = JSONObject(wire.toString()).also {
            change(it.getJSONObject(PRIVATE_ROSTER_FIELD))
        }
        fun JSONObject.claim() = getJSONObject("post").getJSONObject("body")
            .getJSONObject("com.vellivex.member_keys.v1")
        for (invalid in listOf(
            altered { it.claim().put("digest","invalid") },
            altered { it.claim().put("rev",f.revision + 1) },
            altered { it.claim().put("rev",f.revision.toString()) },
            altered { it.put("revision",f.revision + 1) },
            altered { it.put("admission",99) },
            altered { it.getJSONObject("post").put("sender",owner) }
        )) assertFalse(f.reader.receive(a,invalid,now))
        assertFalse(f.reader.receive(owner,wire,now))
        assertFalse(f.reader.receive(a,wire,now + 500))
        assertFalse(f.reader.checkKeys(f.id,f.revision,f.local,now + 500).different)
        assertTrue(f.reader.groups(now + 500).single().messages.isEmpty())
        assertFalse(f.reader.groups(now + 500).single().keyConflict)
    }

    @Test fun relayGroupsNeverShowOrAcceptDirectKeyClaims() {
        val f = Circle(direct = false)
        assertNull(f.local)
        assertThrows(IllegalArgumentException::class.java) { f.writer.post(f.id,f.split,now,now + 500) }
        f.writer.post(f.id,rosterText("Legacy"),now,now + 500)
        f.flush()
        assertEquals(RosterKeyCheck(),f.host.checkKeys(f.id,f.revision,view,now))
        assertTrue(f.reader.groups(now).single().canPost(b))
    }

    @Test fun paddedUtf8RemainsReadableWithTheOriginalJsonDecoder() {
        for (value in listOf("yes","👍","Back in five","a".repeat(800),"å".repeat(999),
            "b".repeat(3989),"c".repeat(12440),"d".repeat(24555))) {
            val json = JSONObject().put("body",value).toString()
            val data = paddedMessageBytes(json)
            assertEquals(value,JSONObject(data.decodeToString()).getString("body"))
            assertTrue(data.size % 512 == 0 && data.size <= 25600)
            if (json.encodeToByteArray().size <= 1024) assertEquals(1024,data.size)
            assertEquals(json,data.decodeToString().trimEnd(' '))
        }
        assertEquals(25601,paddedMessageBytes("x".repeat(25601)).size)
    }
}
