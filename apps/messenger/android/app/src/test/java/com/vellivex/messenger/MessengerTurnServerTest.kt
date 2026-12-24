package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class MessengerTurnServerTest {
    private val origin = URI("https://messenger.vellivex.com")
    private val now = 1_800_000_000L
    private fun response(vararg urls: String) = JSONObject().put("uris", JSONArray(urls.toList()))
        .put("username", "${now + 900}:synthetic").put("password", "synthetic-credential").put("ttl", 900)
    private fun parse(input: JSONObject) = callTurnServer(input, origin, false, now)

    @Test fun temporaryHostRequiresPinnedNameSignedInOriginAndAnOpenTrial() {
        val host = "ec2-192-0-2-42.eu-north-1.compute.amazonaws.com"
        val pin = java.security.MessageDigest.getInstance("SHA-256").digest(host.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val current = 1_798_000_000L
        val url = "turn:$host:3478?transport=udp"
        assertTrue(authorisedTrialTurn(url, origin, current, pin))
        assertTrue(authorisedTrialTurn(url.replace("udp", "tcp"), origin, current, pin))
        assertFalse(authorisedTrialTurn(url, origin, current))
        val cutOff = java.time.Instant.parse("2027-05-01T00:00:00Z").epochSecond
        assertEquals(cutOff, CALL_TRIAL_END_SECONDS)
        for (transport in listOf("udp", "tcp")) {
            val endpoint = url.replace("udp", transport)
            for (timestamp in listOf(1_797_897_600L, 1_798_761_600L, 1_801_440_000L, 1_806_000_000L, cutOff - 1L))
                assertTrue(authorisedTrialTurn(endpoint, origin, timestamp, pin))
            for (timestamp in listOf(0L, 1_797_897_599L, cutOff, cutOff + 1L, Long.MAX_VALUE))
                assertFalse(authorisedTrialTurn(endpoint, origin, timestamp, pin))
        }
        assertFalse(authorisedTrialTurn(url, URI("https://example.test"), current, pin))
        for (other in listOf(url.replace("3478", "443"), url.replace("42.eu", "43.eu"),
            url.replace("turn:", "turns:"), url + "&x=y", url.replace(".com", ".com.example")))
            assertFalse(authorisedTrialTurn(other, origin, current, pin))
    }

    @Test fun theTrialUsesMonthlySharedAllowancesAndDoesNotDisableOtherValidatedRoutes() {
        for (conference in listOf(false, true)) {
            val notice = callTrialNotice(conference, CALL_TRIAL_END_SECONDS - 1)
            assertTrue(notice.contains("384 MiB"))
            assertFalse(notice.contains("512 MiB"))
            assertEquals(!conference, notice.contains("1 GiB"))
            assertTrue(notice.contains("30 April 2027"))
            assertTrue(callTrialNotice(conference, CALL_TRIAL_END_SECONDS).contains("ended"))
        }
        val route = "turn:turn.vellivex.com:3478?transport=udp"
        val later = response(route).put("username", "${CALL_TRIAL_END_SECONDS + 900}:synthetic")
        assertNotNull(callTurnServer(later, origin, false, CALL_TRIAL_END_SECONDS))
        assertNull(callTurnServer(later, origin, false, CALL_TRIAL_END_SECONDS + 900))
    }

    @Test fun acceptsOnlyBoundedFirstPartyTurnCredentials() {
        val urls = arrayOf("turn:turn.vellivex.com:3478?transport=udp", "turns:messenger.vellivex.com:443?transport=tcp")
        val result = requireNotNull(parse(response(*urls)))
        assertEquals(2, result.getJSONArray("urls").length())
        assertEquals(response(*urls).getString("username"), result.getString("username"))
        assertEquals(setOf("credential", "urls", "username"), result.keys().asSequence().toSet())
        for (name in listOf("permanent", "${now-10}:expired", "${now+10_000}:too-long")) {
            assertNull(parse(response(*urls).put("username",name)))
        }
        assertNull(parse(response(*urls).put("ttl",86_400)))
        assertNull(parse(response(*urls).put("ttl",90.5)))
        assertNull(parse(response(*urls).put("password","short")))
        assertNull(parse(JSONObject()))
    }

    @Test fun rejectsAddressesOutsideConfiguredRelayOriginsAndMalformedUris() {
        for (url in listOf("stun:turn.vellivex.com", "turn:turn.vellivex.com.evil.example", "turn:turn.vellivex.com@evil.example",
                "turn:evil.example/turn.vellivex.com", "turn:10.0.0.1", "turn:turn.vellivex.com:0",
                "turn:turn.vellivex.com:65536", "turn:turn.vellivex.com?transport=tcp&another=1")) {
            assertNull(parse(response(url)))
        }
        val local = response("turn:127.0.0.1:3478?transport=udp")
        assertNull(parse(local))
        val fixture = URI("http://127.0.0.1:8008")
        assertNull(callTurnServer(local,fixture,false,now))
        assertNotNull(callTurnServer(local,fixture,true,now))
    }
}
