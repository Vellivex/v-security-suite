package com.vellivex.messenger

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerContactDirectoryUiTest {
    @get:Rule val compose = createComposeRule()
    private val owner = "@vx_" + "a".repeat(32) + ":example.test"
    private val peer = "@vx_" + "b".repeat(32) + ":example.test"

    @Test fun noLookupWhileTypingAndNoInviteBeforeIdentityConfirmation() {
        var contact by mutableStateOf("")
        var lookups = 0
        var invites = 0
        compose.setContent { VxTheme {
            ContactLookupDialog(contact, false, { contact = it }, {}, { error("No ID fallback") }, {},
                lookup = {
                    lookups++
                    DirectoryResult.Ready(ReviewedContact(owner, "test", it, peer, null))
                }, confirm = {
                    assertEquals(peer, it.peer)
                    invites++
                    DirectoryResult.Failed(DirectoryProblem.Missing)
                })
        } }
        compose.onNode(hasSetTextAction()).performTextReplacement("@Kit_27")
        compose.runOnIdle { assertEquals(0, lookups) }
        compose.onNodeWithText("Look up").performClick()
        compose.onNodeWithText(peer).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, lookups); assertEquals(0, invites) }
        compose.onNodeWithText("Send invitation").assertIsNotEnabled()
        compose.onNodeWithText("I checked this contact ID").performScrollTo().performClick()
        compose.onNodeWithText("Send invitation").performClick()
        compose.runOnIdle { assertEquals(1, invites) }
        compose.onNodeWithText(peer).assertDoesNotExist()
        compose.onNodeWithText(DirectoryProblem.Missing.explanation).performScrollTo().assertIsDisplayed()
    }

    @Test fun openingARevocableInvitationNeverSubmitsTheTokenAndAnOldServiceLeavesTheIdFlowAvailable() {
        val link = ContactInvite("https://chat.example.test", "A".repeat(43)).url()
        var requests = 0
        compose.setContent { VxTheme {
            ContactLookupDialog(link, true, {}, {}, { error("No ID fallback") }, {},
                lookup = { requests++; DirectoryResult.Failed(DirectoryProblem.Unsupported) },
                confirm = { error("No invitation") })
        } }
        compose.onNodeWithText(link).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, requests) }
        compose.onNodeWithText("Look up").performClick()
        compose.onNodeWithText(DirectoryProblem.Unsupported.explanation).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Send invitation").assertDoesNotExist()
    }

    @Test fun changingAUsernameRequiresReviewAndAConflictRequiresARefresh() {
        val changes = mutableListOf<ContactChange>()
        compose.setContent { VxTheme {
            ContactSettingsDialog(owner, request = { change ->
                if (change == null) DirectoryResult.Ready(ContactSettings(owner, null, false, 7))
                else { changes += change; DirectoryResult.Failed(DirectoryProblem.Changed) }
            }, close = {})
        } }
        compose.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("Kit_27")
        compose.onNodeWithText("Save username").performScrollTo().performClick()
        compose.onNodeWithText("Use @kit_27?").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, changes.size) }
        compose.onNodeWithText("Save username").performClick()
        compose.runOnIdle { assertEquals("kit_27", changes.single().name); assertEquals(7L, changes.single().before.revision) }
        compose.onNodeWithText(DirectoryProblem.Changed.explanation).assertIsDisplayed()
        compose.onNodeWithText("Save username").assertDoesNotExist()
        compose.onNodeWithText("Refresh").performClick()
        compose.onNodeWithText("Save username").performScrollTo().assertIsDisplayed()
    }
}
