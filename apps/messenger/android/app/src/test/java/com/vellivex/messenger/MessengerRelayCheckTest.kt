package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerRelayCheckTest {
    @Test fun tcpHintNeedsTheSameActiveNetworkAndExpiresWithoutRenewal() {
        val memory = RelayRouteMemory<Int>()
        assertFalse(memory.preferTcp(1, 1000))
        memory.heard(1, 1, true, 1000)
        assertTrue(memory.preferTcp(1, 1000))
        assertTrue(memory.preferTcp(1, 600999))
        assertFalse(memory.preferTcp(1, 601000))
        assertFalse(memory.preferTcp(1, 1001))
        for (other in listOf(null, 2)) {
            memory.heard(1, 1, true, 1000)
            assertFalse(memory.preferTcp(other, 1010))
            assertFalse(memory.preferTcp(1, 1011))
            memory.heard(1, other, true, 1000)
            assertFalse(memory.preferTcp(1, 1010))
            assertFalse(memory.preferTcp(other, 1010))
        }
    }

    @Test fun aLaterUdpSuccessOrResetForgetsTheTcpHint() {
        val memory = RelayRouteMemory<Int>()
        memory.heard(1, 1, true, 20)
        memory.heard(1, 1, false, 30)
        assertFalse(memory.preferTcp(1, 31))
        memory.heard(1, 1, true, 32)
        assertFalse(memory.preferTcp(1, 31))
        memory.heard(1, 1, true, 40)
        memory.clear()
        assertFalse(memory.preferTcp(1, 41))
    }

    @Test fun silentRoutesTryTheMatchingTransportButStopAndSuccessAreFinal() {
        val eligible = setOf(RelayCheck.NoRelay, RelayCheck.NoRoute, RelayCheck.NoAudio)
        assertEquals(eligible, RelayCheck.entries.filter { it.tryPairedRoute() }.toSet())
    }

    @Test fun onlyMatchedUdpTcpPairsAreTriedOneTransportAtATime() {
        val udp = "turn:example.test:3478?transport=udp"
        val tcp = "turn:example.test:3478?transport=tcp"
        val separate = listOf(listOf(udp), listOf(tcp))
        assertEquals(separate, relayCheckRoutes(listOf(tcp, udp)))
        assertEquals(separate, relayCheckRoutes(listOf(udp, tcp)))
        for (urls in listOf(listOf(udp), listOf(tcp), listOf(udp, tcp.replace("3478","3479")),
            listOf(udp, "turns:example.test"), listOf(udp, tcp, "turns:example.test"))) {
            assertEquals(listOf(urls), relayCheckRoutes(urls))
        }
    }

    @Test fun onlyExplicitSuccessConfirmsTheLocalRelayPath() {
        for (step in listOf("ready","starting","allocating","connecting","receiving")) {
            assertTrue(relayCheckStep(step).busy)
            assertNotEquals(RelayCheck.Passed, relayCheckStep(step))
        }
        assertEquals(RelayCheck.Passed, relayCheckStep("passed"))
        for (invalid in listOf("", "true", "connected", " passed", "unknown", "null", "unavailable")) {
            assertEquals(RelayCheck.Unavailable, relayCheckStep(invalid))
        }
    }

    @Test fun routeFailuresAreDistinctFromMissingAudioAndCancellation() {
        val cases = mapOf("no-relay" to RelayCheck.NoRelay, "no-route" to RelayCheck.NoRoute,
            "no-audio" to RelayCheck.NoAudio, "cancelled" to RelayCheck.Stopped)
        for ((value, expected) in cases) {
            assertEquals(expected, relayCheckStep(value))
            assertFalse(expected.busy)
        }
    }
}
