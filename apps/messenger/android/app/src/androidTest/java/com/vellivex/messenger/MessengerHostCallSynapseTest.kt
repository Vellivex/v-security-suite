package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Requires the loopback Synapse and mailbox. No conference service or media permissions. */
@RunWith(AndroidJUnit4::class)
class MessengerHostCallSynapseTest {
    private val MatrixRepository.userId: String get() = checkNotNull(state.value.userId)

    private suspend fun MatrixRepository.await(label: String, matches: (MessengerState) -> Boolean): MessengerState =
        checkNotNull(withTimeoutOrNull(60_000) { state.first(matches) }) { "Timed out waiting for $label" }

    @Test
    fun hostApprovalCreatesOnlyFreshInvitationsAndNeverJoinsEitherGuest() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val run = UUID.randomUUID().toString().take(14)
        val names = listOf("host", "first", "guest").map { "host-$run-$it" }
        val clients = names.map { MatrixRepository(context, it) }
        val (host, companion, applicant) = clients
        try {
            for ((index, client) in clients.withIndex()) {
                fixture.signIn(client, "${names[index]}@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
                client.await("recovery readiness") { it.recovery == MessengerRecovery.Ready }
            }
            val first = directRoom(host, companion)
            val second = directRoom(host, applicant)
            // Leave the host on the applicant's chat for the incoming encrypted request.
            // Neither guest should have to compare codes to use the pinned first contact.
            for ((guest, room) in listOf(companion to first, applicant to second)) {
                assertTrue(host.openRoom(room))
                assertTrue(guest.openRoom(room))
                awaitAutomaticContact(host, room)
                awaitAutomaticContact(guest, room)
            }
            val selected = host.state.value.rooms.single { it.id == first }
            assertTrue(selected.firstContact && selected.callRequestBinding(host.userId) != null)
            assertNull("A stale contact key could issue a call link",
                host.callRequestStatus(host.userId, GroupLinkAction.CreateOnce,
                    selected.copy(contactKeyRevision = ContactKeyRevision("obsolete"))))
            assertEquals(GroupLinkStatus(), host.callRequestStatus(host.userId, GroupLinkAction.Read))
            val record = checkNotNull(MessengerSessionStore(context, names.first()).read())
            val token = record.session.accessToken
            record.storeKey.fill(0)
            suspend fun requestLink(): GroupLink {
                val status = checkNotNull(host.callRequestStatus(host.userId, GroupLinkAction.CreateOnce, selected))
                assertTrue(status.once)
                assertEquals(status, host.callRequestStatus(host.userId, GroupLinkAction.Read))
                val link = checkNotNull(parseGroupLink(status.url))
                assertEquals(host.userId, link.owner)
                assertEquals(status.expires, link.callExpires)
                assertNull(MessengerCallLink.parse(status.url))
                return link
            }
            suspend fun request(link: GroupLink): GroupReview {
                assertTrue(applicant.requestGroupInvite(link, second, applicant.userId))
                val event = host.await("encrypted request on the host's direct chat") { state ->
                    state.messages.any { it.groupRequest?.code == link.code }
                }.messages.single { it.groupRequest?.code == link.code }
                assertTrue(event.automaticProtected)
                assertTrue(clients.all { it.state.value.verification == null })
                val raw = fixture.readEvent(token, second, event.id)
                assertEquals("m.room.encrypted", raw.getString("type"))
                assertFalse(raw.toString().contains(link.code))
                assertFalse(raw.toString().contains(GROUP_REQUEST_FIELD))
                val review = checkNotNull(host.reviewGroupRequest(event.id))
                assertEquals(companion.userId, review.callCompanion)
                assertEquals(applicant.userId, review.applicant)
                assertTrue(clients.all { client -> client.state.value.rooms.none { it.isGroup } })
                return review
            }
            val initial = requestLink()
            assertFalse(companion.requestGroupInvite(initial, first, applicant.userId))
            assertFalse(applicant.requestGroupInvite(GroupLink(host.userId, initial.code, System.currentTimeMillis() - 60_000L), second))
            val stale = request(initial)
            assertEquals(GroupLinkStatus(), host.callRequestStatus(host.userId, GroupLinkAction.Revoke))
            assertFalse(host.decideGroupRequest(stale, true))
            val replacement = requestLink()
            assertNotEquals(initial.code, replacement.code)
            val current = request(replacement)
            assertFalse(host.decideGroupRequest(current.copy(callCompanion = applicant.userId), true))
            assertTrue(host.decideGroupRequest(current, true))
            assertFalse(host.decideGroupRequest(current, true))
            assertEquals(GroupLinkStatus(), host.callRequestStatus(host.userId, GroupLinkAction.Read))
            val group = host.await("one fresh encrypted group") { state ->
                state.rooms.count { it.isGroup && it.encrypted } == 1
            }.rooms.single { it.isGroup }.id
            assertNotEquals(first, group)
            assertNotEquals(second, group)
            for (guest in listOf(companion, applicant)) {
                guest.await("separate group consent") { state ->
                    state.rooms.any { it.id == group && it.isGroup && it.encrypted &&
                        it.membership == MessengerMembership.Invited && it.title == PRIVATE_GROUP_NAME }
                }
                assertFalse(fixture.isJoined(token, group, guest.userId))
                assertNull(guest.incomingCall.value)
                assertNull(guest.incomingGroupCall.value)
                assertNull(guest.checkedGroupCallRoom(group))
            }
            assertTrue(applicant.declineInvitation(group))
            assertFalse(fixture.isJoined(token, group, applicant.userId))
        } finally {
            for ((index, client) in clients.withIndex()) {
                client.close()
                MessengerSessionStore(context, names[index]).clear()
            }
        }
    }
}
