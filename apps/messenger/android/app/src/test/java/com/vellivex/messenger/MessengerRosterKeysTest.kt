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
