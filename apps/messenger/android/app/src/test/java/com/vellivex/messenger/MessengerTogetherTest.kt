package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class MessengerTogetherTest {
    private val key = "a1b2c3d401234567"
    private val round = TogetherCard(TogetherKind.Arm, key, value = "120")
    private fun event(n: Int, card: TogetherCard, author: String = "p$n") =
        MessengerMessage("event$n", author, card.body(), n.toLong(), author == "me",
            if (author == "me") MessengerDelivery.Sent else MessengerDelivery.Received)

    @Test fun everyPromptAndAnswerIsReadableAndRoundTrips() {
        for (kind in TogetherKind.entries) {
            val start = TogetherCard(kind, key, false, if (kind.game) "0" else "Tomorrow?")
            assertEquals(start, togetherCard(start.body()))
            for (answer in if (kind.game) listOf((kind.turns * 100).toString()) else kind.answers) {
                val response = start.copy(response = true, value = answer)
                assertEquals(response, togetherCard(response.body()))
            }
        }
        assertEquals(16, roundKey().length)
    }

    @Test fun malformedOrForgedValuesStayPlainText() {
        for (bad in listOf("501", "-1", "00", "+1", "2.1", "Other", "3\nVX1 " + key))
            assertNull(togetherCard(round.copy(value = bad).body()))
        for (bad in listOf("hi", "abc", "a".repeat(8000), "A".repeat(16), "a".repeat(16) + "\n"))
            assertNull(togetherCard(round.copy(key = bad).body()))
        assertNull(togetherCard(round.body() + "\nMore"))
        assertNull(togetherCard(round.copy(kind = TogetherKind.Meet, response = true, value = "OK").body()))
        assertNull(togetherCard(round.copy(kind = TogetherKind.Call, value = "Meet\u202efake").body()))
    }

    @Test fun noTimedForwardedEditedQueuedOrHiddenContent() {
        val m = event(1, round)
        val hidden = listOf(m.copy(expiresAt = Long.MAX_VALUE), m.copy(edited = true), m.copy(forwarded = true),
            m.copy(waitingForRead = true), m.copy(openWindowMillis = 5L), m.copy(callRecord = true),
            m.copy(openedHere = true), m.copy(delivery = MessengerDelivery.Queued),
            m.copy(delivery = MessengerDelivery.Failed), m.copy(text = "||secret||"))
        hidden.forEach { assertFalse(it.togetherVisible()) }
        assertTrue(togetherThreads(hidden).isEmpty())
    }

    @Test fun firstPlayerScoreWinsPerAuthorAndEqualScoresTie() {
        val answer = round.copy(response = true)
        val events = listOf(event(1,round,"me"), event(2,answer,"other"),
            event(3,answer.copy(value = "490"),"other"), event(4,answer.copy(value = "405"),"me"))
        val t = togetherThreads(events).single()
        assertEquals(2, t.results.size)
        assertEquals(2, t.leaders.size)
        assertTrue(t.status.startsWith("Draw"))
        assertEquals(120, t.mine?.card?.score)
        assertFalse(t.contains("event3"))
    }

    @Test fun noOrphanedRepliesCrossGameMergesOrAmbiguousInvitation() {
        val answer = round.copy(response = true)
        assertTrue(togetherThreads(listOf(event(1, answer))).isEmpty())
        assertTrue(togetherThreads(listOf(event(1, round),event(2, round))).isEmpty())
        val t = togetherThreads(listOf(event(1, answer), event(2, round),
            event(3, answer.copy(kind = TogetherKind.Goal)),event(4,answer.copy(key = "0".repeat(16))))).single()
        assertEquals(1, t.results.size)
    }

    @Test fun groupAnswersReplaceEarlierRepliesWithoutCountingTwice() {
        val invite = round.copy(kind = TogetherKind.Meet, value = "Lunch on Sunday")
        val response = invite.copy(response = true, value = "Maybe")
        val t = togetherThreads(listOf(event(1, invite), event(2, response, "me"),
            event(3, response, "other"), event(4, response.copy(value = "Going"), "me"))).single()
        assertEquals("Going", t.mine?.card?.value)
        assertEquals(2, t.results.size)
        assertEquals(1, t.results.count { it.card.value == "Maybe" })
    }

    @Test fun taskUpdatesFollowVisibleTimeline() {
        val task = round.copy(kind = TogetherKind.Task, value = "Bring plates")
        val first = task.copy(response = true, value = "I’ll take it")
        val rows = listOf(event(1,task),event(2,first),event(3,first.copy(value = "Done")),
            event(4,first.copy(value = "Reopened")))
        assertEquals("Done", togetherThreads(rows.dropLast(1)).single().status)
        assertEquals("Reopened", togetherThreads(rows).single().status)
    }

    @Test fun seededCoursesHaveBoundedScoringAndDeadlines() {
        for (kind in TogetherKind.entries.filter { it.game }) for (turn in 0 until kind.turns) {
            for (ms in 0L..5100L step 37L) {
                val aim = challengeAim(kind,key,turn,ms)
                assertEquals(aim, challengeAim(kind,key,turn,ms))
                assertTrue(aim.x in .07f.. .93f)
                val score = challengePoints(kind,aim,aim.x,aim.y,ms)
                assertTrue(score in 0..100)
                if (ms >= 5000L) assertEquals(0, score)
            }
        }
        val middle = Aim(.5f,.5f,.1f)
        assertEquals(100,challengePoints(TogetherKind.Arm,middle,.1f,.1f,100))
        assertEquals(0,challengePoints(TogetherKind.Goal,middle,.5f,.23f,100))
        assertEquals(100,challengePoints(TogetherKind.Goal,middle,.16f,.21f,100))
        assertEquals(0,challengePoints(TogetherKind.Range,middle,Float.NaN,.5f,1))
        assertTrue(challengePoints(TogetherKind.Range,middle,.5f,.5f,1) >
            challengePoints(TogetherKind.Range,middle,.5f,.5f,2000))
    }

    @Test fun exactPenceAndBounds() {
        val line = requireNotNull(quotePart("Travel", "3","0.10"))
        val second = requireNotNull(quotePart("Tickets","2","9.9"))
        assertEquals(30L, line.total)
        assertTrue(quoteText(listOf(line, second))!!.contains("Total £20.10"))
        assertEquals(999899990001L, quotePart("X","9999","999999.99")?.total)
        for (bad in listOf("1.002","free","NaN","1e3","-3","1000000","999,00")) assertNull(quotePart("X","1",bad))
        assertNull(quotePart("X","0","1"))
        assertNull(quotePart("A\nB","3","1"))
        assertNull(quoteText(List(9) { line }))
    }

    @Test fun campaignCleanerPreservesAmbiguousQueriesAndPunctuation() {
        val address = "https://example.invalid/party"
        assertEquals("Go $address.", cleanSharedText("Go $address?utm_source=chat&fbclid=xx."))
        for (field in listOf("sig=1&utm_source=ad","utm_source=ad#more","a=1","utm_source=ad;sig=y","token=xx"))
            assertEquals("$address?$field",cleanSharedText("$address?$field"))
        assertEquals("https://user@example.invalid/?gclid=x",cleanSharedText("https://user@example.invalid/?gclid=x"))
    }

    @Test fun maskingIsLocalAndKeepsShortNumbers() {
        val input = "4 tickets for person@example.invalid on +44 7700 900123"
        assertEquals("4 tickets for [email] on [number]",maskContacts(input))
        assertEquals("[handle] [link]",readerText("@test:example.invalid https://example.invalid"))
        assertEquals("1 KiB",dataAmount(1024))
        assertEquals("1.0 MiB",dataAmount(1048576))
    }

    @Test fun dateIncludesZoneAcrossSummerTime() {
        assertTrue(localStamp(0L, ZoneId.of("UTC")).endsWith("+00:00"))
        assertTrue(localStamp(1_720_000_000_000, ZoneId.of("Europe/London")).endsWith("+01:00"))
    }
}
