// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class MessengerAutomaticTransportTest {
    private val owner = "@sender:local.test"
    private val peers = (1..99).map { "@user$it:local.test" }
    private fun packet(peer: String, kind: String = "offer") = AutomaticPacket(kind,owner,peer,
        protectedDigest(peer),Base64.getEncoder().encodeToString(ByteArray(3250) { it.toByte() }))

    @Test fun allNinetyNineRecipientsReceiveOnlyTheirAddressedSetup() {
        val offers = peers.map { packet(it) }
        val batches = automaticBatches(offers)
        assertTrue(batches.size in 2..98)
        assertEquals(offers,batches.flatMap { it.second })
        for ((raw,packets) in batches) {
            assertTrue(raw.encodeToByteArray().size < 41_000)
            val body = JSONObject(raw)
            assertTrue(body.automaticEnvelope())
            packets.forEach { assertEquals(it.reference,automaticTarget(body,it.recipient,owner)?.reference) }
            assertNull(automaticTarget(body,"@other:local.test",owner))
            assertNull(automaticTarget(body,packets.first().recipient,"@forged:local.test"))
            assertNull(automaticTarget(body.put("caption","untrusted"),packets.first().recipient,owner))
        }
    }

    @Test fun duplicateOrDataPacketsCannotEnterAControlBatch() {
        val one = packet(peers.first())
        assertThrows(IllegalArgumentException::class.java) { automaticBatches(listOf(one,one)) }
        assertThrows(IllegalArgumentException::class.java) { automaticBatches(listOf(packet(peers.first(),"data"))) }
        val outer = JSONObject(automaticBatches(listOf(one,packet(peers.last()))).single().first)
        val field = outer.keys().asSequence().single { it.startsWith("com.vellivex.") }
        val array = outer.getJSONArray(field)
        array.put(1,array.getJSONObject(0))
        assertNull(automaticTarget(outer,peers.first(),owner))
    }

    @Test fun disappearingTextHasFiniteBoundAndMalformedDurationStopsSend() {
        val text = timedTextContent("test",ChatExpiry.Day)
        assertEquals(1234L + ChatExpiry.Day.millis,automaticExpiry(text,1234L))
        assertThrows(IllegalArgumentException::class.java) { automaticExpiry(text,Long.MAX_VALUE - 1) }
        text.getJSONObject(EXPIRY_FIELD).put("duration_ms",-1)
        assertThrows(IllegalArgumentException::class.java) { automaticExpiry(text,1234L) }
        assertEquals(Long.MAX_VALUE,automaticExpiry(JSONObject().put("body","message"),1234L))
    }

    @Test fun eligibleGroupExcludesInvitedMembersAndRequiresCurrentIdentity() {
        val joined = MessengerMembership.Joined
        val members = listOf(owner,peers[0]).mapIndexed { i,id ->
            MessengerGroupMember(id,joined,true,"$" + "join$i")
        } + MessengerGroupMember(peers[1],MessengerMembership.Invited,true)
        val group = MessengerRoom("!group:local.test","Group",null,joined,true,true,true,members,canReadHistory=true)
        assertEquals(setOf(peers[0]),group.automaticPeers(owner))
        for (room in listOf(group.copy(contactKeyChanged=true),group.copy(peerVerified=false),
            group.copy(encrypted=false),group.copy(canReadHistory=false),
            group.copy(members=members.map { it.copy(membershipEvent=null) })))
            assertThrows(IllegalArgumentException::class.java) { room.automaticPeers(owner) }
    }
}
