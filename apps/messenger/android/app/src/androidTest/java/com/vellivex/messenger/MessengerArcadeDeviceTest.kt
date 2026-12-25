package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerArcadeDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val messages = mutableStateOf(emptyList<MessengerMessage>())
    private val key = "781ef51c751a34b7"
    private fun incoming(p: ArcadePost, id: String = "a") = MessengerMessage(
        id, "@peer-$id:test.invalid", p.body(), 100L, false, MessengerDelivery.Received
    )
    private fun start(draft: String = "", timed: Boolean = false, deepLink: String? = null): TogetherSession {
        val session = TogetherSession(null, draft).apply { arcadeKey = deepLink }
        ui.setContent {
            VxTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MessengerArcade(session, messages.value, timed)
                }
            }
        }
        return session
    }
    private fun choose(title: String) = ui.onNodeWithText(title).performScrollTo().performClick()
    private fun tag(value: String) = ui.onNodeWithTag(value).performScrollTo().performClick()

    @Test fun chessOpeningOnlyPreparesANewChallengeAfterReview() {
        val session = start()
        choose("Table games")
        choose("Chess")
        tag("arcade_chess_e2")
        tag("arcade_chess_e4")
        ui.runOnIdle { assertTrue(session.prepared.isEmpty()) }
        choose("Review challenge")
        ui.runOnIdle {
            val p = requireNotNull(arcadePost(session.prepared))
            assertEquals(ArcadeGame.Chess, p.game)
            assertEquals(ArcadeAction.Open, p.action)
            assertEquals("e2e4", p.value)
        }
    }

    @Test fun fourInARowReplyExtendsPeerHistory() {
        val p = ArcadePost(ArcadeGame.Stars, key, value = "1")
        messages.value = listOf(incoming(p))
        val session = start(deepLink = key)
        choose("Choose my move")
        tag("arcade_lane_2")
        choose("Review reply")
        ui.runOnIdle {
            assertEquals(p.copy(action = ArcadeAction.Play, value = "13"), arcadePost(session.prepared))
        }
    }

    @Test fun changesToTheSecondSeatAndRootPreventOutdatedReplies() {
        val p = ArcadePost(ArcadeGame.Stars, key, value = "2")
        val opening = incoming(p)
        messages.value = listOf(opening)
        val session = start(deepLink = key)
        choose("Choose my move")
        tag("arcade_lane_3")
        ui.onNodeWithText("Review reply").assertExists()
        ui.runOnIdle {
            messages.value = listOf(opening, incoming(p.copy(action = ArcadeAction.Play, value = "26"), "b"))
        }
        ui.onNodeWithText("Review reply").assertDoesNotExist()
        ui.onNodeWithText("Another player updated the game.", substring = true).assertExists()
        ui.runOnIdle { messages.value = emptyList() }
        ui.onNodeWithText("This round is missing", substring = true).assertExists()
        ui.runOnIdle { assertTrue(session.prepared.isEmpty()) }
    }

    @Test fun timedMessagesKeepPokerInPracticeMode() {
        val session = start(timed = true)
        choose("Table games")
        choose("Five-card poker")
        choose("Draw 5 cards")
        ui.onNodeWithText("Practice complete").assertExists()
        ui.onNodeWithText("Review challenge").assertDoesNotExist()
        ui.runOnIdle { assertTrue(session.prepared.isEmpty()) }
    }

    @Test fun existingDraftCannotBeReplacedWithAPartyInvitation() {
        val session = start("Leave this draft alone")
        choose("Play together")
        choose("How well do you know me?")
        choose("Create invitation")
        ui.onNodeWithText("Review challenge").assertDoesNotExist()
        ui.onNodeWithText("Your draft is safe.", substring = true).assertExists()
        ui.runOnIdle { assertTrue(session.prepared.isEmpty()) }
    }

    @Test fun drawingRequiresAtLeastOneStroke() {
        val session = start()
        choose("Play together")
        choose("Drawing competition")
        ui.onNodeWithText("Finish drawing").assertIsNotEnabled()
        ui.onNodeWithTag("arcade_drawing").performScrollTo().performTouchInput { click(center) }
        choose("Finish drawing")
        choose("Review challenge")
        ui.runOnIdle {
            val p = requireNotNull(arcadePost(session.prepared))
            assertEquals(ArcadeGame.Sketch, p.game)
            assertTrue(sketchCells(p.value).isNotEmpty())
        }
    }

    @Test fun standingsUpdateWithVisibleHistoryAndRematchIsFresh() {
        val p = ArcadePost(ArcadeGame.Cup, key, value = "432.322.666")
        val own = incoming(p.copy(action = ArcadeAction.Play, value = "567.614.810"), "b")
            .copy(sender = "@owner:test.invalid", own = true, delivery = MessengerDelivery.Sent)
        messages.value = listOf(incoming(p), own)
        start()
        choose("Trophies & standings")
        ui.onNodeWithText("★   First podium").assertExists()
        ui.onNodeWithText("★   Tournament finisher").assertExists()
        ui.runOnIdle { messages.value = listOf(incoming(p)) }
        ui.onNodeWithText("☆   First podium").assertExists()
        choose("‹  Game room")
        choose("Your turn · Group tournament")
        choose("Start rematch")
        ui.onNodeWithText("Group tournament · event 1 of 3").assertExists()
        ui.onNodeWithTag("arcade_sport").assertExists()
    }
