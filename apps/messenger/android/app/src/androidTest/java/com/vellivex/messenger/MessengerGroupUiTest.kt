package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerGroupUiTest {
    @get:Rule val compose = createComposeRule()

    private val self = "@own:example.test"
    private val alice = "@alice:example.test"
    private val bob = "@bob:example.test"
    private val cara = "@cara:example.test"

    private fun contact(id: String, verified: Boolean = true) = MessengerRoom(
        "!dm-${id.substringBefore(':').drop(1)}:example.test", id.substringBefore(':').drop(1), id,
        MessengerMembership.Joined, encrypted = true, peerVerified = verified, contactKeyRevision = ContactKeyRevision("key-$id"),
    )

    private val group get() = MessengerRoom("!group:example.test", "Fixture group", null, MessengerMembership.Joined,
        encrypted = true, peerVerified = false, isGroup = true, members = listOf(
            MessengerGroupMember(self, MessengerMembership.Joined, true),
            MessengerGroupMember(alice, MessengerMembership.Joined, true),
            MessengerGroupMember(bob, MessengerMembership.Invited, false),
        ))

    @Test
    fun oldServerGroupOnlyAllowsExitAfterReviewAndConfirmation() {
        val enrollment = OldGroupEnrollment(self,group.id,group.title,1_700_000_000_000L,"join","session")
        var online by mutableStateOf(false)
        var exited: OldGroupEnrollment? = null
        compose.setContent { MaterialTheme {
            OldGroupExitDialog(self, online, load = { listOf(enrollment, enrollment.copy(account = bob, name = "Other account")) },
                leave = { exited = it; true }, close = {})
        } }
        compose.onNodeWithText("Reconnect to check memberships.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Review exit").assertDoesNotExist()
        compose.runOnIdle { online = true }
        compose.onNodeWithText("Other account").assertDoesNotExist()
        compose.onNodeWithText("Send").assertDoesNotExist()
        compose.onNodeWithText("Join").assertDoesNotExist()
        compose.onNodeWithText("Leave group").assertDoesNotExist()
        compose.onNodeWithText("Review exit").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertNull(exited) }
        compose.onNodeWithText("Review exit").performScrollTo().performClick()
        compose.onNodeWithText("Leave group").assertIsEnabled().performClick()
        compose.onNodeWithText("You left the older group.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Review exit").assertDoesNotExist()
        compose.runOnIdle { assertEquals(enrollment, exited) }
    }

    @Test
    fun callRequestQrRequiresAnExplicitGestureAndLiveVerification() {
        val host = "@" + "verified".repeat(6) + ":example.test"
        val url = GroupLink(host, "R".repeat(32), System.currentTimeMillis() + CALL_REQUEST_LIFETIME).url()
        val image = renderContactCode(url)
        val link = try {
            assertNull(readContactQr(image))
            checkNotNull(parseGroupLink(checkNotNull(readContactQr(image, 448))))
        } finally { image.recycle() }
        assertEquals(url, link.url())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = MatrixRepository(context, "call-request-ui")
        val direct = contact(host).copy(contactKeyRevision = ContactKeyRevision("host"))
        var current by mutableStateOf(MessengerState(userId = self, recovery = MessengerRecovery.Ready,
            connection = MessengerConnection.Offline, rooms = listOf(direct)))
        var closed = false
        try {
            compose.setContent { MaterialTheme {
                GroupRequestDialog(link, current, repository, openDirect = null, close = { closed = true })
            } }
            compose.onNodeWithText("Request a three-person call").assertIsDisplayed()
            compose.onNodeWithText("Request call group").assertIsNotEnabled()
            compose.runOnIdle { current = current.copy(connection = MessengerConnection.Synced) }
            compose.onNodeWithText("Request call group").assertIsEnabled()
            compose.onNodeWithText("Join").assertDoesNotExist()
            compose.runOnIdle {
                assertNull(repository.state.value.error)
                assertNull(repository.incomingCall.value)
                assertNull(repository.incomingGroupCall.value)
                current = current.copy(rooms = listOf(direct.copy(contactKeyChanged = true)))
            }
            compose.onNodeWithText("Request call group").assertDoesNotExist()
            compose.onNodeWithText("Done").performClick()
            compose.runOnIdle { assertEquals(true, closed) }
        } finally { kotlinx.coroutines.runBlocking { repository.close() } }
    }

    @Test
    fun createRequiresANameAndTwoDistinctCurrentlyVerifiedContacts() {
        var contacts by mutableStateOf(listOf(contact(alice), contact(alice).copy(id = "!duplicate:example.test"),
            contact(bob), contact(cara, false), contact(self), group))
        var submission: Pair<String, List<String>>? = null
        compose.setContent { MaterialTheme {
            NewGroupDialog(MessengerState(userId = self, rooms = contacts), creating = false, close = {},
                create = { name, invitees -> submission = name to invitees.map { it.id } })
        } }
        compose.onNodeWithText(cara).assertDoesNotExist()
        compose.onNodeWithText(self).assertDoesNotExist()
        compose.onNodeWithText(group.title).assertDoesNotExist()
        compose.onNodeWithText(alice).performScrollTo().performClick()
        compose.onNodeWithText("Review invitations").assertIsNotEnabled()
        val search = compose.onNode(hasSetTextAction() and hasText("Search contacts"))
        search.performScrollTo().assertIsDisplayed().performTextReplacement("bob")
        compose.onNodeWithText(alice).assertDoesNotExist()
        compose.onNodeWithText(bob).performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Review invitations").assertIsNotEnabled()
        compose.onNode(hasSetTextAction() and hasText("Group name")).performScrollTo().assertIsDisplayed()
            .performTextReplacement("  Weekend  ")
        compose.onNodeWithText("Review invitations").assertIsEnabled().performClick()
        compose.onNodeWithText(alice).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(bob).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Create group").assertIsEnabled()
        compose.runOnIdle { assertNull(submission) }
        compose.runOnIdle { contacts = listOf(contact(alice), contact(bob, false)) }
        compose.onNodeWithText("Create group").assertDoesNotExist()
        compose.onNodeWithText("Review invitations").assertIsNotEnabled()
        compose.runOnIdle { contacts = listOf(contact(alice), contact(bob)) }
        compose.onNodeWithText("Review invitations").assertIsNotEnabled()
        compose.onNodeWithText(bob).performScrollTo().performClick()
        compose.onNodeWithText("Review invitations").performClick()
        compose.onNodeWithText("Edit group").performClick()
        compose.onNodeWithText(alice).assertDoesNotExist()
        compose.onNodeWithText("Review invitations").performClick()
        compose.onNodeWithText("Create group").performClick()
        compose.runOnIdle { assertEquals("Weekend" to listOf(alice, bob), submission) }
    }

    @Test
    fun messageStatusSeparatesArrivalFromReadAndClosesOnMembershipChange() {
        var current by mutableStateOf(group.copy(peerVerified = true, canReadHistory = true, members =
            listOf(self, alice, bob).mapIndexed { i, user -> MessengerGroupMember(user, MessengerMembership.Joined, true, "\$join$i") }))
        val message = MessengerMessage("\$sent", self, "Check status", 1L, true, MessengerDelivery.Sent,
            groupDeliveredTo = setOf(alice))
        var activity by mutableStateOf(chatReadStatus(0, listOf(message), mapOf(bob to setOf(message.id)),
            current.activityPeers(self)))
        compose.setContent { MaterialTheme {
            GroupReceiptCaption(self, current, message, activity, true, "Status", MaterialTheme.colorScheme.primary)
        } }
        compose.onNodeWithText("Status").performClick()
        compose.onNodeWithText("Message status").assertIsDisplayed()
        // As the dialog takes focus the original active visit stops.
        compose.runOnIdle { activity = ChatActivityStatus() }
        compose.onNodeWithText("Read by 1").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(bob).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Delivered to 1").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(alice).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(self).assertDoesNotExist()
        compose.runOnIdle { current = current.copy(members = current.members.dropLast(1)) }
        compose.onNodeWithText("Message status").assertDoesNotExist()
        compose.onNodeWithText(bob).assertDoesNotExist()
    }

    @Test
    fun groupMessagesIdentifySenderAndRosterOffersVerificationForUnverifiedContact() {
        val room = group
        val state = MessengerState(userId = self, recovery = MessengerRecovery.Ready, connection = MessengerConnection.Synced,
            rooms = listOf(room, contact(bob, false)), selectedRoomId = room.id,
            messages = listOf(MessengerMessage("event", alice, "Hello group", 1L, false, MessengerDelivery.Received)))
        var direct: String? = null
        compose.setContent { MaterialTheme {
            Chat(state, {}, { _, _ -> }, {}, {}, {}, openDirect = { direct = it })
        } }
        compose.onNodeWithText(alice).assertIsDisplayed()
        compose.onNodeWithText("Write a message").assertDoesNotExist()
        compose.onNodeWithText("Members").performClick()
        compose.onNodeWithText("Invited · Unverified").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Add member").assertDoesNotExist()
        compose.onNodeWithText("Open direct conversation").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(bob, direct) }
    }

    @Test
    fun authorizedMemberCanOnlyInviteVerifiedContactsOutsideTheRoster() {
        val room = group.copy(canInvite = true)
        var state by mutableStateOf(MessengerState(userId = self, rooms = listOf(room, contact(alice), contact(bob),
            contact(cara).copy(contactKeyRevision = ContactKeyRevision("original")), contact("@unverified:example.test", false))))
        var invited: String? = null
        compose.setContent { MaterialTheme {
            GroupMembersDialog(room, state, close = {}, direct = {}, leave = {}, invite = { selected, complete ->
                assertEquals(groupInviteContacts(state).single(), selected)
                invited = selected.id
                complete(true)
            })
        } }
        compose.onNodeWithText("Add member").performClick()
        compose.onNodeWithText("Send invitation").assertIsNotEnabled()
        compose.onNodeWithText(alice).assertDoesNotExist()
        compose.onNodeWithText(bob).assertDoesNotExist()
        compose.onNodeWithText("@unverified:example.test").assertDoesNotExist()
        compose.onNodeWithText(cara).performScrollTo().performClick()
        compose.onNodeWithText("Send invitation").assertIsEnabled()
        compose.runOnIdle {
            state = state.copy(rooms = listOf(room, contact(cara).copy(contactKeyRevision = ContactKeyRevision("replacement"))))
        }
        compose.onNodeWithText("Send invitation").assertIsNotEnabled()
        compose.runOnIdle { assertNull(invited) }
        compose.onNodeWithText(cara).performScrollTo().performClick()
        compose.onNodeWithText("Send invitation").performClick()
        compose.runOnIdle { assertEquals(cara, invited) }
        compose.onNodeWithText("Invitation sent to $cara.").assertIsDisplayed()
    }

    @Test
    fun groupQrAndSharingRequireAGestureAndFreshCheckForEachLink() {
        var current by mutableStateOf(GroupLinkStatus(GroupLink(self, "G".repeat(32)).url(), System.currentTimeMillis() + 120_000))
        var allowed = false
        var checks = 0
        var shared = 0
        compose.setContent { MaterialTheme {
            Column { GroupLinkSharing(current, true, recheck = { checks++; allowed }) { shared++ } }
        } }
        val qr = "Scan to request a group invitation"
        compose.onNodeWithContentDescription(qr).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, checks) }
        compose.onNodeWithText("Show QR code").performClick()
        compose.onNodeWithContentDescription(qr).assertDoesNotExist()
        compose.onNodeWithText("Share link").performClick()
        compose.runOnIdle { assertEquals(2, checks); assertEquals(0, shared); allowed = true }
        compose.onNodeWithText("Show QR code").performClick()
        compose.onNodeWithContentDescription(qr).assertIsDisplayed()
        compose.runOnIdle { current = current.copy(url = GroupLink(self, "R".repeat(32)).url()) }
        compose.onNodeWithContentDescription(qr).assertDoesNotExist()
        compose.onNodeWithText("Show QR code").performClick()
        compose.onNodeWithText("Hide QR code").performClick()
        compose.onNodeWithContentDescription(qr).assertDoesNotExist()
        compose.onNodeWithText("Show QR code").performClick()
        compose.onNodeWithContentDescription(qr).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(60_100L)
        compose.onNodeWithContentDescription(qr).assertDoesNotExist()
        compose.onNodeWithText("Share link").performClick()
        compose.runOnIdle { assertEquals(6, checks); assertEquals(1, shared) }
    }

    @Test
    fun aDelayedCheckCannotShareAReplacedLink() {
        val check = kotlinx.coroutines.CompletableDeferred<Boolean>()
        var current by mutableStateOf(GroupLinkStatus(GroupLink(self, "G".repeat(32)).url(), System.currentTimeMillis() + 120_000))
        var shared = 0
        compose.setContent { MaterialTheme {
            Column { GroupLinkSharing(current, true, recheck = { check.await() }) { shared++ } }
        } }
        compose.onNodeWithText("Share link").performClick()
        compose.onNodeWithText("Share link").assertIsNotEnabled()
        compose.runOnIdle { current = current.copy(url = GroupLink(self, "R".repeat(32)).url()) }
        compose.onNodeWithText("Share link").assertIsEnabled()
        compose.runOnIdle { check.complete(true) }
        compose.runOnIdle { assertEquals(0, shared) }
    }

    @Test
    fun filtersFindPeopleBeyondTheFirstPageAndDropAnInvitationThatHasBeenAccepted() {
        val joined = (1..98).map {
            MessengerGroupMember("@member$it:example.test", MessengerMembership.Joined, true, label = "Seat $it")
        }
        var last by mutableStateOf(MessengerGroupMember(cara, MessengerMembership.Invited, false))
        compose.setContent { VxTheme {
            val roster = listOf(MessengerGroupMember(self, MessengerMembership.Joined, true)) + joined + last
            GroupMembersDialog(group.copy(members = roster, canReadHistory = true), MessengerState(userId = self),
                close = {}, direct = {}, leave = {}, invite = { _, _ -> })
        } }
        val search = compose.onNode(hasSetTextAction() and hasText("Find by ID or label"))
        search.performScrollTo().performTextReplacement("seat 98")
        compose.onNodeWithText("@member98:example.test").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(self).assertDoesNotExist()
        search.performScrollTo().performTextReplacement("")
        compose.onNodeWithText("Invited · 1").performScrollTo().performClick()
        compose.onNodeWithText(cara).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { last = last.copy(membership = MessengerMembership.Joined, verified = true) }
        compose.onNodeWithText(cara).assertDoesNotExist()
        compose.onNodeWithText("Show all members").performScrollTo().performClick()
        compose.onNodeWithText(self).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun adminDirectoryReviewsPendingInvitesAndHonoursBusyState() {
        var chosen: GroupChange? = null
        var busy by mutableStateOf(true)
        val permissions = GroupPermissions(org.json.JSONObject().put("kick", 50), setOf(self))
        val details = GroupDetails(group.id, self, permissions, "test", "", group.members)
        compose.setContent { VxTheme {
            GroupRolesDialog(details, GroupRosterFilter.Invited, paused = false, busy = busy, select = { chosen = it }, close = {})
        } }
        compose.onNodeWithText(alice).assertDoesNotExist()
        compose.onNodeWithText(bob).performScrollTo().assertIsDisplayed()
        val revoke = compose.onNodeWithText("Withdraw invitation")
        revoke.performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { busy = false }
        revoke.performClick()
        compose.runOnIdle { assertEquals(GroupChange(GroupEdit.Remove, bob), chosen) }
    }

    @Test
    fun lastPendingInvitationFillsTheHundredthPlaceAndDecliningFreesIt() {
        val joined = (1..98).map { MessengerGroupMember("@joined$it:example.test", MessengerMembership.Joined, true) }
        val roster = listOf(MessengerGroupMember(self, MessengerMembership.Joined, true)) + joined
        var members by mutableStateOf(roster)
        compose.setContent { MaterialTheme {
            GroupMembersDialog(group.copy(members = members, canInvite = true, canReadHistory = true),
                MessengerState(userId = self), close = {}, direct = {}, leave = {}, invite = { _, _ -> })
        } }
        compose.onNodeWithText("Add member").assertIsEnabled()
        compose.runOnIdle { members = roster + MessengerGroupMember(cara, MessengerMembership.Invited, true) }
        compose.onNodeWithText("100 of 100 places used, including pending invitations.").assertIsDisplayed()
        compose.onNodeWithText("Add member").assertDoesNotExist()
        compose.runOnIdle { members = roster }
        compose.onNodeWithText("Add member").assertIsEnabled()
    }
}
