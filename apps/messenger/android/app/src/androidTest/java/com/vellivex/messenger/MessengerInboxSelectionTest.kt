package com.vellivex.messenger

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerInboxSelectionTest {
    @get:Rule val ui = createComposeRule()

    @Test fun selectionRequiresExplicitConfirmationAndNeverOpensAnInvitation() {
        val a = MessengerRoom("!a:t", "Aster", "@a:t", MessengerMembership.Joined, true, true, pinned = true)
        val b = a.copy(id = "!b:t", peerId = "@b:t", title = "Blue", pinned = false, unread = true)
        val invitation = b.copy(id = "!c:t", title = "Cedar", membership = MessengerMembership.Invited)
        val owner = "@me:t"
        var state by mutableStateOf(MessengerState(userId = owner, connection = MessengerConnection.Synced,
            recovery = MessengerRecovery.Ready, rooms = listOf(a, b, invitation)))
        val repo = MatrixRepository(InstrumentationRegistry.getInstrumentation().targetContext,
            "selection-${UUID.randomUUID()}", newSdkClientBuilder = { error("Offline fixture") })
        val inbox = InboxController(owner, repo, PersonalInbox(separateRequests = false)) { error("Unexpected write") }
        var opened = 0
        try {
            ui.setContent {
                VxTheme {
                    CompositionLocalProvider(LocalInbox provides inbox) {
                        Inbox(state, profile = {}, newChat = {}, nearby = {}, open = { opened++ }, refresh = {})
                    }
                }
            }
            ui.onNodeWithText("Aster").performTouchInput { longClick() }
            ui.onNodeWithText("1 selected").assertIsDisplayed()
            ui.onNodeWithText("Cedar").performScrollTo().assertIsNotEnabled()
            ui.onNodeWithText("Select all").performClick()
            ui.onNodeWithText("2 selected").assertIsDisplayed()
            ui.onNodeWithText("Read").performClick()
            ui.onNodeWithText("Mark as read").assertIsEnabled()
            ui.runOnIdle { state = state.copy(rooms = listOf(a, invitation)) }
            ui.onNodeWithText("Mark as read").assertIsNotEnabled()
            ui.onNodeWithText("Cancel").performClick()
            ui.onNodeWithText("1 selected").assertIsDisplayed()
            ui.onNodeWithText("Read").assertIsNotEnabled()
            ui.onNodeWithContentDescription("Exit selection").performClick()
            ui.onNodeWithContentDescription("Messaging options").performClick()
            ui.onNodeWithText("Select chats").performClick()
            ui.onNodeWithText("Select all").performClick()
            ui.onNodeWithText("Archive").performClick()
            ui.onNodeWithText("Cancel").performClick()
            ui.onNodeWithContentDescription("Exit selection").performClick()
            ui.runOnIdle { assertEquals(0, opened) }
        } finally { runBlocking { repo.close() } }
    }
}
