package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerContactCodeReviewTest {
    @get:Rule val compose = createComposeRule()
    private val owner = "@own:example.test"
    private val peer = "@peer:example.test"
    private val room = MessengerRoom("!direct:example.test", "Contact", peer, MessengerMembership.Joined, true, true)
    private fun sample(seed: Int) = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32) { (seed + it).toByte() })
    private val code = MessengerContactCode.from(owner, sample(1), peer, sample(2))

    @Test fun privateGroupComposerKeepsTheReviewedRosterSeparateFromTheDraft() {
        val contacts = listOf(room.copy(contactKeyRevision = ContactKeyRevision("first")),
            room.copy(id = "!second:example.test", peerId = "@second:example.test",
                contactKeyRevision = ContactKeyRevision("second")))
        var chosen by mutableStateOf(emptyList<MessengerRoom>())
        var name by mutableStateOf("")
        var body by mutableStateOf("")
        var expiry by mutableStateOf(ChatExpiry.Day)
        var changed by mutableStateOf(false)
        compose.setContent { VxTheme {
            PrivateGroupComposer(null, emptyList(), name, { name = it }, body, { body = it },
                contacts, chosen, { chosen = it }, expiry, { expiry = it }, changed, false)
        } }
        compose.onNodeWithText("Group name").performTextInput("Friends")
        compose.onNodeWithText("First message").performTextInput("See you soon")
        compose.onNodeWithText("Maximum time · 24 hours").performScrollTo().performClick()
        compose.onNodeWithTag("private-group-composer").performScrollToNode(hasText(peer))
        compose.onNodeWithText(peer).performClick()
        compose.onNodeWithTag("private-group-composer").performScrollToNode(hasText("@second:example.test"))
        compose.onNodeWithText("@second:example.test").performClick()
        compose.runOnIdle {
            assertEquals("Friends", name)
            assertEquals("See you soon", body)
            assertEquals(ChatExpiry.Week, expiry)
            assertEquals(contacts, chosen)
            changed = true
        }
        compose.onNodeWithTag("private-group-composer").performScrollToNode(hasText("A contact changed. Go back and check the members again."))
        compose.onNodeWithText("A contact changed. Go back and check the members again.").assertIsDisplayed()
    }

    @Test fun localMonitoringAndManualComparisonAreDifferentFromContactApproval() {
        var current by mutableStateOf(room.copy(automaticContactCheck = true))
        val local = "This phone checks verified keys locally. You haven’t saved a comparison."
        val manual = "Matches the comparison saved on this phone."
        val approval = "Use Verify contact, or compare and save this exact pair of codes through a trusted channel. A saved match can satisfy Require verified contacts. Device and key warnings still pause sending."
        compose.setContent { VxTheme {
            Column(Modifier.width(240.dp).verticalScroll(rememberScrollState())) {
                ContactCodeReview(current, code, null, false, scan = {}, retry = {}, confirm = {}, save = {})
            }
        } }
        compose.onNodeWithText(local).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(manual).assertDoesNotExist()
        compose.runOnIdle { current = room.copy(contactComparison = ContactComparison.Same, peerVerified = false) }
        compose.onNodeWithText(local).assertDoesNotExist()
        compose.onNodeWithText(manual).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(approval).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { current = room.copy(contactComparison = ContactComparison.Changed, peerVerified = false) }
        compose.onNodeWithText(local).assertDoesNotExist()
        compose.onNodeWithText(manual).assertDoesNotExist()
        compose.onNodeWithText("This phone detected a code change.", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun returningToAnOlderCodeNeedsAnExtraConfirmation() {
        var saved = 0
        compose.setContent { VxTheme {
            Column(Modifier.width(240.dp).verticalScroll(rememberScrollState())) {
                ContactCodeReview(room.copy(contactComparison = ContactComparison.Changed), code,
                    ContactCodeResult.Match, true, scan = {}, retry = {}, confirm = {}, save = { saved++ },
                    revisited = true)
            }
        } }
        compose.onNodeWithText("An older security code has returned.", substring = true).performScrollTo().assertIsDisplayed()
        val save = compose.onNodeWithText("Codes match, remember on this phone")
        save.performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("I confirmed the return to this older code in person").performScrollTo().performClick()
        save.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, saved) }
    }

    @Test fun changingViewsNeverSavesAndAMismatchCannotBeConfirmedManually() {
        var status by mutableStateOf<ContactCodeResult?>(null)
        var confirming by mutableStateOf(false)
        var saved = 0
        compose.setContent { VxTheme {
            Column(Modifier.width(240.dp).verticalScroll(rememberScrollState())) {
                ContactCodeReview(room, code, status, confirming, scan = { status = ContactCodeResult.Match },
                    retry = { status = null }, confirm = { confirming = it }, save = { saved++ })
            }
        } }
        compose.onNodeWithContentDescription("Show this contact code in person").assertIsDisplayed()
        compose.onNodeWithText("Compare lines").performScrollTo().performClick()
        for (line in 1..4) compose.onNodeWithText("Line $line").performScrollTo().performClick()
        compose.onNodeWithText("I compared all four lines").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, saved) }
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.runOnIdle { status = ContactCodeResult.Mismatch }
        compose.onNodeWithText("Compare lines").performScrollTo().performClick()
        compose.onNodeWithText("I compared all four lines").assertDoesNotExist()
        compose.onNodeWithText("Save this comparison").assertDoesNotExist()
        compose.onNodeWithText("Check again").performScrollTo().performClick()
        compose.onNodeWithText("Scan their code").performScrollTo().performClick()
        compose.onNodeWithText("Save this comparison").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, saved) }
        compose.onNodeWithText("Codes match, remember on this phone").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, saved) }
    }

    @Test fun contactChecksLeaveUnreadChatClosedUntilTappedAndHideWhenRecoveryChanges() {
        val changed = room.copy(contactComparison = ContactComparison.Changed, peerVerified = false, unread = true)
        val archive = room.copy(id = "!archive:example.test", peerId = "@archived:example.test", archived = true)
        var state by mutableStateOf(MessengerState(userId = owner, recovery = MessengerRecovery.Ready,
            connection = MessengerConnection.Synced, rooms = listOf(archive, changed)))
        var opened: MessengerRoom? = null
        compose.setContent { VxTheme {
            ContactChecksDialog(state, owner, open = { opened = it }, close = {})
        } }
        compose.onNodeWithText("Contact code changed").assertIsDisplayed()
        compose.onNodeWithText("@archived:example.test").assertDoesNotExist()
        compose.runOnIdle { assertEquals(null, opened) }
        compose.onNodeWithText("Contact code changed").performClick()
        compose.runOnIdle {
            assertEquals(changed, opened)
            state = state.copy(recovery = MessengerRecovery.KeyRequired)
        }
        compose.onNodeWithText(peer).assertDoesNotExist()
        compose.onNodeWithText("Contact checks").assertDoesNotExist()
    }
}
