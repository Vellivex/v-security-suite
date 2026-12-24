// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerPrivateConferenceTest {
    private val now = System.currentTimeMillis()
    private val names = List(100) { "@person" + it + ":fixture.invalid" }
    private val id = "private-fixture"
    private val owner = names.first()
    private val scope = privateCallScope(id,owner,names,7)
    private val offer = PrivateCallInvite.create(scope,true,now)
    private val message = PrivateRosterMessage("test",owner,offer.content(),now,offer.expires,true)
    private val roster = PrivateRoster(id,owner,"Confidential title",names,emptyList(),emptySet(),
        PrivateRosterStatus.Joined,listOf(message),7)
    private val service = ConferenceService("https://messenger.vellivex.com",
        "wss://messenger.vellivex.com",privateInvites = true)

    @Test fun onlyCurrentConfirmedJoinedMembersCanUseCallInvitation() {
        assertEquals(100,GROUP_MAX_MEMBERS)
        assertEquals(20,CONFERENCE_LIMIT)
        assertEquals(scope,privateCallScope(id,owner,names.reversed(),7))
        assertTrue(offer.fits(roster,owner,now))
        assertTrue(offer.fits(roster,names.last(),now))
        assertFalse(offer.fits(roster,"@stranger:fixture.invalid",now))
        assertFalse(offer.fits(roster,owner,offer.expires))
        assertFalse(offer.fits(roster,owner,now - 60_001L))
        assertFalse(offer.fits(roster.copy(revision = 9),owner,now))
        assertFalse(offer.fits(roster.copy(id = "another-id"),owner,now))
        assertFalse(offer.fits(roster.copy(members = names.dropLast(1)),owner,now))
        for (status in listOf(PrivateRosterStatus.Invited,PrivateRosterStatus.Joining))
            assertFalse(offer.fits(roster.copy(status = status),owner,now))
        assertFalse(offer.fits(roster.copy(messages = listOf(message.copy(confirmed = false))),owner,now))
        assertFalse(offer.fits(roster.copy(messages = listOf(message.copy(sender = "@stranger:fixture.invalid"))),owner,now))
        assertTrue(runCatching { privateCallScope(id,owner,names + "@extra:fixture.invalid",7) }.isFailure)
        assertTrue(runCatching { privateCallScope(id,owner,names.take(3) + owner,7) }.isFailure)
    }

    @Test fun admissionCarriesOneActiveDeviceAndAnUnlinkedExpiringSlot() {
        val another = PrivateCallInvite.create(scope,true,now)
        assertNotEquals(offer.slot,another.slot)
        assertNotEquals(offer.proofId,another.proofId)
        val local = ConferenceDevice(owner,"PHONE")
        val ticket = privateTicketRequest(offer,service,local)
        assertEquals(setOf("room_id","slot_id","url","member_id"),ticket.keys().asSequence().toSet())
        assertEquals(offer.slot,ticket.getString("room_id"))
        assertEquals(owner + ":PHONE",ticket.getString("member_id"))
        for (secret in names.drop(1) + listOf(scope,offer.proofId,roster.title,id))
            assertFalse(ticket.toString().contains(secret))
        assertFalse(offer.toString().contains(offer.slot))
        for (invalid in listOf(service.copy(volatileMembership=false),service.copy(privateInvites=false),
            service.copy(sfu="wss://external.invalid"),service.copy(homeserver="https://external.invalid"))) {
            assertTrue(runCatching { privateTicketRequest(offer,invalid,local) }.isFailure)
        }
    }

    @Test fun malformedOrMixedInvitationsCannotChangeRoutesOrExtendValidity() {
        assertEquals(offer.proofId, PrivateCallInvite.parse(offer.content())?.proofId)
        assertNull(PrivateCallInvite.parse(offer.content().put("file",JSONObject())))
        assertNull(PrivateCallInvite.parse(offer.content().put("body","Voice call invitation")))
        for ((key,value) in listOf("v" to 2,"slot" to offer.slot + "=","video" to "false",
            "scope" to "unbound","sfu" to "wss://external.invalid","slot" to offer.slot.dropLast(1) + "B")) {
            val wire = offer.content()
            wire.getJSONObject(PRIVATE_CALL_FIELD).put(key,value)
            assertNull(PrivateCallInvite.parse(wire))
        }
    }
}
