package com.vellivex.messenger

import java.security.MessageDigest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*

/** Each caller keeps its own Matrix account and keys on its own emulator. The
 * loopback coordinator exchanges only public IDs, SAS digests and milestones. */
internal class ConferenceDevicePeer(
    val role: String,
    private val key: String,
    private val mailbox: LocalSynapseFixture,
    private val progress: (Int) -> Unit,
) {
    init { require(role == "A" || role == "B") }
    lateinit var otherCaller: String
        private set

    private fun post(path: String, value: JSONObject = JSONObject()) =
        mailbox.conferencePeerRequest(role, path, key, value)

    private suspend fun await(path: String, accepted: (JSONObject) -> Boolean): JSONObject = withTimeout(95_000) {
        var reply = mailbox.conferencePeerRequest(role, path, key)
        while (!accepted(reply)) {
            check(!reply.optBoolean("peer_failed")) { "The peer device stopped" }
            delay(250)
            reply = mailbox.conferencePeerRequest(role, path, key)
        }
        reply
    }

    fun arrive(name: String) { post("barrier/$name") }
    fun failed() { post("failure", JSONObject().put("phase", "fresh")) }
    suspend fun awaitArrival(name: String) { await("barrier/$name") { it.optBoolean("ready") } }
    suspend fun barrier(name: String) {
        arrive(name)
        await("barrier/$name") { it.getInt("count") == 2 }
    }

    // The second phase uses a different caller on A. The coordinator only
    // supplies the expected public ID for assertions, never a verification
    // result, device, session, group membership or conference invitation.
    suspend fun privateCaller(local: MatrixRepository) {
        post("value/public-id", JSONObject().put("value",checkNotNull(local.state.value.userId)))
        barrier("private-actors")
        otherCaller = await("peer/public-id") { it.optBoolean("ready") }.getString("value")
    }

    // The comparison result stays on screen until the user taps Done.
    // Dismiss only a finished comparison with the expected contact.
    private suspend fun dismissCompleted(local: MatrixRepository, expected: String) {
        val done = checkNotNull(local.state.value.verification)
        check(done.userId == expected && done.stage == MessengerVerificationStage.Done)
        local.cancelVerification(done)
        check(local.state.value.verification == null)
    }

    suspend fun joinGroup(clients: List<MatrixRepository>): String {
        val caller = clients.first()
        val host = role == "A"
        progress(1)
        if (host) {
            for (guest in clients.drop(1)) {
                verifyPair(caller, guest, directRoom(caller, guest))
                dismissCompleted(caller,checkNotNull(guest.state.value.userId))
                dismissCompleted(guest,checkNotNull(caller.state.value.userId))
            }
        }
        for (round in 0..2) {
            val participant = if (host) clients[round] else caller
            val other = withTimeout(120_000) { verifyRemote(participant, round) }
            if (round == 0) otherCaller = other
            progress(round + 2)
        }
        val room = if (host) {
            val others = clients.drop(1).map { checkNotNull(it.state.value.userId) }
            checkNotNull(caller.createGroup("Conference device fixture", others + otherCaller)).also { roomId ->
                for (guest in clients.drop(1)) {
                    guest.state.first { s -> s.rooms.any { it.id == roomId && it.membership == MessengerMembership.Invited } }
                    assertTrue(guest.joinRoom(roomId))
                }
            }
        } else {
            val groups = caller.state.first { s -> s.rooms.any { it.isGroup && it.membership == MessengerMembership.Invited } }.rooms
            groups.single { it.isGroup && it.membership == MessengerMembership.Invited }.id.also { assertTrue(caller.joinRoom(it)) }
        }
        if (!host) {
            val joined = caller.state.value.selectedRoom
            assertTrue("Joining must expose the encrypted group before opening it",
                joined != null && joined.id == room && joined.encrypted && joined.isGroup &&
                    joined.membership == MessengerMembership.Joined)
        }
        for (participant in clients) assertTrue(participant.openRoom(room))
        caller.state.first { s -> s.permitsConference(room) &&
            s.selectedRoom?.members?.count { it.membership == MessengerMembership.Joined } == 4 }
        barrier("group-joined")
        progress(5)
        return room
    }

    private suspend fun verifyRemote(local: MatrixRepository, round: Int): String {
        post("value/public-id", JSONObject().put("value", checkNotNull(local.state.value.userId)))
        barrier("public-id-$round")
        val other = await("peer/public-id") { it.optBoolean("ready") }.getString("value")
        val room = if (role == "A") checkNotNull(local.createDirectMessage(other)) else {
            val invites = local.state.first { s -> s.rooms.any {
                !it.isGroup && it.encrypted && it.membership == MessengerMembership.Invited
            } }.rooms.filter { !it.isGroup && it.encrypted && it.membership == MessengerMembership.Invited }
            val invited = invites.single { it.peerId == null || it.peerId == other }
            assertTrue(local.joinRoom(invited.id))
            invited.id
        }
        local.state.first { s -> s.rooms.any { it.id == room && it.peerId == other && it.membership == MessengerMembership.Joined } }
        assertTrue(local.openRoom(room))
        barrier("direct-open-$round")
        if (role == "A") local.beginVerification() else {
            local.state.first { it.verification?.let { v -> v.userId == other && v.stage == MessengerVerificationStage.Incoming } == true }
            local.acceptVerification()
        }
        val sas = checkNotNull(local.state.first {
            it.verification?.let { v -> v.userId == other && v.stage == MessengerVerificationStage.Compare } == true
        }.verification)
        val values = if (sas.numbers.size == 3) sas.numbers.map { it.toString() } else sas.symbols
        val kind = if (values.size == 3) "numbers" else "emoji"
        check(values.size == 3 || values.size == 7)
        val digest = MessageDigest.getInstance("SHA-256").digest(values.joinToString("|").toByteArray())
        val comparison = JSONObject().put("kind", kind).put("count", values.size)
            .put("sha256", digest.joinToString("") { "%02x".format(it) })
        post("sas/verify-$round", comparison)
        assertTrue("The two devices showed different verification codes",
            await("sas/verify-$round") { it.optBoolean("ready") }.getBoolean("match"))
        local.confirmVerification()
        local.state.first { it.selectedRoom?.id == room && it.canSend &&
            it.selectedRoom?.firstContact == false && it.verification?.stage == MessengerVerificationStage.Done }
        dismissCompleted(local,other)
        barrier("verified-$round")
        return other
    }
}
