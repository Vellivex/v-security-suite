package com.vellivex.messenger

import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * VA1 is a small, plain-text chat activity. The key identifies one round within one chat.
 * All player identity comes from the enclosing, already eligible chat event.
 * A turn has to extend the visible line of play, never an arbitrary transmitted board.
 */
internal enum class ArcadeMode { Score, Board, Team, Drawing, Party, Guess }

internal enum class ArcadeGame(
    val title: String, val description: String, val mode: ArcadeMode = ArcadeMode.Score,
) {
    Box("Boxing", "Read the guard, duck the cross and counter"),
    Pool("Pool", "Plan a cannon into the lit pocket"),
    Darts("Darts", "Set your line and release for the bull"),
    Bowl("Bowling", "Pick a lane, then set your hook"),
    Golf("Golf", "Read the wind and land on the green"),
    Reel("Fishing", "Wait for a bite and land the catch"),
    Shift("Drag racing", "Launch on green, then shift through the gears"),
    Fleet("Naval search", "Sweep the bay for three hidden boats"),
    Hockey("Air hockey", "Move your paddle and beat the keeper"),
    Putt("Mini golf", "Bank a shot off a rail and avoid the sand"),
    Reaction("Reaction sprint", "Tap on the flash, watch for false starts"),
    Draw("Five-card poker", "Keep your best cards, then draw once · no money"),
    Trivia("General knowledge", "Five questions from a local question bank"),
    Cup("Group tournament", "Three events, one overall winner"),
    Chess("Chess", "White moves first, then take turns in the chat", ArcadeMode.Board),
    Stars("Four in a row", "Drop stars into six lanes to make a line", ArcadeMode.Board),
    Sketch("Drawing competition", "Draw the prompt and vote for a favourite", ArcadeMode.Drawing),
    Dare("Truth or dare", "A lighthearted question or a friendly challenge", ArcadeMode.Party),
    Either("Would you rather?", "Pick a side and compare the votes", ArcadeMode.Party),
    Friends("How well do you know me?", "Friends make predictions, then the host reveals", ArcadeMode.Guess),
    Escape("Escape room", "Solve four linked locks together", ArcadeMode.Team);

    val competitive get() = mode !in listOf(ArcadeMode.Party, ArcadeMode.Team)
    val board get() = mode == ArcadeMode.Board
}

internal enum class ArcadeAction { Open, Play, Vote, Reveal }

internal fun arcadeToday(): String = LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE)

private val dailyModes = listOf(
    ArcadeGame.Reaction, ArcadeGame.Trivia, ArcadeGame.Reel, ArcadeGame.Pool,
    ArcadeGame.Shift, ArcadeGame.Darts, ArcadeGame.Golf, ArcadeGame.Hockey, ArcadeGame.Bowl,
    ArcadeGame.Draw, ArcadeGame.Box, ArcadeGame.Putt, ArcadeGame.Fleet
)