@Test fun chatChallengeNeedsExplicitReviewAndSend() {
        val p = ArcadePost(ArcadeGame.Stars, key, value = "4")
        val first = incoming(p)
        val room = MessengerRoom("!board:test.invalid", "Board", first.sender, MessengerMembership.Joined,
            true, true, contactKeyRevision = ContactKeyRevision("opening"))
        val state = MessengerState(userId = "@player:test.invalid", rooms = listOf(room), selectedRoomId = room.id,
            connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready, messages = listOf(first))
        val sent = mutableListOf<String>()
        ui.setContent {
            VxTheme { Chat(state, {}, { message, done -> sent.add(message); done() }, {}, {}, {}) }
        }
        ui.onNodeWithText("Open game room").performClick()
        choose("Choose my move")
        tag("arcade_lane_4")
        choose("Review reply")
        choose("Use in chat")
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
        ui.onNodeWithContentDescription("Send message").performClick()
        ui.runOnIdle { assertEquals(p.copy(action = ArcadeAction.Play, value = "45"), arcadePost(sent.single())) }
    }

    @Test fun allSportsCanBeInspectedWithoutStartingATimer() {
        val session = start()
        choose("Sports & reflexes")
        for (game in ArcadeGame.entries.filter { it == ArcadeGame.Hockey || skillGame(it) }) {
            choose(game.title)
            if (game == ArcadeGame.Hockey) {
                ui.onNodeWithTag("arcade_hockey").performScrollTo().assertIsDisplayed()
                ui.onNodeWithText("Serve puck").assertIsEnabled()
            } else {
                ui.onNodeWithTag("arcade_sport").performScrollTo().assertIsDisplayed()
                ui.onNodeWithText("Start game").assertIsEnabled()
            }
            choose("‹  Sports & reflexes")
        }
        ui.runOnIdle { assertTrue(session.prepared.isEmpty()) }
    }

    @Test fun quizRepliesAreScoredBeforeReview() {
        val p = ArcadePost(ArcadeGame.Trivia, key, value = "600")
        messages.value = listOf(incoming(p))
        val session = start(deepLink = key)
        choose("Take my turn")
        quizDeck(key).forEachIndexed { i, q ->
            choose(q.choices[q.correct])
            choose(if (i < 4) "Next question" else "Finish quiz")
        }
        choose("Review reply")
        ui.runOnIdle { assertEquals(p.copy(action = ArcadeAction.Play, value = "1000"), arcadePost(session.prepared)) }
    }

    @Test fun theDailyButtonFindsTheVisibleRound() {
        val date = arcadeToday()
        val p = ArcadePost(requireNotNull(dailyMode(date)), key, value = "10", day = date)
        messages.value = listOf(incoming(p))
        val session = start()
        choose("Daily challenge")
        ui.onNodeWithText("Take my turn").assertExists()
        ui.runOnIdle {
            assertTrue(session.prepared.isEmpty())
            assertEquals(key, session.arcadeKey)
        }
    }

    @Test fun nextTeamLockRequiresTheRightAnswer() {
        val p = ArcadePost(ArcadeGame.Escape, key, value = escapeLock(key, 0).correct.toString())
        messages.value = listOf(incoming(p))
        val session = start(deepLink = key)
        choose("Try the next lock")
        val q = escapeLock(key, 1)
        val wrong = q.choices[(q.correct + 1) % q.choices.size]
        choose(wrong)
        ui.onNodeWithText("$wrong · Locked").assertIsNotEnabled()
        ui.onNodeWithText("Review reply").assertDoesNotExist()
        choose(q.choices[q.correct])
        choose("Review reply")
        ui.runOnIdle {
            assertEquals(p.copy(action = ArcadeAction.Play, value = p.value + q.correct), arcadePost(session.prepared))
        }
    }

    @Test fun hidingGameShortcutsSurvivesReopeningAndUpdatesBothViews() {
        val visible = mutableStateOf(true)
        var first: androidx.compose.runtime.MutableState<Boolean>? = null
        var second: androidx.compose.runtime.MutableState<Boolean>? = null
        ui.setContent {
            if (visible.value) {
                first = rememberGamesHidden()
                second = rememberGamesHidden()
            }
        }
        val original = ui.runOnIdle { first!!.value }
        try {
            ui.runOnIdle { first!!.value = !original }
            ui.waitUntil(2000) { second?.value == !original }
            ui.runOnIdle { visible.value = false }
            ui.waitForIdle()
            val previous = first
            ui.runOnIdle { visible.value = true }
            ui.runOnIdle {
                assertNotSame(previous, first)
                assertEquals(!original, first!!.value)
                assertEquals(!original, second!!.value)
            }
        } finally {
            ui.runOnIdle { first!!.value = original }
        }
    }

    @Test fun missingOpeningCanBeRecoveredOnlyByLoadingOlderChatMessages() {
        val p = ArcadePost(ArcadeGame.Stars, key, value = "3")
        val session = TogetherSession(null, "").also { it.arcadeKey = p.key }
        assertEquals(p.key, session.arcadeKey)
        var loads = 0
        ui.setContent {
            VxTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MessengerArcade(session, messages.value, false, earlier = { extended, reply ->
                        assertTrue(extended)
                        loads++
                        messages.value = listOf(incoming(p))
                        reply(EarlierSearchResult.Start)
                    })
                }
            }
        }
        ui.onNodeWithText("This round is missing", substring = true).assertExists()
        ui.runOnIdle { assertEquals(0, loads) }
        choose("Load up to 500 earlier messages")
        ui.onNodeWithText("Choose my move").assertExists()
        ui.onNodeWithText("This round is missing", substring = true).assertDoesNotExist()
        ui.runOnIdle { assertEquals(1, loads) }
        choose("Choose my move")
        tag("arcade_lane_1")
        choose("Review reply")
        ui.runOnIdle {
            assertEquals(p.copy(action = ArcadeAction.Play, value = "32"), arcadePost(session.prepared))
        }
    }
}
