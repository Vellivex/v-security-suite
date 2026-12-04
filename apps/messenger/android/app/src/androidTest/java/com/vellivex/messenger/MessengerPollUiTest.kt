package com.vellivex.messenger

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
class MessengerPollUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun groupCanCreateVoteAndWithdrawFromConversation() {
        val id = "\$synthetic-poll"
        val group = MessengerRoom("!test:example.test", "Our group", null, MessengerMembership.Joined,
            encrypted = true, peerVerified = true, isGroup = true,
            members = listOf(MessengerGroupMember("@peer:example.test", MessengerMembership.Joined, true)))
        var messages by mutableStateOf(emptyList<MessengerMessage>())
        var tally: MessengerPollTally? = null
        val self = "@owner:example.test"
        compose.setContent {
            val state = MessengerState(userId = self, connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready,
                selectedRoomId = group.id, rooms = listOf(group), messages = messages)
            MaterialTheme { Chat(state, {}, { _, _ -> }, {}, {}, {}, polls = MessengerPollActions(
                create = { poll, done ->
                    tally = MessengerPollTally(poll)
                    messages = listOf(MessengerMessage(id, self, poll.question, 1, true, MessengerDelivery.Sent, poll = poll))
                    done(true)
                },
                vote = { target, options, done ->
                    assertEquals(id, target)
                    val current = requireNotNull(tally)
                    current.submit(self, options)
                    messages = listOf(messages.single().copy(poll = current.result(self)))
                    done(true)
                }
            )) }
        }
        compose.onNodeWithContentDescription("Conversation options").performClick()
        compose.onNodeWithText("New poll").performClick()
        compose.onNodeWithText("Send poll").assertIsNotEnabled()
        // The open conversation still exposes its own draft field behind the poll dialog.
        val fields = compose.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        fields.assertCountEquals(3)
        for ((index, value) in listOf("Which day?", "Monday", "Saturday").withIndex())
            fields[index].performScrollTo().assertIsDisplayed().performTextReplacement(value)
        compose.onNodeWithText("Send poll").performClick()
        compose.onNodeWithText("Which day?").assertIsDisplayed()
        compose.onNodeWithText("Vote").performClick()
        compose.onNodeWithText("Saturday").performClick()
        compose.onNodeWithText("Submit vote").performClick()
        compose.onNodeWithText("Saturday · 1 vote · Your vote").assertIsDisplayed()
        compose.onNodeWithText("View votes").performClick()
        compose.onNodeWithText(self).assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Change vote").performClick()
        compose.onNodeWithText("Saturday").performClick()
        compose.onNodeWithText("Remove vote").performClick()
        compose.onNodeWithText("0 voters").assertIsDisplayed()
    }
}
