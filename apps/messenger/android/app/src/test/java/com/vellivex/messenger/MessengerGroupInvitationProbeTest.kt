package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerGroupInvitationProbeTest {
    private val users = listOf("@a:example.org", "@b:example.org", "@c:example.org")
    private val binding = MessengerGroupCallBinding("!room:example.org", "epoch", users.mapIndexed { i, u ->
        MessengerGroupCallMember(u, "\$member$i")
    })
    private val call = MessengerGroupCall.new(MessengerGroupCall.newId(), binding, users.first(), false)

    @Test fun previousServerNeedsNoAdditionalRouteAndRetainsItsOriginalEndRequest() {
        val paths = mutableListOf<String>()
        val probe = GroupInvitationProbe { path, request ->
            paths += path
            when (path) {
                "capabilities" -> JSONObject().put("version", 1).put("maxMembers", 3)
                "end" -> {
                    assertEquals(setOf("id"), request.keys().asSequence().toSet())
                    JSONObject()
                }
                else -> error("The legacy server received an unsupported request")
            }
        }
        assertTrue(probe.isOpen(call))
        assertTrue(probe.isOpen(call))
        probe.decline(call)
        assertEquals(listOf("capabilities", "end"), paths)
    }

    @Test fun supportedServerChecksTheOriginalCreatorAndRosterBeforeBoundDismissal() {
        var ringing = true
        var ended = false
        val probe = GroupInvitationProbe { path, request ->
            when (path) {
                "capabilities" -> JSONObject().put("version", 1).put("maxMembers", 3).put("inviteStatus", true)
                "lease" -> {
                    assertEquals(call.caller, request.getString("caller"))
                    assertEquals(call.id, request.getString("id"))
                    assertEquals(call.binding.json().toString(), request.getJSONArray("binding").toString())
                    assertTrue(request.getBoolean("status"))
                    JSONObject().put("ringing", ringing)
                }
                "end" -> {
                    assertEquals(call.epoch, request.getString("epoch"))
                    ended = true
                    JSONObject()
                }
                else -> error("Unexpected request")
            }
        }
        assertTrue(probe.isOpen(call))
        ringing = false
        probe.decline(call)
        assertFalse(ended)
        ringing = true
        probe.decline(call)
        assertTrue(ended)
    }
}
