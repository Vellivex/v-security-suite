package com.vellivex.messenger

import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

@RunWith(AndroidJUnit4::class)
class MessengerErasureTransportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val namespace = "erase-test-${UUID.randomUUID()}"
    private val sessions = MessengerSessionStore(context, namespace)
    private val queued = mutableListOf<ErasurePhase>()
    private val mailbox = "tester@example.test"
    private val file = File(context.noBackupFilesDir, "messenger-erasure-$namespace")
    private fun journal() = MessengerErasure(context, namespace) { phase, _ -> queued += phase }
    private fun signIn(origin: String, device: String = "SYNTHETIC") {
        val s = Session(accessToken = "synthetic-session-only", refreshToken = null,
            userId = "@fixture:example.test", deviceId = device, homeserverUrl = origin, oauthData = null,
            slidingSyncVersion = SlidingSyncVersion.NATIVE)
        val record = sessions.newSession(s)
        try { sessions.write(record) } finally { record.storeKey.fill(0) }
    }

    @After fun cleanup() {
        sessions.clear()
        AtomicFile(file).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("com.vellivex.messenger.erasure.$namespace") }
    }

    @Test fun durableLocalTriggerPrecedesNetworkAndSurvivesErasureOfOrdinarySession() = ErasureProbe().use { probe ->
        signIn(probe.url)
        val client = journal()
        assertTrue(client.capabilityAvailable())
        val challenge = client.beginEnrollment(mailbox)
        assertEquals(challenge, journal().pendingChallenge("enroll"))
        client.finishEnrollment(challenge, "12345678")
        assertEquals(ErasurePhase.Armed, journal().phase())
        val armed = ErasureTicketFile(context, namespace).read()
        assertTrue(armed.credential.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertEquals(armed.credential, probe.credential)
        val raw = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(raw.contains(armed.credential))
        assertFalse(raw.contains("synthetic-session-only"))
        assertFalse(raw.contains(mailbox))

        client.beginErase()
        assertEquals(ErasurePhase.LocalPurgeRequired, journal().phase())
        assertEquals(listOf(ErasurePhase.LocalPurgeRequired), queued)
        sessions.clear()
        assertTrue(journal().submitPending())
        assertEquals(0, probe.submissions)
        val staged = ErasureTicketFile(context, namespace).read()
        assertTrue(staged.userId.isEmpty() && staged.deviceId.isEmpty() && staged.challenge.isEmpty())
        journal().beginErase()
        journal().localPurgeCompleted()
        assertEquals(ErasurePhase.PendingServer, queued.last())
        probe.executeStatus = 202
        assertFalse(journal().submitPending())
        probe.executeStatus = 503
        assertFalse(journal().submitPending())
        probe.executeStatus = 403
        assertTrue(journal().submitPending())
        assertEquals(ErasurePhase.NeedsAttention, journal().phase())
        assertTrue(journal().submitPending())
        assertEquals(3, probe.submissions)
        journal().retryServer()
        probe.executeStatus = 200
        assertTrue(journal().submitPending())
        assertEquals(ErasurePhase.Completed, journal().phase())
        assertTrue(ErasureTicketFile(context, namespace).read().credential.isEmpty())
        journal().dismissCompleted()
        assertEquals(ErasurePhase.Off, journal().phase())
    }

    @Test fun lostConfirmationCanBeRecoveredAndAChangedSignInCannotUseAnotherGrant() = ErasureProbe().use { probe ->
        signIn(probe.url)
        val challenge = journal().beginEnrollment(mailbox)
        probe.loseReply = true
        assertThrows(MessengerFailure::class.java) { journal().finishEnrollment(challenge, "12345678") }
        assertEquals(ErasurePhase.Preparing, journal().phase())
        assertThrows(MessengerFailure::class.java) { journal().cancelEnrollment() }
        assertEquals(ErasurePhase.Armed, journal().reconcileEnrollment())

        signIn(probe.url, "OTHER-DEVICE")
        assertEquals(ErasurePhase.Unavailable, journal().phase())
        assertThrows(MessengerFailure::class.java) { journal().beginErase() }
        assertTrue(queued.isEmpty())
        signIn(probe.url)
        val revoke = journal().beginRevocation(mailbox)
        probe.loseReply = true
        assertThrows(MessengerFailure::class.java) { journal().finishRevocation(revoke, "12345678") }
        assertEquals(ErasurePhase.Off, journal().reconcileEnrollment())
    }

    @Test fun ordinarySignOutPreservesArmedSessionAndOnlyCommittedErasureRemovesSdkData() = runBlocking<Unit> {
        ErasureProbe().use { probe ->
            signIn(probe.url)
            val client = journal()
            client.withNormalSignOut {
                assertThrows(MessengerFailure::class.java) { client.beginEnrollment(mailbox) }
            }
            val repo = MatrixRepository(context, namespace)
            try {
                val record = checkNotNull(sessions.read())
                val privateFixture = File(sessions.sdkDirectory(record), "synthetic-chat-cache")
                record.storeKey.fill(0)
                privateFixture.writeText("fixture")
                val challenge = client.beginEnrollment(mailbox)
                client.finishEnrollment(challenge, "12345678")
                assertFalse(repo.purgeForEmergency())
                repo.signOut()
                assertTrue(sessions.exists())
                assertTrue(privateFixture.isFile)

                client.beginErase()
                assertFalse(repo.restore())
                assertTrue(repo.purgeForEmergency())
                assertTrue(repo.purgeForEmergency())
                assertFalse(sessions.exists())
                assertFalse(privateFixture.exists())
                assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    .containsAlias("com.vellivex.messenger.session.$namespace"))
                assertFalse(repo.state.value.hasSavedSession)
                assertNull(repo.state.value.userId)
                assertTrue(repo.state.value.rooms.isEmpty() && repo.state.value.messages.isEmpty())
                client.localPurgeCompleted()
                assertNull(repo.requestCode(probe.url, mailbox))
                assertFalse(repo.restore())
                assertEquals(ErasurePhase.PendingServer, client.phase())
            } finally { repo.close() }
        }
    }

    @Test fun damagedGrantNeverTriggersErasure() = ErasureProbe().use { probe ->
        signIn(probe.url)
        journal().beginEnrollment(mailbox)
        journal().cancelEnrollment()
        assertEquals(ErasurePhase.Off, journal().phase())
        journal().finishEnrollment(journal().beginEnrollment(mailbox), "12345678")
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertEquals(ErasurePhase.Unavailable, journal().phase())
        journal().resumePending()
        assertThrows(MessengerFailure::class.java) { journal().beginErase() }
        assertTrue(queued.isEmpty())
        assertEquals(0, probe.submissions)
    }
}

