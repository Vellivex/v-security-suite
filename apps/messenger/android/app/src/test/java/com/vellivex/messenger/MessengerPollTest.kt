package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerPollTest {
    @Test fun repeatedAndOutOfOrderVotesCountOnceAndCannotRestoreWithdrawnVotes() {
        val poll = newMessengerPoll("Choice?", listOf("First", "Second"), false)!!
        val events = listOf(Triple(1L, "\$a", listOf(0)), Triple(1L, "\$b", listOf(1)),
            Triple(1L, "\$b", listOf(1)), Triple(2L, "\$c", emptyList()))
        fun render(rows: List<Triple<Long, String, List<Int>>>): MessengerPoll {
            val tally = MessengerPollTally(poll)
            rows.forEach { (time, id, choice) -> tally.submitEvent("@member:test", choice, time, id) }
            return tally.result("@member:test")
        }
        assertEquals(listOf(0, 1), render(events.take(3)).totals)
        assertEquals(render(events), render(events.reversed()))
        assertEquals(0, render(events).voterCount)
    }

    @Test fun onlyCurrentlyVerifiedJoinedGroupMembersMayVote() {
        val room = MessengerRoom("!room:test", "Group", null, MessengerMembership.Joined, true, true, isGroup = true,
            members = listOf(MessengerGroupMember("@joined:test", MessengerMembership.Joined, true),
                MessengerGroupMember("@invited:test", MessengerMembership.Invited, true),
                MessengerGroupMember("@unchecked:test", MessengerMembership.Joined, false)))
        assertEquals(setOf("@joined:test"), eligiblePollVoters(room))
        assertTrue(eligiblePollVoters(room.copy(encrypted = false)).isEmpty())
        assertTrue(eligiblePollVoters(room.copy(isGroup = false)).isEmpty())
    }

    @Test fun questionAndChoicesAreBoundedAndDistinct() {
        assertNull(newMessengerPoll(" ", listOf("A", "B"), false))
        assertNull(newMessengerPoll("Q", listOf(" Only "), false))
        assertNull(newMessengerPoll("Q", listOf(" North", "NORTH "), true))
        assertNull(newMessengerPoll("a".repeat(MAX_POLL_QUESTION + 1), listOf("A", "B"), false))
        assertNull(newMessengerPoll("Q", listOf("A", "b".repeat(MAX_POLL_CHOICE + 1)), false))
        assertNull(newMessengerPoll("Q", listOf("A", "B\u202eC"), false))
        assertNull(newMessengerPoll("Q", (0..MAX_POLL_CHOICES).map(Int::toString), false))
        assertEquals(listOf("A", "B"), newMessengerPoll(" Q ", listOf(" A ", "B"), false)!!.choices)
    }

    @Test fun latestValidBallotReplacesAllEarlierChoicesAndCanBeWithdrawn() {
        val poll = newMessengerPoll("Route?", listOf("A", "B", "C"), true)!!
        val tally = MessengerPollTally(poll)
        tally.submit("one", listOf(2, 0))
        tally.submit("two", listOf(0, 1))
        tally.submit("one", listOf(1))
        tally.submit("two", listOf(0, 1))
        tally.submit("one", listOf(0, 0))
        tally.submit("one", listOf(7))
        val counted = tally.result("one")
        assertEquals(listOf(1, 2, 0), counted.totals)
        assertEquals(setOf(1), counted.mine)
        assertEquals(2, counted.voterCount)
        assertEquals(listOf(listOf("two"), listOf("one", "two"), emptyList<String>()), counted.votersByChoice)
        tally.submit("one", emptyList())
        assertEquals(listOf(1, 1, 0), tally.result("one").totals)
        assertEquals(emptySet<Int>(), tally.result("one").mine)
        assertEquals(1, tally.result("one").voterCount)
    }

    @Test fun singleAnswerPollRejectsOutOfRangeAndMultipleChoices() {
        val poll = newMessengerPoll("Time?", listOf("Before noon", "After noon"), false)!!
        assertTrue(poll.accepts(listOf(1)))
        assertTrue(poll.accepts(emptyList()))
        assertFalse(poll.accepts(listOf(0, 1)))
        assertFalse(poll.accepts(listOf(-1)))
        assertFalse(poll.accepts(listOf(2)))
        assertFalse(validPollEventId("transaction"))
        assertFalse(validPollEventId("$"))
        assertTrue(validPollEventId("\$server_event"))
    }
}
