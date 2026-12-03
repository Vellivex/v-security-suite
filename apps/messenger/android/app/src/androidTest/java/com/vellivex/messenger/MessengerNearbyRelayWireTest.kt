package com.vellivex.messenger

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

@RunWith(AndroidJUnit4::class)
class MessengerNearbyRelayWireTest {
    private fun pair(left: NearbyRelayWire, right: NearbyRelayWire) {
        left.verified("right", true); right.verified("left", true)
        right.receive(left.enable(true).single() as NearbyFrame.Relay)
        left.receive(right.enable(true).single() as NearbyFrame.Relay)
        assertTrue(left.ready && right.ready)
    }

    @Test fun oldPeerWireStaysIdenticalAndRejectsExtensionKinds() {
        val plain = ByteArrayOutputStream()
        writeNearbyFrame(DataOutputStream(plain), NearbyFrame.Ready)
        assertArrayEquals(byteArrayOf(1), plain.toByteArray())
        val offer = NearbyFrame.RelayParcelOffer(UUID.randomUUID(), "opaque-envelope")
        assertTrue(runCatching { writeNearbyFrame(DataOutputStream(plain), offer) }.isFailure)
        val encoded = ByteArrayOutputStream()
        writeNearbyFrame(DataOutputStream(encoded), offer, true)
        fun source() = DataInputStream(encoded.toByteArray().inputStream())
        assertTrue(runCatching { readNearbyFrame(source()) }.exceptionOrNull() is IOException)
        assertEquals(offer, readNearbyFrame(source(), true))
        assertTrue(runCatching { readNearbyFrame(DataInputStream(byteArrayOf(4,2).inputStream()), true) }.isFailure)
        val max = NearbyFrame.RelayParcelOffer(UUID.randomUUID(), "a".repeat(nearbyRelayEnvelopeLimit))
        val maxOut = ByteArrayOutputStream()
        writeNearbyFrame(DataOutputStream(maxOut), max, true)
        assertEquals(26 * 1024, maxOut.size())
        assertEquals(max, readNearbyFrame(DataInputStream(maxOut.toByteArray().inputStream()), true))
        assertTrue(runCatching { writeNearbyFrame(DataOutputStream(maxOut), max.copy(envelope=max.envelope+"a"), true) }.isFailure)
    }

    @Test fun mutualOptInAndExplicitCustodyPrecedeHopReceipt() {
        val left = NearbyRelayWire(); val right = NearbyRelayWire()
        assertTrue(left.enable(true).isEmpty())
        assertTrue(left.verified("right", false).isEmpty())
        assertFalse(left.capable)
        assertNull(left.send("ciphertext"))
        val mode = left.verified("right", true).single() as NearbyFrame.Relay
        right.verified("left", true); right.receive(mode)
        assertNull(left.send("ciphertext"))
        left.receive(right.enable(true).single() as NearbyFrame.Relay)
        val offered = checkNotNull(left.send("ciphertext"))
        assertNull(left.send("second"))
        assertTrue(right.receive(offered).isEmpty())
        val incoming = checkNotNull(right.offer)
        assertEquals("left", incoming.peer)
        assertEquals("ciphertext", incoming.envelope)
        assertTrue(right.current(incoming))
        assertNull(left.receipt)
        left.receive(NearbyFrame.RelayAnswer(UUID.randomUUID(), true))
        assertNull(left.receipt)
        val saved = checkNotNull(right.answer(incoming, true))
        assertNull(right.answer(incoming, true))
        left.receive(saved)
        assertEquals(NearbyRelayReceipt(offered.token, true), left.receipt)
        assertNull(left.sending)
    }

    @Test fun staleOffersAndReceiptsCannotCrossConnectionsOrOptOut() {
        val a=NearbyRelayWire(); val b=NearbyRelayWire(); pair(a,b)
        val sent=checkNotNull(a.send("opaque")); b.receive(sent)
        val old=checkNotNull(b.offer)
        b.disconnected(); a.disconnected()
        b.verified("A",true); a.verified("B",true)
        b.receive(NearbyFrame.RelayMode(true)); a.receive(NearbyFrame.RelayMode(true))
        assertFalse(b.current(old)); assertNull(b.answer(old,true))
        a.receive(NearbyFrame.RelayAnswer(sent.token,true))
        assertNull(a.receipt)
        val second=checkNotNull(a.send("another"))
        b.receive(second); val fresh=checkNotNull(b.offer)
        b.enable(false)
        assertFalse(b.ready); assertFalse(b.current(fresh)); assertNull(b.answer(fresh,true))
        b.clear(); assertFalse(b.enabled); assertNull(b.offer)
    }

    @Test fun repeatedOversizedOrExcessiveParcelsCannotGrowTheSession() {
        val a=NearbyRelayWire(); val b=NearbyRelayWire(); pair(a,b)
        assertNull(a.send("é".repeat(nearbyRelayEnvelopeLimit)))
        repeat(32) {
            val p=checkNotNull(a.send("ciphertext")); b.receive(p)
            a.receive(checkNotNull(b.answer(checkNotNull(b.offer),false)))
            assertEquals(NearbyRelayReceipt(p.token,false),a.receipt)
        }
        assertNull(a.send("limit"))
        assertTrue(runCatching { b.receive(NearbyFrame.RelayParcelOffer(UUID.randomUUID(),"excess")) }.isFailure)
        val c=NearbyRelayWire(); val d=NearbyRelayWire(); pair(c,d)
        val first=checkNotNull(c.send("cipher")); d.receive(first)
        assertTrue(runCatching { d.receive(first) }.isFailure)
        assertEquals(first.token,d.offer?.token)
    }

    @Test fun tlsNegotiationFallsBackToDirectTextWhenEitherSideIsLegacy() {
        val loopback=InetAddress.getLoopbackAddress()
        val worker=Executors.newSingleThreadExecutor()
        try {
            NearbyIdentity.create().use { host -> NearbyIdentity.create().use { client ->
                for ((serverEnabled, clientEnabled) in listOf(true to true, true to false, false to true)) {
                    val expected=Build.VERSION.SDK_INT>=29 && serverEnabled && clientEnabled
                    (host.context.serverSocketFactory.createServerSocket() as SSLServerSocket).use { listener ->
                        listener.bind(InetSocketAddress(loopback,0)); listener.soTimeout=15000
                        val result=worker.submit<Boolean> {
                            (listener.accept() as SSLSocket).use { s ->
                                val negotiated=secureNearbySocket(s,true,serverEnabled)
                                assertEquals(NearbyFrame.Ready,readNearbyFrame(DataInputStream(s.inputStream),negotiated))
                                writeNearbyFrame(DataOutputStream(s.outputStream),NearbyFrame.Ready,negotiated)
                                negotiated
                            }
                        }
                        (client.context.socketFactory.createSocket() as SSLSocket).use { s ->
                            s.connect(InetSocketAddress(loopback,listener.localPort),10000)
                            val negotiated=secureNearbySocket(s,false,clientEnabled)
                            assertEquals(expected,negotiated)
                            writeNearbyFrame(DataOutputStream(s.outputStream),NearbyFrame.Ready,negotiated)
                            assertEquals(NearbyFrame.Ready,readNearbyFrame(DataInputStream(s.inputStream),negotiated))
                        }
                        assertEquals(expected,result.get(12,TimeUnit.SECONDS))
                    }
                }
            } }
        } finally { worker.shutdownNow() }
    }
}
