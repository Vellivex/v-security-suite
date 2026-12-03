package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerCallProtocolTest {
    private val room = "!dm:example.org"
    private val caller = "@alice:example.org"
    private val callee = "@bob:example.org"

    @Test fun invitationIsBoundToOneRoomPairAndShortLifetime() {
        val invite = newMessengerCallInvite(room, caller, callee, true)
        assertEquals(invite, parseMessengerCallInvite(JSONObject(invite.toCallContent())))
        assertNull(parseMessengerCallInvite(JSONObject(invite.toCallContent()).put("body", "Voice call invitation")))
        assertNull(parseMessengerCallInvite(JSONObject(invite.toCallContent()).put("m.relates_to", JSONObject())))
        assertNull(parseMessengerCallInvite(JSONObject(invite.toCallContent()).put(GROUP_CALL_FIELD, JSONObject())))
        assertTrue(invite.isCurrent(room, caller, callee))
        assertFalse(invite.isCurrent(room, callee, caller))
        assertFalse(invite.isCurrent("!other:example.org", caller, callee))
        assertFalse(invite.isCurrent(room, caller, callee, invite.expiresAt))
        assertFalse(invite.copy(secret="bad").isCurrent(room, caller, callee))
        assertFalse(invite.copy(callId="abc").isCurrent(room, caller, callee))
        assertFalse(invite.toString().contains(invite.secret))
    }

    @Test fun eachDirectionHasAuthenticatedOrderAndIdentity() {
        val invite = newMessengerCallInvite(room, caller, callee, false)
        val outgoing = MessengerCallCipher(invite, caller)
        val incoming = MessengerCallCipher(invite, callee)
        try {
            val accept = incoming.seal("""{"type":"accept"}""")
            assertThrows(Exception::class.java) { incoming.open(accept) }
            assertEquals("""{"type":"accept"}""", outgoing.open(accept))
            assertThrows(Exception::class.java) { outgoing.open(accept) }
            val offer = outgoing.seal("secret SDP fingerprint")
            assertFalse(offer.contains("secret"))
            for (wrong in listOf(invite.copy(roomId = "!other:example.org"), invite.copy(video = true),
                    invite.copy(caller = "@mallory:example.org"),
                    newMessengerCallInvite(room,caller,callee,false))) {
                val foreign = MessengerCallCipher(wrong, callee)
                try { assertThrows(Exception::class.java) { foreign.open(offer) } } finally { foreign.close() }
            }
            val corrupted = offer.replaceRange(20,21,if (offer[20]=='a') "b" else "a")
            assertThrows(Exception::class.java) { incoming.open(corrupted) }
            assertEquals("secret SDP fingerprint", incoming.open(offer))
        } finally {
            outgoing.close()
            incoming.close()
        }
    }
}
