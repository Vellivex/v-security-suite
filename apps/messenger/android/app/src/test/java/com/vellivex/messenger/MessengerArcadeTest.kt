package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerArcadeTest {
    private val key = "cd5e007341c35ab9"
    private fun post(game: ArcadeGame, value: String) = ArcadePost(game, key, value = value)
    private fun ArcadePost.reply(answer: String, act: ArcadeAction = ArcadeAction.Play) =
        copy(action = act, value = answer)
    private var serial = 0
    private fun msg(p: ArcadePost, who: String = "me") = MessengerMessage(
        "event-${++serial}", who, p.body(), serial.toLong(), who == "me",
        if (who == "me") MessengerDelivery.Sent else MessengerDelivery.Received
    )
    private fun round(vararg messages: MessengerMessage) = arcadeRounds(messages.toList()).single()

    @Test fun allModesProduceReadableRoundTrips() {
        for (game in ArcadeGame.entries) {
            val value = when (game) {
                ArcadeGame.Chess -> "e2e4"
                ArcadeGame.Stars -> "6"
                ArcadeGame.Sketch -> sketchBits(setOf(0, 3, 21, 255))
                ArcadeGame.Draw -> "30"
                ArcadeGame.Cup -> "905.500.600"
                ArcadeGame.Friends -> "?"
                ArcadeGame.Escape -> escapeLock(key, 0).correct.toString()
                ArcadeGame.Dare, ArcadeGame.Either -> "1"
                else -> "705"
            }
            val p = post(game, value)
            assertEquals(game.title, p, arcadePost(p.body()))
            assertEquals(p, round(msg(p)).root)
            assertNull(arcadeReviewIssue(p.body(), emptyList()))
            assertTrue(arcadePost(p.body().replace("Challenge", "Reply")) == null)
            assertFalse(p.toString().contains(key))
        }
    }

    @Test fun recognisesOnlyCanonicalBoundedPosts() {
        val p = post(ArcadeGame.Golf, "760")
        val valid = p.body()
        for (v in listOf("", "0x1", "007", "+1", "-1", "0.1", "1001", "9999999999", "1\n", "01 02")) {
            assertNull(arcadePost(valid.replace("760", v)))
        }
        for (v in listOf(
            "", valid + "\n", "Re: " + valid, valid + "X".repeat(8192), valid.replace(key, key.uppercase()),
            valid.replace("760 /", "7600 /"), valid.replaceFirst("Golf", "Pool"), valid.replace("VA1", "VA2"),
            valid.replace("Open", "Vote"), valid.replace("Open", "Reveal"), valid.replace("- 760", "20260230 760"),
            valid.replace("- 760", "20260199 760"), valid + valid, valid.replace(key, ""), valid.replace(key, "myname")
        )) assertNull(arcadePost(v))
        assertNull(arcadePost(post(ArcadeGame.Chess, "a2a3.".repeat(240) + "a2a3").body()))
        assertNull(arcadePost(post(ArcadeGame.Stars, "17").body()))
        assertNull(arcadePost(post(ArcadeGame.Cup, "10.20").body()))
        assertNull(arcadePost(post(ArcadeGame.Draw, "32").body()))
        assertNull(arcadePost(post(ArcadeGame.Sketch, "0".repeat(64)).body()))
        assertNull(arcadePost(post(ArcadeGame.Friends, "21222").body()))
        assertNull(arcadePost(post(ArcadeGame.Escape, "0134").body()))
    }

    @Test fun historicalEligibilityAndPendingRequireOneVisibleRoot() {
        val p = post(ArcadeGame.Box, "510")
        val opening = msg(p, "them")
        val reply = msg(p.reply("730"))
        assertEquals(1, arcadePending(listOf(opening, opening)))
        assertEquals(0, arcadePending(listOf(opening, reply)))
        for (ineligible in listOf(
            opening.copy(edited = true), opening.copy(forwarded = true), opening.copy(expiresAt = Long.MAX_VALUE),
            opening.copy(openedHere = true), opening.copy(waitingForRead = true), opening.copy(openWindowMillis = 1000),
            opening.copy(delivery = MessengerDelivery.Failed), opening.copy(delivery = MessengerDelivery.Queued),
            opening.copy(callRecord = true), opening.copy(sender = " "), opening.copy(id = "")
        )) {
            assertTrue(arcadeRounds(listOf(ineligible, reply)).isEmpty())
        }
        assertTrue(arcadeRounds(listOf(opening, msg(p), reply)).isEmpty())
        assertEquals(1, round(reply, opening).players.size)
        assertEquals(2, round(opening, reply, msg(p.reply("920")), msg(p.reply("1000"), "them")).players.size)
        assertEquals(730, round(opening, reply, msg(p.reply("920"))).rankings().first().second)
        assertNotNull(arcadeReviewIssue(p.body(), listOf(opening)))
        assertNotNull(arcadeReviewIssue(reply.text, emptyList()))
        assertNull(arcadeReviewIssue(reply.text, listOf(opening)))
        assertNotNull(arcadeReviewIssue(reply.text, listOf(opening, reply)))
    }

    @Test fun tournamentsSumThreeScoresAndKeepPlayersDistinct() {
        val p = post(ArcadeGame.Cup, "0.800.1000")
        val invalid = post(ArcadeGame.Reaction, "420").reply("500")
        val r = round(msg(p), msg(p.reply("600.600.600"), "A"), msg(p.reply("800.500.501"), "B"),
            msg(invalid, "C"), msg(p.reply("400.400.400"), "B"))
        assertEquals(listOf(1801, 1800, 1800), r.rankings().map { it.second })
        assertEquals("B", r.rankings().first().first.sender)
        assertFalse(r.due)
    }

    @Test fun dailyUsesSharedDateNotChatKeyAndChecksCalendar() {
        val day = "20280229"
        val game = requireNotNull(dailyMode(day))
        val first = ArcadePost(game, key, value = "11", day = day)
        val second = first.copy(key = key.reversed())
        assertEquals(first.course, second.course)
        assertEquals(first, arcadePost(first.body()))
        assertNull(dailyMode("20290229"))
        assertNull(dailyMode("202902290000"))
        assertEquals(13, (1..13).map { dailyMode("202612" + it.toString().padStart(2, '0')) }.toSet().size)
        assertEquals(1, round(msg(first), msg(first.reply("10").copy(day = "-"), "A")).players.size)
    }

    @Test fun chessSeatingCheckmateAndConcurrentReplyGuard() {
        val p = post(ArcadeGame.Chess, "f2f3")
        val a = msg(p)
        val b = msg(p.reply("f2f3.e7e5"), "B")
        val c = msg(p.reply("f2f3.e7e5.g2g4"))
        val d = msg(p.reply("f2f3.e7e5.g2g4.d8h4"), "B")
        assertNotNull(arcadeReviewIssue(post(ArcadeGame.Chess, "f2f5").body(), emptyList()))
        assertNotNull(arcadeReviewIssue(b.text, listOf(a)))
        assertNull(arcadeReviewIssue(c.text, listOf(a, b)))
        assertNotNull(arcadeReviewIssue(c.text, listOf(a, b, c)))
        assertTrue(round(a, b).due)
        assertFalse(round(a, b, c).due)
        assertEquals(1, round(a, msg(p.reply("f2f3.d7d6")), c).players.size)
        assertEquals(2, round(a, b, c.copy(sender = "A", own = false), d).players.size)
        assertEquals(3, round(a, b, c, d.copy(sender = "A")).players.size)
        assertEquals(2, round(a, b, msg(p.reply("e2e4.e7e5.g2g4"))).players.size)
        val end = round(a, b, c, d)
        assertTrue(end.outcome.orEmpty().contains("checkmate"))
        assertEquals("B", end.rankings().first().first.sender)
        assertFalse(end.due)
        assertNull(end.chess!!.play("b1a3"))
    }

    private fun line(s: String) = s.split(" ").fold(ArcadeChess()) { b, move -> requireNotNull(b.play(move)) { move } }

    @Test fun chessOpeningMoveCountsSpecialMovesAndDraw() {
        val start = ArcadeChess()
        val next = start.tiles.indices.flatMap { a -> start.destinations(a).map { b ->
            requireNotNull(start.play(chessTile(a) + chessTile(b)))
        } }
        assertEquals(20, next.size)
        assertEquals(400, next.sumOf { b -> b.tiles.indices.sumOf { b.destinations(it).size } })
        assertNull(start.play("e1g1"))
        assertNull(start.play("e2e4q"))
        assertNull(start.play("e7e5"))
        val castles = line("e2e4 e7e5 g1f3 b8c6 f1e2 g8f6 e1g1")
        assertTrue(castles.tiles.endsWith(".RK."))
        val ep = line("e2e4 a7a6 e4e5 d7d5 e5d6")
        assertEquals('P', ep.tiles[19])
        assertEquals('.', ep.tiles[27])
        assertNull(line("e2e4 a7a6 e4e5 d7d5 h2h3 h7h6").play("e5d6"))
        val promotion = line("a2a4 h7h5 a4a5 h5h4 a5a6 h4h3 a6b7 h3g2")
        assertNull(promotion.play("b7a8"))
        assertNull(promotion.play("b7a8k"))
        assertEquals('N', promotion.play("b7a8n")!!.tiles[0])
        val repetition = line("g1f3 g8f6 f3g1 f6g8 g1f3 g8f6 f3g1 f6g8")
        assertTrue(repetition.outcome.orEmpty().contains("repetition"))
        assertNull(repetition.play("e2e4"))
    }

    @Test fun fourInARowSupportsDiagonalGravityAndTurnOwnership() {
        fun board(s: String) = s.fold(ArcadeGravity()) { b, c -> requireNotNull(b.play(c - '1')) }
        assertNull(board("1212121").play(3))
        assertNull(board("111111").play(0))
        assertEquals("Sky wins", board("1626364").outcome)
        assertEquals("Sky wins", board("12233434464").outcome)
        val p = post(ArcadeGame.Stars, "1")
        val r = round(msg(p), msg(p.reply("12"), "B"), msg(p.reply("124"), "C"), msg(p.reply("121")))
        assertTrue(r.last!!.value == "121")
        assertFalse(r.due)
    }

    @Test fun friendsPredictionsRevealOnlyOnceByHost() {
        val p = post(ArcadeGame.Friends, "?")
        val asker = msg(p)
        val answer = msg(p.reply("01211", ArcadeAction.Reveal))
        val friend = msg(p.reply("01210"), "A")
        assertEquals(1, round(asker, answer).players.size)
        assertNull(round(asker, answer).reveal)
        assertTrue(round(asker, friend).due)
        assertNull(round(asker, friend, answer.copy(own = false, sender = "A")).reveal)
        val r = round(asker, friend, answer, msg(p.reply("01211"), "B"), msg(p.reply("01210", ArcadeAction.Reveal)))
        assertEquals(4, r.rankings().single().second)
        assertFalse(r.due)
    }

    @Test fun drawingRoundTripNoSelfVotesAndNoRepeatBallots() {
        val cells = (0..255).filter { it % 5 == 0 }.toSet()
        val p = post(ArcadeGame.Sketch, sketchBits(cells))
        assertEquals(cells, sketchCells(p.value))
        assertEquals(64, p.value.length)
        val other = p.reply(sketchBits(setOf(0, 20, 180)))
        val first = msg(p)
        val second = msg(other, "A")
        val self = msg(p.reply(p.value, ArcadeAction.Vote))
        val vote = msg(p.reply(other.value, ArcadeAction.Vote))
        assertTrue(round(first, second).due)
        val r = round(first, second, msg(other, "B"), self, vote, msg(votePost(other)), msg(votePost(other), "C"))
        assertFalse(r.due)
        assertEquals(2, r.players.size)
        assertEquals(2, r.votes.size)
        assertEquals(2, r.rankings().first().second)
        assertEquals("A", r.rankings().first().first.sender)
    }

    private fun votePost(other: ArcadePost) = other.copy(action = ArcadeAction.Vote)

    @Test fun escapeChecksEachLockAndTeamCanTakeTurns() {
        val code = (0..3).joinToString("") { escapeLock(key, it).correct.toString() }
        val p = post(ArcadeGame.Escape, code.take(1))
        val first = msg(p)
        assertEquals(1, round(first, msg(p.reply(code))).players.size)
        val wrong = p.reply(code.take(1) + ((escapeLock(key, 1).correct + 1) % 4))
        assertNotNull(arcadeReviewIssue(wrong.body(), listOf(first)))
        val done = round(first, msg(p.reply(code.take(2)), "A"), msg(p.reply(code.take(3))), msg(p.reply(code), "B"))
        assertEquals("Room unlocked", done.outcome)
        assertFalse(done.due)
        assertTrue(done.rankings().isEmpty())
    }
@Test fun fiveCardDrawUsesOneDeckWithCompleteTieBreaking() {
        val first = pokerCards(key, 31)
        for (held in 0..31) {
            val final = pokerCards(key, held)
            assertEquals(5, final.toSet().size)
            final.forEachIndexed { i, n ->
                assertTrue(n in 0..51)
                assertEquals(held and (1 shl i) != 0, n == first[i])
            }
        }
        val weakestToBest = listOf(
            listOf(0, 14, 3, 6, 10), listOf(0, 13, 3, 6, 10), listOf(0, 13, 3, 16, 10),
            listOf(0, 13, 26, 6, 10), listOf(12, 13, 1, 2, 3), listOf(0, 14, 2, 3, 4),
            listOf(0, 2, 3, 7, 11), listOf(0, 13, 26, 6, 19), listOf(0, 13, 26, 39, 11),
            listOf(8, 9, 10, 11, 12)
        )
        assertTrue(weakestToBest.map(::pokerScore).zipWithNext().all { (a, b) -> a < b })
        assertEquals(9, weakestToBest.map(::pokerName).toSet().size)
    }

    @Test fun navalSearchQuestionsAndPartyCardsArePlayableOnAnotherDevice() {
        repeat(75) { n ->
            val seed = "$key$n"
            val ships = fleetCells(seed)
            assertEquals(7, ships.size)
            assertTrue(ships.all { it in 0..35 && sonar(seed, it) in 2..7 })
            assertEquals(5, friendshipDeck(seed).distinct().size)
            assertTrue(friendshipDeck(seed).all { it.choices.size == 3 })
            val deck = quizDeck(seed)
            assertEquals(5, deck.distinct().size)
            assertEquals(deck, quizDeck(seed))
            for (q in deck + (0..3).map { escapeLock(seed, it) }) {
                assertTrue(q.ask.isNotBlank() && q.choices.size == 4 && q.choices.distinct().size == 4)
                assertTrue(q.correct in q.choices.indices)
            }
            assertNotEquals(partyCard(ArcadeGame.Either, seed).detail(0), partyCard(ArcadeGame.Either, seed).detail(1))
            assertEquals(partyCard(ArcadeGame.Dare, seed), partyCard(ArcadeGame.Dare, seed))
        }
        assertEquals(1000, fleetPoints(7, 7))
        assertTrue(fleetPoints(7, 14) > fleetPoints(6, 14))
    }

    @Test fun timedSportsRejectTimeoutsAndEarlyStarts() {
        val contact = sportCentre
        for (g in ArcadeGame.entries.filter(::skillGame)) for (i in 0..4) {
            val c = SportCourse(g, key, i)
            assertTrue(sportingGuide(g).isNotBlank())
            assertEquals(0, c.result(c.limit, contact).points)
            assertEquals(0, c.result(-1, contact).points)
            assertEquals(0, c.result(149, contact, 150).points)
            assertEquals(0, c.result(150, TablePoint(Float.NaN, 0f)).points)
            if (c.needsSignal) assertEquals(0, c.result(c.cueTime - 1, contact).points)
            repeat(100) { n ->
                val ms = c.limit * n / 100
                val p = TablePoint(10f * n, 7f * n)
                val result = c.result(ms, p, ms / 2, contact)
                assertTrue(result.points in 0..200)
                assertEquals(result, SportCourse(g, key, i).result(ms, p, ms / 2, contact))
            }
        }
    }

    @Test fun deliberateSkillShotsCanWin() {
        repeat(100) { i ->
            fun course(g: ArcadeGame) = SportCourse(g, "table$i", i % 5)
            with(course(ArcadeGame.Pool)) {
                val aim = objectBall - (pocket - objectBall).unit() * 56f
                assertEquals(200, result(1200, aim).points)
            }
            with(course(ArcadeGame.Golf)) { assertEquals(200, result(1200, green - wind).points) }
            with(course(ArcadeGame.Putt)) {
                for (wall in listOf(60f, 940f)) {
                    val y = tee.y + (cup.y - tee.y) * (wall - tee.x) / (2 * wall - cup.x - tee.x)
                    assertEquals(200, result(1000, TablePoint(wall, y)).points)
                }
            }
            with(course(ArcadeGame.Box)) {
                assertEquals(200, result(cueTime + 80, if (duck) tee else opening).points)
            }
            with(course(ArcadeGame.Reaction)) { assertEquals(200, result(cueTime + 130, tee).points) }
            with(course(ArcadeGame.Shift)) {
                val ms = if (index == 0) cueTime + 95 else ((gear - 106f) * limit / 788f).toInt()
                assertEquals(200, result(ms, tee).points)
            }
            with(course(ArcadeGame.Darts)) {
                val x = (1..2200).minBy { kotlin.math.abs(meter(it) - 500f) }
                val y = (x + 200..x + 2400).minBy { kotlin.math.abs(meter(it, 1) - 500f) }
                assertEquals(200, result(y, tee, x).points)
            }
            with(course(ArcadeGame.Bowl)) {
                val strike = (201..2400).minBy { kotlin.math.abs(meter(it) - 500f) }
                assertEquals(200, result(strike, tee, 200, TablePoint(pinX, 566f)).points)
            }
            with(course(ArcadeGame.Reel)) {
                val start = cueTime + 100
                val landing = (start + 100 until limit).minBy { kotlin.math.abs(meter(it - start, 1) - tension) }
                assertTrue(result(landing, tee, start).points >= 150)
            }
        }
    }

    @Test fun hockeyHasTwoGoalsTimeoutAndFrameBound() {
        val ai = TablePoint(230f, 122f)
        val me = TablePoint(232f, 590f)
        val state = AirState(TablePoint(500f, 47f), TablePoint(0f, -750f), me, ai)
        val goal = airStep(state, me, 16, 1)
        assertEquals(200, goal.result!!.points)
        assertEquals(goal, airStep(goal, me, 500, 1))
        val concede = state.copy(puck = TablePoint(500f, 673f), velocity = TablePoint(0f, 710f))
        assertEquals(0, airStep(concede, me, 16, 1).result!!.points)
        val s = airStart(key, 1)
        assertEquals(s, airStart(key, 1))
        assertEquals(s, airStep(s, me, -1, 1))
        assertEquals(200, airStep(s, me, 300000, 1).time)
        assertEquals(80, airStep(s.copy(time = 11990), me, 20, 1).result!!.points)
        for (i in 0..4) {
            var t = airStart(key, i)
            repeat(755) { t = airStep(t, me, 16, i) }
            assertNotNull(t.result)
            assertTrue(t.puck.valid() && t.yours.valid() && t.theirs.valid())
        }
    }
@Test fun mixedOriginalAndNewGamesOnlyCountWaitingTurns() {
        val original = TogetherCard(TogetherKind.Range, "0011223344556677", value = "250")
        val game = post(ArcadeGame.Darts, "450")
        val first = msg(game, "A")
        val second = msg(game, "B").copy(text = original.body())
        val third = msg(game, "C").copy(text = TogetherCard(TogetherKind.Call, "1122334455667788", value = "Chat?").body())
        val updates = listOf(first, second, third)
        assertEquals(2, arcadePending(updates))
        val own1 = msg(game.reply("750"))
        val own2 = msg(game).copy(text = original.copy(response = true, value = "240").body())
        assertEquals(1, arcadePending(updates + own1))
        assertEquals(0, arcadePending(updates + own1 + own2))
        assertEquals(1, arcadePending(updates + own1 + own2.copy(edited = true)))
    }

    @Test fun oneScorePerParticipantWithABoundedGroup() {
        val first = post(ArcadeGame.Pool, "0")
        val entries = listOf(msg(first)) + (1..102).flatMap { player ->
            listOf(msg(first.reply(player.toString()), "player-$player"),
                msg(first.reply("990"), "player-$player"))
        }
        val scores = arcadeRounds(entries).single()
        assertEquals(100, scores.players.size)
        assertEquals(99, scores.rankings().first().second)
        assertEquals(0, scores.rankings().last().second)
    }

    @Test fun untrustedDescriptionsAndMalformedActionsCannotBecomeGames() {
        val rng = kotlin.random.Random(17)
        val bad = listOf("hello", "", "-1", " ".repeat(16), "∞", "🚀", "\r", "012345", "1.0",
            "١", "+1", "7.7.", "a1a1", "0001", "NaN", "a".repeat(240), "\nVA1 ")
        repeat(2500) {
            val game = ArcadeGame.entries.random(rng)
            val action = ArcadeAction.entries.random(rng)
            val text = "${game.title} · Challenge\nUntrusted description\nVA1 $game $key $action - ${bad.random(rng)}"
            assertNull(arcadePost(text))
        }
    }

    @Test fun knownInitialChessMoveCountsThroughFourHalfMoves() {
        // Count every legal successor from the standard initial position. Promotions are
        // unreachable in these first four half moves, so every destination is one move.
        fun walk(board: ArcadeChess, depth: Int): Int {
            if (board.outcome != null) return 0
            if (depth == 1) return board.tiles.indices.sumOf { board.destinations(it).size }
            var paths = 0
            for (from in board.tiles.indices) for (to in board.destinations(from)) {
                val next = requireNotNull(board.play(chessTile(from) + chessTile(to)))
                paths += walk(next, depth - 1)
            }
            return paths
        }
        assertEquals(8902, walk(ArcadeChess(), 3))
        assertEquals(197281, walk(ArcadeChess(), 4))
    }
}
