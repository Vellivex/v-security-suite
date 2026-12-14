package com.vellivex.messenger

import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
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
    private val closureChecks = mutableListOf<Boolean>()
    private val mailbox = "tester@example.test"
    private val file = File(context.noBackupFilesDir, "messenger-erasure-$namespace")
    private val user = "@fixture:example.test"
    private val normal = "314159"
    private val emergency = "271828"
    private val lock = MessengerAppLockStore(context, namespace)
    private val issuer = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private var now = 1000L
    private fun access() = MessengerHardenedAccess(context, namespace, { now }) { issuer.public.encoded }
    private fun journal() = MessengerErasure(context, namespace, access(), { replace -> closureChecks += replace }) { phase, _ -> queued += phase }

    private fun receipt(subject: String = user): String {
        val encode = Base64.getUrlEncoder().withoutPadding()
        val payload = "${HardenedReceipt.SKU}\n$subject\n$now\n${now + 3600}".encodeToByteArray()
        val prefix = "VXH1." + encode.encodeToString(payload)
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(issuer.private)
            update(prefix.encodeToByteArray())
        }.sign()
        return prefix + "." + encode.encodeToString(signature)
    }

    private fun signIn(origin: String, device: String = "SYNTHETIC", entitled: Boolean = true, id: String = user) {
        val s = Session(accessToken = "synthetic-session-only", refreshToken = null,
            userId = id, deviceId = device, homeserverUrl = origin, oauthData = null,
            slidingSyncVersion = SlidingSyncVersion.NATIVE)
        val record = sessions.newSession(s)
        try {
            sessions.write(record)
            File(sessions.sdkDirectory(record), "matrix-sdk-crypto.sqlite3").writeBytes(byteArrayOf(1))
            if (entitled) assertTrue(access().accept(id, receipt(id)))
        } finally { record.storeKey.fill(0) }
        if (!lock.enabled) assertTrue(lock.enroll(normal))
    }

    @After fun cleanup() {
        sessions.clear()
        assertTrue(lock.clearAfterEmergencyHandoff())
        ErasureTicketFile(context, namespace, closureDraft = true).clearClosureDraft()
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

        assertThrows(MessengerFailure::class.java) { client.beginErase() }
        assertTrue(lock.setEmergencyPin(normal, emergency, emergency))
        assertEquals(MessengerUnlockResult.Unlocked, client.unlock(normal))
        assertEquals(MessengerUnlockResult.Emergency, client.unlock(emergency))
        now += 4000
        sessions.clear()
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

                assertTrue(lock.setEmergencyPin(normal, emergency, emergency))
                assertEquals(MessengerUnlockResult.Emergency, client.unlock(emergency))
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

    @Test fun freeCannotEnrollAndDormantLegacyPinCannotUnlockEraseOrChangeSettings() = ErasureProbe().use { probe ->
        signIn(probe.url, entitled = false)
        val client = journal()
        assertThrows(MessengerFailure::class.java) { client.beginEnrollment(mailbox) }
        assertEquals(ErasurePhase.Off, client.phase())
        assertEquals(MessengerUnlockResult.Unlocked, client.unlock(normal))
        assertTrue(access().accept(user, receipt()))
        val challenge = client.beginEnrollment(mailbox)
        now += 3600
        assertThrows(MessengerFailure::class.java) { client.finishEnrollment(challenge, "12345678") }
        assertTrue(access().accept(user, receipt()))
        client.finishEnrollment(challenge, "12345678")
        assertTrue(lock.setEmergencyPin(normal, emergency, emergency))
        probe.hardenedState = "available"
        assertEquals("available", access().refresh(user).state)
        assertNull(access().validUntil(user))
        assertEquals(MessengerUnlockResult.Denied, client.unlock(emergency))
        assertFalse(lock.setBiometricEnabled(emergency, true))
        assertEquals(MessengerUnlockResult.Unlocked, client.unlock(normal))
        assertFalse(lock.emergencyPending)
        assertTrue(queued.isEmpty())
        assertEquals(0, probe.submissions)
        val revoke = client.beginRevocation(mailbox)
        client.finishRevocation(revoke, "12345678")
        assertTrue(lock.removeEmergencyPin(normal))
        assertTrue(lock.disable(normal))
    }

    @Test fun voluntaryClosureNeedsOnlineConsentAndRecoversALostConfirmationWithoutEmergencyAccess() = ErasureProbe().use { probe ->
        signIn(probe.url, entitled = false)
        assertTrue(lock.disable(normal))
        val client = journal()
        val challenge = client.requestVoluntaryClosure(user, mailbox)
        assertFalse(checkNotNull(journal().voluntarySetup(user)).submitted)
        assertEquals(ErasurePhase.Off, client.phase())
        assertThrows(MessengerFailure::class.java) { client.confirmVoluntaryClosure(user, challenge, "00000000") }
        assertEquals(ErasurePhase.Off, client.phase())
        assertFalse(lock.emergencyPending)
        assertTrue(queued.isEmpty())
        probe.loseReply = true
        journal().confirmVoluntaryClosure(user, challenge, "12345678")
        assertEquals(ErasurePhase.LocalPurgeRequired, journal().phase())
        assertTrue(client.isVoluntaryClosure())
        sessions.clear()
        client.localPurgeCompleted()
        assertTrue(client.submitPending())
        assertEquals(ErasurePhase.Completed, journal().phase())
        assertTrue(journal().isVoluntaryClosure())
        journal().dismissCompleted()
        assertEquals(ErasurePhase.Off, client.phase())
    }

    @Test fun uploadRemovalNeedsItsOwnChallengeAndKeepsItsScopeAfterReopen() = ErasureProbe().use { probe ->
        signIn(probe.url, entitled = false)
        val client = journal()
        assertFalse(client.uploadErasurePreview(user))
        probe.uploadPreview = true
        assertTrue(client.uploadErasurePreview(user))
        val ordinary = client.requestVoluntaryClosure(user, mailbox)
        val uploads = client.requestVoluntaryClosure(user, mailbox, removeUploads = true)
        assertFalse(ordinary == uploads)
        assertEquals("close_with_uploads", journal().voluntarySetup(user)?.action)
        assertThrows(MessengerFailure::class.java) { journal().confirmVoluntaryClosure(user, ordinary, "12345678") }
        journal().confirmVoluntaryClosure(user, uploads, "12345678")
        assertEquals("close_with_uploads", probe.confirmedAction)
        assertEquals(ErasurePhase.LocalPurgeRequired, journal().phase())
    }

    @Test fun lostClosureReplyIsReconciledAfterTheDeviceReconnects() = ErasureProbe().use { probe ->
        signIn(probe.url, entitled = false)
        val client = journal()
        val challenge = client.requestVoluntaryClosure(user, mailbox)
        client.resumeVoluntaryClosureCheck()
        assertTrue(closureChecks.isEmpty())
        probe.loseReply = true
        probe.executeStatus = 503
        assertThrows(MessengerFailure::class.java) { client.confirmVoluntaryClosure(user, challenge, "12345678") }
        assertEquals(listOf(true), closureChecks)
        assertEquals(ErasurePhase.Off, client.phase())
        journal().resumeVoluntaryClosureCheck()
        assertEquals(listOf(true, false), closureChecks)
        probe.executeStatus = 200
        assertTrue(journal().reconcileVoluntaryClosure())
        assertEquals(ErasurePhase.LocalPurgeRequired, journal().phase())
        assertTrue(journal().isVoluntaryClosure())
    }

    @Test fun abandonedVoluntaryRequestCanNeverClearAnotherAccountsPhone() = ErasureProbe().use { probe ->
        signIn(probe.url, entitled = false)
        val client = journal()
        val challenge = client.requestVoluntaryClosure(user, mailbox)
        assertThrows(MessengerFailure::class.java) { client.confirmVoluntaryClosure(user, challenge, "00000000") }
        val old = checkNotNull(client.voluntarySetup(user))
        signIn(probe.url, entitled = false, id = "@other:example.test")
        probe.credential = old.credential // The first owner's service processed a delayed confirmation.
        assertTrue(client.reconcileVoluntaryClosure())
        assertEquals(ErasurePhase.Off, client.phase())
        assertTrue(queued.isEmpty())
        assertTrue(sessions.exists())
    }

    @Test fun expiredOfflineReceiptAndChangedAccountCannotActivateStoredPin() = ErasureProbe().use { probe ->
        signIn(probe.url)
        val client = journal()
        client.finishEnrollment(client.beginEnrollment(mailbox), "12345678")
        assertTrue(lock.setEmergencyPin(normal, emergency, emergency))
        now += 3600
        assertEquals(MessengerUnlockResult.Denied, client.unlock(emergency))
        assertEquals(MessengerUnlockResult.Unlocked, client.unlock(normal))
        signIn(probe.url, id = "@other:example.test")
        assertFalse(access().accept("@other:example.test", receipt(user)))
        assertEquals(MessengerUnlockResult.Denied, client.unlock(emergency))
        assertFalse(lock.emergencyPending)
        assertTrue(queued.isEmpty())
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
    @Volatile var hardenedState = "available"
    @Volatile var uploadPreview = false
    @Volatile var confirmedAction = ""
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
                    else if (request.startsWith("POST /_synapse/client/vellivex/hardened/status ")) reply.put("state", hardenedState)
                    else when (route) {
                        "request" -> reply.put("challenge_id", "fixture-${body.getString("action")}")
                        "confirm" -> {
                            val action = body.getString("action")
                            if (body.getString("code") != "12345678") status = 403
                            else {
                                confirmedAction = action
                                credential = if (action == "revoke") "" else body.getString("credential")
                                reply.put("state", when (action) {
                                    "close", "close_with_uploads" -> "pending"
                                    "enroll" -> "armed"
                                    else -> "unarmed"
                                })
                            }
                            if (loseReply) { status = 503; loseReply = false }
                        }
                        "status" -> reply.put("state", if (credential.isNotEmpty() &&
                            (!body.has("credential") || body.optString("credential") == credential)) "armed" else "unarmed")
                            .put("upload_erasure_preview", uploadPreview)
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