internal fun dailyMode(day: String): ArcadeGame? {
    if (day.length != 8 || day.any { it !in '0'..'9' }) return null
    val date = runCatching { LocalDate.parse(day, DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull() ?: return null
    return dailyModes[Math.floorMod(date.toEpochDay(), dailyModes.size.toLong()).toInt()]
}

internal data class ArcadePost(
    val game: ArcadeGame,
    val key: String,
    val action: ArcadeAction = ArcadeAction.Open,
    val value: String = "",
    val day: String = "-",
) {
    val root get() = action == ArcadeAction.Open
    val course get() = if (day == "-") key else "daily-$day"
    val label get() = if (day == "-") game.title else game.title + " · Daily " +
        day.takeLast(2) + "/" + day.substring(4, 6) + "/" + day.take(4)
    val detail: String get() = when (game) {
        ArcadeGame.Draw -> pokerName(pokerCards(course, value.toInt()))
        ArcadeGame.Cup -> "Three events · ${value.split('.').sumOf { it.toInt() }} / 3000"
        ArcadeGame.Chess -> "Move ${value.count { it == '.' } + 1} · ${value.substringAfterLast('.')}"
        ArcadeGame.Stars -> "Move ${value.length} · lane ${value.last()}"
        ArcadeGame.Sketch -> if (action == ArcadeAction.Vote) "Voted · ${drawingPrompt(course)}"
            else "Sketch · ${drawingPrompt(course)}"
        ArcadeGame.Friends -> when (action) {
            ArcadeAction.Open -> "Predict my five favourites"
            ArcadeAction.Reveal -> "My five answers are in"
            else -> "Five predictions posted"
        }
        ArcadeGame.Dare, ArcadeGame.Either -> partyCard(game, course).detail(value.toInt())
        ArcadeGame.Escape -> "Room ${escapeName(course)} · ${value.length} of 4 locks open"
        else -> "$value / 1000 points"
    }
    fun body(): String {
        val mark = when (action) {
            ArcadeAction.Open -> "Challenge"
            ArcadeAction.Play -> "Reply"
            ArcadeAction.Vote -> "Vote"
            ArcadeAction.Reveal -> "Reveal"
        }
        return "$label · $mark\n$detail\nVA1 ${game.name} $key ${action.name} $day $value"
    }
    override fun toString() = "ArcadePost(private)"
}

private val keyFormat = Regex("[0-9a-f]{16}")
private val drawingFormat = Regex("[0-9a-f]{64}")
private val moveFormat = Regex("[a-h][1-8][a-h][1-8][qrbn]?")
private fun String.validPoints(max: Int = 1000): Boolean {
    val n = toIntOrNull() ?: return false
    return n in 0..max && n.toString() == this
}

private fun ArcadePost.validValue(): Boolean {
    if (action == ArcadeAction.Vote && game != ArcadeGame.Sketch) return false
    if (action == ArcadeAction.Reveal && game != ArcadeGame.Friends) return false
    return when (game) {
        ArcadeGame.Draw -> value.validPoints(31)
        ArcadeGame.Cup -> value.split('.', limit = 4).let { it.size == 3 && it.all { s -> s.validPoints() } }
        ArcadeGame.Chess -> value.length in 4..1439 && value.split('.', limit = 241).let { turns ->
            turns.size <= 240 && turns.all { moveFormat.matches(it) }
        }
        ArcadeGame.Stars -> value.length in 1..36 && value.all { it in '1'..'6' }
        ArcadeGame.Sketch -> drawingFormat.matches(value) && value.any { it != '0' }
        ArcadeGame.Dare -> value.validPoints(2)
        ArcadeGame.Either -> value.validPoints(1)
        ArcadeGame.Friends -> if (root) value == "?" else value.length == 5 && value.all { it in '0'..'2' }
        ArcadeGame.Escape -> value.length in 1..4 && value.all { it in '0'..'3' }
        else -> value.validPoints()
    }
}

internal fun arcadePost(text: String): ArcadePost? {
    if (text.length !in 30..1630 || "\nVA1 " !in text) return null
    val fields = text.substringAfter("\nVA1 ").split(' ', limit = 6)
    if (fields.size != 5 || !keyFormat.matches(fields[1])) return null
    val game = ArcadeGame.entries.firstOrNull { it.name == fields[0] } ?: return null
    val action = ArcadeAction.entries.firstOrNull { it.name == fields[2] } ?: return null
    if (fields[3] != "-" && dailyMode(fields[3]) != game) return null
    val post = ArcadePost(game, fields[1], action, fields[4], fields[3])
    return post.takeIf { it.validValue() && it.body() == text }
}

internal data class ArcadeEvent(val sender: String, val own: Boolean, val post: ArcadePost) {
    val who get() = if (own) "You" else sender
    override fun toString() = "ArcadeEvent(private)"
}

internal class ArcadeRound(val root: ArcadePost) {
    private val events = mutableListOf<ArcadeEvent>()
    val players get() = events.filter { it.post.action == ArcadeAction.Open || it.post.action == ArcadeAction.Play }
    val votes get() = events.filter { it.post.action == ArcadeAction.Vote }
    val reveal get() = events.firstOrNull { it.post.action == ArcadeAction.Reveal }
    val mine get() = players.firstOrNull { it.own }
    val host get() = events.first()
    val last get() = events.lastOrNull()?.post
    private val game get() = root.game
    var chess = if (game == ArcadeGame.Chess) ArcadeChess() else null
        private set
    var stars = if (game == ArcadeGame.Stars) ArcadeGravity() else null
        private set
    val outcome: String? get() = when (game) {
        ArcadeGame.Chess -> chess?.outcome ?: if (events.size == 240) "Draw · 240 moves" else null
        ArcadeGame.Stars -> stars?.outcome
        ArcadeGame.Escape -> if (events.size == 4) "Room unlocked" else null
        else -> null
    }
    val due: Boolean get() = when {
        game.board -> outcome == null && if (events.size == 1) !host.own else events[events.size % 2].own
        game == ArcadeGame.Escape -> outcome == null
        game == ArcadeGame.Friends -> reveal == null && (mine == null || (host.own && events.size > 1))
        game == ArcadeGame.Sketch -> mine == null || (events.any { !it.own } && votes.none { it.own })
        else -> mine == null
    }
    val status: String get() = when {
        game.board -> outcome ?: if (due) "Your move" else "Waiting for the next move"
        game == ArcadeGame.Escape -> outcome ?: "Next lock · ${events.size + 1} of 4"
        game == ArcadeGame.Sketch -> "${players.size} drawings · ${votes.size} votes"
        game == ArcadeGame.Friends && reveal == null -> "${players.size - 1} predictions"
        game.mode == ArcadeMode.Party -> "${players.size} answers"
        else -> "${players.size} playing" + if (mine == null) " · Your turn" else ""
    }

    /** Only the first valid reply occupies a slot. Board moves strictly extend the prior history.
     * A participant other than the two seated players cannot move on their behalf. */
    fun accept(event: ArcadeEvent, commit: Boolean = true): Boolean {
        val p = event.post
        if (p.key != root.key || p.day != root.day || p.game != game ||
            p.root != events.isEmpty() || (p.root && p != root) || !p.validValue()) return false
        fun sameAuthor(a: ArcadeEvent) = (event.own && a.own) || (event.sender.isNotEmpty() && a.sender == event.sender)
        val history = last?.value.orEmpty()
        if (game.board) {
            if (events.size == 1 && sameAuthor(host)) return false
            if (events.size >= 2 && !sameAuthor(events[events.size % 2])) return false
            if (game == ArcadeGame.Chess) {
                val turn = p.value.substringAfterLast('.')
                if (p.value != (if (history.isEmpty()) turn else "$history.$turn")) return false
                val next = chess?.play(turn) ?: return false
                if (commit) chess = next
            } else {
                if (p.value != history + p.value.last()) return false
                val next = stars?.play(p.value.last() - '1') ?: return false
                if (commit) stars = next
            }
        } else if (game == ArcadeGame.Escape) {
            val index = history.length
            if (index >= 4 || p.value != history + escapeLock(root.key, index).correct) return false
        } else if (p.action == ArcadeAction.Vote) {
            if (votes.size >= 100 || votes.any(::sameAuthor) || players.none { !sameAuthor(it) && it.post.value == p.value }) return false
        } else if (p.action == ArcadeAction.Reveal) {
            if (!sameAuthor(host) || events.size < 2 || reveal != null) return false
        } else {
            if (players.any(::sameAuthor) || players.size >= 100) return false
            if (game == ArcadeGame.Sketch && players.any { it.post.value == p.value }) return false
            if (game == ArcadeGame.Friends && reveal != null) return false
        }
        if (commit) events.add(event)
        return true
    }

    fun canPost(post: ArcadePost) = accept(ArcadeEvent("", true, post), false)

    /** A point table for the visible chat. Results are friendly, self-reported scores. */
    fun score(row: ArcadeEvent): Int = when (game) {
        ArcadeGame.Draw -> pokerScore(pokerCards(root.course, row.post.value.toInt()))
        ArcadeGame.Cup -> row.post.value.split('.').sumOf { it.toInt() }
        ArcadeGame.Friends -> if (row == host) -1 else
            reveal?.let { answer -> row.post.value.indices.count { row.post.value[it] == answer.post.value[it] } } ?: 0
        ArcadeGame.Sketch -> votes.count { it.post.value == row.post.value }
        else -> row.post.value.toIntOrNull() ?: 0
    }

    fun rankings(): List<Pair<ArcadeEvent, Int>> {
        if (!game.competitive) return emptyList()
        if (game.board) {
            val result = outcome ?: return emptyList()
            if (result.startsWith("Draw")) return emptyList()
            val winner = if (result.startsWith("Sky") || result.startsWith("White")) 0 else 1
            return listOf(events[winner] to 1, events[1 - winner] to 0)
        }
        if ((game == ArcadeGame.Friends && reveal == null) ||
            (game == ArcadeGame.Sketch && votes.isEmpty())) return emptyList()
        return players.map { it to score(it) }.filter { it.second >= 0 }.sortedByDescending { it.second }
    }

    override fun toString() = "ArcadeRound(private)"
}

internal fun arcadeRounds(messages: List<MessengerMessage>): List<ArcadeRound> {
    val grouped = messages.asSequence().filter { "\nVA1 " in it.text && it.togetherVisible() }
        .distinctBy { it.id }.mapNotNull { message ->
            arcadePost(message.text)?.let { ArcadeEvent(message.sender, message.own, it) }
        }.groupBy { it.post.key }
    return grouped.values.mapNotNull { group ->
        val opening = group.singleOrNull { it.post.root } ?: return@mapNotNull null
        val round = ArcadeRound(opening.post)
        if (!round.accept(opening)) return@mapNotNull null
        group.dropWhile { it !== opening }.drop(1).forEach { round.accept(it) }
        round
    }.asReversed()
}

internal fun arcadeReviewIssue(text: String, messages: List<MessengerMessage>): String? {
    val p = arcadePost(text) ?: return null
    val matching = messages.filter { " ${p.key} " in it.text }
    if (p.root) {
        if (matching.none { it.togetherVisible() && arcadePost(it.text)?.key == p.key } &&
            ArcadeRound(p).canPost(p)) return null
    } else if (arcadeRounds(matching).singleOrNull { it.root.key == p.key }?.canPost(p) == true) return null
    return "This game has changed. Reopen it in the game room before taking your turn."
}

internal fun arcadePending(messages: List<MessengerMessage>): Int =
    arcadeRounds(messages).count { it.due } + togetherThreads(messages).count { it.card.kind.game && it.mine == null }
