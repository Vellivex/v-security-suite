package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// No camera, account, backend, repository or saved decisions. Exercise the same
// composables as the inbox and the secure code dialog at a narrow width.
@RunWith(AndroidJUnit4::class)
class MessengerIdentityReviewUiTest {
    @get:Rule val compose = createComposeRule()
    private val owner = "@owner:example.test"
    private val contact = "@contact:example.test"
    private val room = MessengerRoom("!chat:example.test", "Shared name", contact,
        MessengerMembership.Joined, encrypted = true, peerVerified = true,
        contactKeyRevision = ContactKeyRevision("local-one"))
    private fun key(seed: Int) = Base64.getEncoder().withoutPadding()
        .encodeToString(ByteArray(32) { (seed + it).toByte() })
    private val code = MessengerContactCode.from(owner, key(1), contact, key(2))

    private fun present(content: @Composable () -> Unit) {
        compose.setContent { VxTheme {
            Column(Modifier.width(240.dp).verticalScroll(rememberScrollState())) { content() }
        } }
    }

    @Test fun reviewFilterShowsFirstUseEvenWhenEncryptionIsReadyAndNeverOpensTheChatByItself() {
        val first = room.copy(firstContact = true, automaticContactCheck = true, automaticReady = true, unread = true)
        val known = room.copy(id = "!other:example.test", peerId = "@known:example.test")
        var state by mutableStateOf(MessengerState(userId = owner, recovery = MessengerRecovery.Ready,
            connection = MessengerConnection.Synced, rooms = listOf(known, first)))
        var opened: MessengerRoom? = null
        compose.setContent { VxTheme {
            ContactChecksDialog(state, owner, open = { opened = it }, close = {})
        } }
        fun reveal(text: String) {
            compose.onNodeWithTag("contact-review-rows").performScrollToNode(hasText(text))
            compose.onNodeWithText(text).assertIsDisplayed()
        }
        reveal("1 chat needs review")
        reveal("Needs review (1)")
        compose.onNodeWithText("Needs review (1)").performClick()
        reveal("Identity not confirmed")
        compose.onNodeWithText("@known:example.test").assertDoesNotExist()
        val changed = first.copy(contactKeyChanged = true)
        compose.runOnIdle {
            assertEquals(null, opened)
            state = state.copy(rooms = listOf(known, changed))
        }
        reveal("Sending paused in 1 chat")
        reveal("Contact key changed")
        compose.onNodeWithText("Contact key changed").performClick()
        compose.runOnIdle { assertEquals(changed, opened) }
    }

    @Test fun everyLineMustBeOpenedAndSwitchingBackFromQrClearsProgress() {
        var confirmed = false
        present {
            ContactCodeReview(room, code, null, false, scan = {}, retry = {},
                confirm = { confirmed = it }, save = {})
        }
        fun tap(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
        tap("Compare lines")
        val next = compose.onNodeWithText("I compared all four lines")
        next.performScrollTo().assertIsNotEnabled()
        for (index in listOf(1, 2, 2, 3)) tap("Line $index")
        next.performScrollTo().assertIsNotEnabled()
        tap("Line 4")
        next.performScrollTo().assertIsEnabled()
        tap("QR code")
        tap("Compare lines")
        next.performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(false, confirmed) }
    }

    @Test fun newKeyRequiresInPersonConfirmationAndASecondChangeClearsIt() {
        var target by mutableStateOf(room.copy(contactComparison = ContactComparison.Changed))
        var saved = 0
        present {
            ContactCodeReview(target, code, ContactCodeResult.Match, true, scan = {}, retry = {},
                confirm = {}, save = { saved++ })
        }
        val next = compose.onNodeWithText("Codes match, remember on this phone")
        val acknowledge = compose.onNodeWithText(ContactComparisonPrompt.Changed.label)
        next.performScrollTo().assertIsNotEnabled()
        acknowledge.performScrollTo().performClick()
        next.performScrollTo().assertIsEnabled()
        compose.runOnIdle { target = target.copy(contactKeyRevision = ContactKeyRevision("local-two")) }
        next.performScrollTo().assertIsNotEnabled()
        acknowledge.performScrollTo().performClick()
        next.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, saved) }
    }

    @Test fun retryingAfterAMismatchNeverSilentlyAllowsSaving() {
        var saved = 0
        var target by mutableStateOf(room)
        present {
            ContactCodeReview(target, code, ContactCodeResult.Match, true, scan = {}, retry = {},
                confirm = {}, save = { saved++ }, afterMismatch = true)
        }
        val next = compose.onNodeWithText("Codes match, remember on this phone")
        next.performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText(ContactComparisonPrompt.Mismatch.label).performScrollTo().performClick()
        next.performScrollTo().assertIsEnabled()
        compose.runOnIdle { target = target.copy(contactComparison = ContactComparison.Unavailable) }
        next.assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, saved) }
    }
}
