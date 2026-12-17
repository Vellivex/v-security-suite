package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerAccountBlocksTest {
    private val alice = "@alice:test"
    private val bob = "@bob:test"
    private val room = "!group:test"
    private val empty = AccountBlocks(emptySet(), emptySet())
    private val stored = mutableMapOf<BlockList, String>()
    private fun client() = MatrixBlockLists(
        get = { list -> stored[list]?.let(::JSONObject) },
        put = { list, body -> stored[list] = body.toString() },
    )

    @Test fun firstUseReadsOnlyAndAccountChangesSurviveAnotherLogin() {
        val app = client()
        assertEquals(empty, app.load(null))
        assertTrue(stored.isEmpty())
        val one = app.change(empty, BlockList.Contacts, alice, true)
        val both = app.change(one, BlockList.Groups, room, true)
        assertEquals(AccountBlocks(setOf(alice), setOf(room)), client().load(null))
        val other = client().change(both, BlockList.Contacts, alice, false)
        assertEquals(AccountBlocks(emptySet(), setOf(room)), app.load(both))
        client().change(other, BlockList.Groups, room, false)
        assertEquals(empty, app.load(both))
    }

    @Test fun staleDeviceReadsCurrentServerBeforeWritingAndPreservesOtherFields() {
        stored[BlockList.Contacts] = JSONObject().put("ignored_users", JSONObject()
            .put(alice, JSONObject().put("extension", 1))).put("unrelated", true).toString()
        val result = client().change(empty, BlockList.Contacts, bob, true)
        assertEquals(setOf(alice, bob), result.users)
        val json = JSONObject(stored.getValue(BlockList.Contacts))
        assertTrue(json.getBoolean("unrelated"))
        assertEquals(1, json.getJSONObject("ignored_users").getJSONObject(alice).getInt("extension"))
        assertFalse(stored.containsKey(BlockList.Groups))
    }

    @Test fun rejectMalformedReadUnexpectedRemovalAndConflictingServerEcho() {
        val previous = AccountBlocks(setOf(alice), emptySet())
        assertTrue(runCatching { client().load(previous) }.isFailure)
        for (bad in listOf("{}", """{"ignored_users":[]}""", """{"ignored_users":{"@alice:test":false}}""")) {
            stored[BlockList.Contacts] = bad
            assertTrue(runCatching { client().change(previous, BlockList.Contacts, alice, false) }.isFailure)
            assertEquals(bad, stored[BlockList.Contacts])
        }
        val server = MatrixBlockLists(
            get = { JSONObject().put("ignored_users", JSONObject().put(alice, JSONObject())) },
            put = { _, _ -> Unit },
        )
        assertTrue(runCatching { server.change(previous, BlockList.Contacts, alice, false) }.isFailure)
        assertTrue(runCatching { server.change(previous, BlockList.Contacts, room, true) }.isFailure)
        assertTrue(runCatching { server.change(previous, BlockList.Groups, bob, true) }.isFailure)
    }

    @Test fun migrateLocalRulesAndPreserveThemWhenAnotherDeviceUnblocks() {
        val old = JSONObject().put("version", 1)
            .put("users", org.json.JSONArray(listOf(alice))).put("groups", org.json.JSONArray(listOf(room)))
            .put("times", JSONObject().put(room, 12)).put("hidden", JSONObject().put(room, org.json.JSONArray(listOf("event"))))
        val local = MessengerSafetyPolicy.decode(old.toString().encodeToByteArray())
        assertNull(local.accountBlocks)
        assertEquals(setOf(alice), local.phoneUsers)
        assertEquals(setOf(room), local.phoneGroups)
        val synced = local.copy(accountBlocks = client().change(empty, BlockList.Contacts, bob, true))
        assertEquals(setOf(alice, bob), synced.blocked)
        assertTrue(stored.values.none { it.contains(alice) || it.contains(room) || it.contains("event") })
        val restarted = MessengerSafetyPolicy.decode(synced.encode())
        assertEquals(synced, restarted)
        val overlapping = restarted.phoneBlock(bob, false, true)
        val unblockedElsewhere = overlapping.copy(accountBlocks = empty)
        assertEquals(setOf(alice, bob), unblockedElsewhere.blocked)
        assertEquals(local.clearedThrough, unblockedElsewhere.clearedThrough)
        assertEquals(local.hidden, unblockedElsewhere.hidden)
        assertEquals(setOf(alice), unblockedElsewhere.phoneBlock(bob, false, false).blocked)
    }

    @Test fun remoteBlocksImmediatelyRejectInvitesMessagesAndGroupCalls() {
        val disabled = MessengerSafetyPolicy(accountBlocks = AccountBlocks(setOf(alice), setOf(room)))
        val direct = MessengerRoom("!direct:test", "Peer", alice, MessengerMembership.Joined, true, true)
        assertNull(disabled.visibleRoom(direct))
        assertNull(disabled.visibleRoom(direct.copy(membership = MessengerMembership.Invited)))
        assertFalse(disabled.allows(direct.id, alice, "id", 21))
        assertFalse(disabled.allows(room, bob, "id", 21))
        val shared = direct.copy(isGroup = true, peerId = null, canReadHistory = true, canInvite = true,
            hasConferenceCall = true, canPublishConferenceMembership = true,
            members = listOf(MessengerGroupMember(alice, MessengerMembership.Joined, true)))
        val paused = checkNotNull(disabled.visibleRoom(shared))
        assertFalse(paused.canReadHistory || paused.canInvite || paused.peerVerified ||
            paused.hasConferenceCall || paused.canPublishConferenceMembership)
        assertNull(disabled.visibleRoom(shared.copy(id = room)))
    }
}