/** Loopback synthetic service. No identifiers, codes or capability bytes are logged. */
private class ErasureProbe : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val executor = Executors.newSingleThreadExecutor()
    val url = "http://127.0.0.1:${server.localPort}"
    @Volatile var credential = ""
    @Volatile var executeStatus = 200
    @Volatile var submissions = 0
    @Volatile var loseReply = false
    init {
        executor.submit {
            try {
                while (!server.isClosed) server.accept().use { socket ->
                    socket.soTimeout = 4_000
                    val input = socket.getInputStream().bufferedReader()
                    val request = input.readLine() ?: return@use
                    val route = request.substringAfter("POST /_synapse/client/vellivex/erasure/").substringBefore(' ')
                    val headers = mutableMapOf<String,String>()
                    while (true) {
                        val line = input.readLine()
                        if (line.isNullOrEmpty()) break
                        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                    }
                    val chars = CharArray(headers.getValue("content-length").toInt().also { require(it in 1..4096) })
                    var n = 0
                    while (n < chars.size) n += input.read(chars,n,chars.size-n).also { require(it > 0) }
                    val body = JSONObject(String(chars))
                    var status = 200
                    val reply = JSONObject()
                    if (route != "execute" && headers["authorization"] != "Bearer synthetic-session-only") status = 403
                    else when (route) {
                        "request" -> reply.put("challenge_id", "fixture-${body.getString("action")}")
                        "confirm" -> {
                            val enroll = body.getString("action") == "enroll"
                            credential = if (enroll) body.getString("credential") else ""
                            reply.put("state", if (enroll) "armed" else "unarmed")
                            if (loseReply) { status = 503; loseReply = false }
                        }
                        "status" -> reply.put("state", if (credential.isNotEmpty() &&
                            (!body.has("credential") || body.optString("credential") == credential)) "armed" else "unarmed")
                        "execute" -> {
                            submissions++
                            status = if (body.length() == 1 && body.optString("credential") == credential &&
                                !headers.containsKey("authorization")) executeStatus else 403
                            reply.put("state", if (status == 200) "complete" else "pending")
                        }
                        else -> status = 404
                    }
                    val bytes = reply.toString().encodeToByteArray()
                    val out = socket.getOutputStream()
                    out.write("HTTP/1.1 $status Test\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(bytes)
                }
            } catch (e: SocketException) { if (!server.isClosed) throw e }
        }
    }
    override fun close() { server.close(); executor.shutdownNow() }
}
