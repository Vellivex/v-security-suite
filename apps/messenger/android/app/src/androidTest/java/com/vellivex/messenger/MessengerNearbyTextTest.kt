package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerNearbyTextTest {
    @Test fun wifiDirectUsesThePermissionsForTheInstalledAndroidVersion() {
        val location = setOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION)
        for (sdk in listOf(26, 31, 32)) assertEquals(location, nearbyPermissions(sdk).toSet())
        for (sdk in listOf(33, 36)) assertEquals(setOf(android.Manifest.permission.NEARBY_WIFI_DEVICES), nearbyPermissions(sdk).toSet())
    }

    @Test fun queuedMessagesOnlyReachTheSameVerifiedPhoneAndDuplicateDeliveryGetsOneRow() {
        val local = NearbyConversation()
        val peer = NearbyConversation()
        assertTrue(local.connected("fingerprint-b").isEmpty())
        peer.connected("fingerprint-a")
        assertTrue(runCatching { local.queue("too early") }.isFailure)
        assertTrue(runCatching { local.receive(NearbyFrame.Text(UUID.randomUUID(), "too early")) }.isFailure)
        assertTrue(runCatching { local.approve("other phone") }.isFailure)
        peer.receive(local.approve("fingerprint-b").single())
        local.receive(peer.approve("fingerprint-a").single())
        assertTrue(local.ready && peer.ready)
        local.disconnected(); peer.disconnected()
        assertTrue(local.queue("offline nearby test").isEmpty())
        assertFalse(local.messages().single().received)
        assertTrue(runCatching { local.connected("different phone") }.isFailure)
        assertFalse(local.ready)
        val leftReady = local.connected("fingerprint-b").single()
        val rightReady = peer.connected("fingerprint-a").single()
        peer.receive(leftReady)
        val text = local.receive(rightReady).single() as NearbyFrame.Text
        val ack = peer.receive(text).single()
        assertEquals(ack, peer.receive(text).single())
        assertEquals(1, peer.messages().size)
        assertFalse(local.messages().single().received)
        local.receive(ack)
        assertTrue(local.messages().single().received)
        local.clear(); assertNull(local.pinned); assertTrue(local.messages().isEmpty())
    }

    @Test fun bothPhonesCanReceiveAndAcknowledgeAtTheSendLimit() {
        val left = NearbyConversation()
        val right = NearbyConversation()
        left.connected("right"); right.connected("left")
        left.receive(right.approve("left").single())
        right.receive(left.approve("right").single())
        repeat(100) { index ->
            val outgoing = left.queue("left $index").single()
            val incoming = right.queue("right $index").single()
            left.receive(right.receive(outgoing).single())
            right.receive(left.receive(incoming).single())
        }
        assertEquals(200, left.messages().size)
        assertTrue(left.messages().all { it.received })
        assertTrue(right.messages().all { it.received })
        assertTrue(runCatching { left.queue("over the limit") }.isFailure)
    }

    @Test fun boundedFramesRejectTruncationAndMalformedUtf8() {
        val bytes = java.io.ByteArrayOutputStream()
        val text = NearbyFrame.Text(UUID.randomUUID(), "hello hello 🌲")
        writeNearbyFrame(DataOutputStream(bytes), text)
        assertEquals(text, readNearbyFrame(DataInputStream(bytes.toByteArray().inputStream())))
        for (bad in listOf(bytes.toByteArray().copyOf(8), byteArrayOf(100),
            bytes.toByteArray().also { it[it.lastIndex] = 0xFF.toByte() })) {
            assertTrue(runCatching { readNearbyFrame(DataInputStream(bad.inputStream())) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun standardMutualTlsProvesBothSessionKeysBeforeAnAcknowledgedText() {
        val work = Executors.newSingleThreadExecutor()
        try {
            NearbyIdentity.create().use { host ->
                NearbyIdentity.create().use { guest ->
                    assertNotEquals(host.fingerprint, guest.fingerprint)
                    val loopback = InetAddress.getLoopbackAddress()
                    (host.context.serverSocketFactory.createServerSocket() as SSLServerSocket).use { listen ->
                        listen.bind(InetSocketAddress(loopback, 0)); listen.soTimeout = 15_000
                        val received = work.submit<String> {
                            (listen.accept() as SSLSocket).use { inbound ->
                                secureNearbySocket(inbound, true)
                                val seen = nearbyFingerprint(inbound.session.peerCertificates.single() as X509Certificate)
                                assertEquals(guest.fingerprint, seen)
                                val receiver = NearbyConversation()
                                receiver.connected(seen)
                                val input = DataInputStream(inbound.inputStream)
                                val output = DataOutputStream(inbound.outputStream)
                                receiver.receive(readNearbyFrame(input))
                                writeNearbyFrame(output, receiver.approve(guest.fingerprint).single())
                                writeNearbyFrame(output, receiver.receive(readNearbyFrame(input)).single())
                                receiver.messages().single().text
                            }
                        }
                        try {
                            (guest.context.socketFactory.createSocket() as SSLSocket).use { outbound ->
                                outbound.connect(InetSocketAddress(loopback, listen.localPort), 10_000)
                                secureNearbySocket(outbound, false)
                                val seen = nearbyFingerprint(outbound.session.peerCertificates.single() as X509Certificate)
                                assertEquals(host.fingerprint, seen)
                                val sender = NearbyConversation()
                                sender.connected(seen)
                                val input = DataInputStream(outbound.inputStream)
                                val output = DataOutputStream(outbound.outputStream)
                                writeNearbyFrame(output, sender.approve(host.fingerprint).single())
                                sender.receive(readNearbyFrame(input))
                                writeNearbyFrame(output, sender.queue("verified device test").single())
                                sender.receive(readNearbyFrame(input))
                                assertTrue(sender.messages().single().received)
                            }
                        } catch (clientFailure: Exception) {
                            // Conscrypt can close the peer socket before sending a TLS alert.
                            try {
                                received.get(15, TimeUnit.SECONDS)
                            } catch (serverFailure: java.util.concurrent.ExecutionException) {
                                val cause = serverFailure.cause ?: serverFailure
                                throw AssertionError("Nearby TLS server failed: ${cause.message}", cause)
                                    .also { it.addSuppressed(clientFailure) }
                            }
                            throw clientFailure
                        }
                        assertEquals("verified device test", received.get(10, TimeUnit.SECONDS))
                    }
                }
            }
        } finally {
            work.shutdownNow()
        }
    }
}
