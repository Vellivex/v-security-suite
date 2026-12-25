package com.vellivex.messenger

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val arcadeBlue = Color(0xFF85D8FF)
internal val arcadeMint = Color(0xFF6FF3D5)
internal val arcadeGold = Color(0xFFFFD178)
internal val arcadeCoral = Color(0xFFFF967C)
internal val arcadeNavy = Color(0xFF0A1B32)
internal val arcadePanel = Color(0xFF163251)
internal val arcadeShape = RoundedCornerShape(18.dp)

/** One device setting only. No chat identifiers, score history or activity log in preferences. */
@Composable
internal fun rememberGamesHidden(): MutableState<Boolean> {
    val app = LocalContext.current.applicationContext
    val prefs = remember(app) { app.getSharedPreferences("messenger-game-controls", Context.MODE_PRIVATE) }
    val state = remember(prefs) { mutableStateOf(prefs.getBoolean("hidden", false)) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { source, key ->
            if (key == "hidden" || key == null) state.value = source.getBoolean("hidden", false)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return remember(prefs) {
        object : MutableState<Boolean> by state {
            override var value: Boolean
                get() = state.value
                set(next) {
                    state.value = next
                    prefs.edit().putBoolean("hidden", next).apply()
                }
            override fun component2(): (Boolean) -> Unit = { value = it }
        }
    }
}

@Composable
internal fun ArcadeButton(title: String, enabled: Boolean = true, action: () -> Unit) {
    Button(onClick = action, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        colors = ButtonDefaults.buttonColors(containerColor = arcadeMint, contentColor = arcadeNavy)) {
        Text(title, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun MedalHero(title: String, caption: String, prize: Boolean = false) {
    Row(Modifier.fillMaxWidth().clip(arcadeShape).background(Brush.linearGradient(
        if (prize) listOf(Color(0xFF493126), Color(0xFF252743))
        else listOf(Color(0xFF113E63), Color(0xFF112A50))
    )).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        val tint = if (prize) arcadeGold else arcadeMint
        Canvas(Modifier.size(46.dp)) {
            val n = size.width
            drawCircle(tint.copy(.12f))
            drawCircle(tint.copy(.35f), n * .44f, style = Stroke(n * .025f))
            drawArc(tint, 0f, 180f, true, Offset(n * .28f, n * .1f), Size(n * .44f, n * .51f))
            for (x in listOf(.28f, .72f))
                drawCircle(tint, n * .09f, Offset(n * x, n * .438f), style = Stroke(n * .037f))
            drawLine(tint, Offset(n * .5f, n * .56f), Offset(n * .5f, n * .72f), n * .055f)
            drawLine(tint, Offset(n * .37f, n * .72f), Offset(n * .63f, n * .72f), n * .052f, StrokeCap.Round)
            drawLine(Color.White.copy(.7f), Offset(n * .389f, n * .399f), Offset(n * .435f, n * .49f),
                n * .032f, StrokeCap.Round)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = VxWhite, fontWeight = FontWeight.Bold, fontSize = 19.sp, lineHeight = 23.sp)
            Text(caption, color = tint, fontSize = 14.sp, lineHeight = 19.sp)
        }
    }
}

@Composable
private fun IllustratedGame(game: ArcadeGame, select: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(arcadeShape)
        .background(Brush.horizontalGradient(listOf(arcadePanel, Color(0xFF12263F))))
        .clickable(role = Role.Button, onClick = select).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ArcadeIllustration(game)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(game.title, color = VxWhite, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text(game.description, color = Color(0xFFC4D8ED), fontSize = 13.sp, lineHeight = 17.sp)
        }
        Text("›", color = arcadeMint, fontSize = 24.sp)
    }
}

private enum class GameShelf(val title: String) {
    Home("Game room"), Sports("Sports & reflexes"), Table("Table games"), Party("Play together"),
    Scores("Trophies & standings"), History("Games in this chat")
}

private data class ArcadeAttempt(val post: ArcadePost, val previous: ArcadePost? = null)

@Composable
internal fun MessengerArcade(
    session: TogetherSession, messages: List<MessengerMessage>, timed: Boolean,
    earlier: ((Boolean, (EarlierSearchResult) -> Unit) -> Unit)? = null, busy: Boolean = false,
) {
    val rounds = remember(messages) { arcadeRounds(messages) }
    val current = session.arcadeKey?.let { key -> rounds.firstOrNull { it.root.key == key } }
    var shelf by remember(session) { mutableStateOf(GameShelf.Home) }
    var attempt by remember(session) { mutableStateOf<ArcadeAttempt?>(null) }
    fun open(r: ArcadeRound) { session.arcadeKey = r.root.key; attempt = null }
    fun start(game: ArcadeGame, day: String = "-") {
        session.arcadeKey = null
        attempt = ArcadeAttempt(ArcadePost(game, roundKey(), day = day))
    }
    fun menu() {
        if (attempt == null && session.arcadeKey == null) shelf = GameShelf.Home
        attempt = null
        session.arcadeKey = null
    }
    var lookingBack by remember(session) { mutableStateOf(false) }
    var history by remember(session) { mutableStateOf(EarlierSearchResult.More) }
    val earlierGames: @Composable () -> Unit = {
        when {
            history == EarlierSearchResult.Start -> TogetherHint("Start of conversation reached.")
            history == EarlierSearchResult.Limit -> TogetherHint("Reached the chat search limit of 5,000 messages.")
            earlier != null -> OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy && !lookingBack,
                onClick = {
                    if (!lookingBack && !busy) {
                        lookingBack = true
                        earlier(true) { result -> lookingBack = false; history = result }
                    }
                }) {
                Text(when {
                    lookingBack -> "Looking back…"
                    history == EarlierSearchResult.Retry -> "Try earlier messages again"
                    else -> "Load up to 500 earlier messages"
                }, color = arcadeBlue)
            }
        }
    }
    val currentAttempt = attempt
    val anchor = remember { BringIntoViewRequester() }
    Spacer(Modifier.fillMaxWidth().height(1.dp).bringIntoViewRequester(anchor))
    LaunchedEffect(currentAttempt, session.arcadeKey, shelf) { anchor.bringIntoView() }
    if (currentAttempt != null || shelf != GameShelf.Home || session.arcadeKey != null) {
        TextButton(onClick = ::menu, contentPadding = PaddingValues(0.dp)) {
            Text(if (currentAttempt != null || session.arcadeKey != null) "‹  ${shelf.title}" else "‹  Game room",
                color = arcadeBlue, fontWeight = FontWeight.Bold)
        }
    }
    if (timed) TogetherHint("Practice only. Your message timer stays on.")
    if (session.original.isNotEmpty()) TogetherHint("Your draft is safe. Finish it before posting a separate game.")
    val canShare = !timed && session.original.isEmpty()
    val review: (ArcadePost) -> Unit = { if (canShare) session.review(it.body()) }
    when {
        session.arcadeKey != null && current == null -> {
            TogetherHint("This round is missing or has changed. It needs the opening challenge and earlier turns in this chat.")
            earlierGames()
        }
        currentAttempt != null -> key(currentAttempt) {
            val post = currentAttempt.post
            val game = post.game
            val previous = currentAttempt.previous
            if (previous != null && (game.board || game == ArcadeGame.Escape) && current?.last != previous ||
                (current != null && !current.due)) {
                TogetherHint("Another player updated the game. Reopen the board to see the new turn.")
                current?.let { ArcadeButton("View game") { open(it) } }
            } else {
                Text(post.label, color = VxWhite, fontWeight = FontWeight.Bold, fontSize = 21.sp)
                var finished by remember { mutableStateOf<ArcadePost?>(null) }
                val submit: (String) -> Unit = { result -> finished = post.copy(value = result) }
                val ready = finished
                if (ready != null) {
                    MedalHero(ready.detail, if (canShare) "Ready to review" else "Practice complete", true)
                    if (game == ArcadeGame.Sketch) ArcadePicture(ready.value)
                    if (game == ArcadeGame.Draw) TogetherValue(pokerCards(ready.course, ready.value.toInt())
                        .joinToString("   ") { cardLabel(it) })
                    if (game.board) ArcadeBoardPreview(current, ready)
                    if (canShare) {
                        TogetherHint("Your result or move is visible to everyone in this chat. You choose when to send it.")
                        val issue = arcadeReviewIssue(ready.body(), messages)
                        if (issue == null) ArcadeButton(if (post.root) "Review challenge" else "Review reply") { review(ready) }
                        else if (game == ArcadeGame.Sketch && current?.players?.any { it.post.value == ready.value } == true)
                            TogetherHint("This picture is already in the round. Draw something different so votes can tell them apart.")
                        else TogetherHint(issue)
                    }
                    if (game.board && !canShare) TogetherHint("Send each move in an untimed chat to continue with a friend.")
                    OutlinedButton(onClick = { finished = null }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (game.board) "Choose another move" else "Try again", color = arcadeBlue)
                    }
                } else when {
                    game.board -> ArcadeBoardPlay(current, post, submit)
                    game == ArcadeGame.Hockey -> ArcadeHockey(post.course) { submit(it.toString()) }
                    skillGame(game) -> ArcadeSportPlay(game, post.course) { submit(it.toString()) }
                    else -> ArcadeOther(post, current, submit)
                }
            }
        }
        current != null -> ArcadeThread(current, canShare, reference = { p -> review(p) },
            play = { action -> attempt = ArcadeAttempt(current.root.copy(action = action, value = ""), current.last) },
            rematch = { start(current.root.game) })
        shelf == GameShelf.Home -> {
            MedalHero("Game room", "Challenge this chat or practise on this phone")
            val pending = rounds.filter { it.due }
            pending.firstOrNull()?.let {
                TogetherTile("Your turn · " + it.root.label, it.status, true) { open(it) }
            }
            if (rounds.isNotEmpty() || earlier != null) TogetherTile("Games in this chat",
                if (rounds.isNotEmpty()) "${pending.size} waiting for you · ${rounds.size} rounds" else "Find earlier challenges"
            ) { shelf = GameShelf.History }
            TogetherHeading("Featured")
            val today = arcadeToday()
            val daily = requireNotNull(dailyMode(today))
            val existing = rounds.firstOrNull { it.root.day == today }
            TogetherTile("Daily challenge", daily.title + " · " +
                (existing?.status ?: "New course each day at midnight UTC"), true) {
                val day = arcadeToday()
                val live = rounds.firstOrNull { it.root.day == day }
                if (live != null) open(live) else start(requireNotNull(dailyMode(day)), day)
            }
            TogetherTile("Group tournament", ArcadeGame.Cup.description, true) { start(ArcadeGame.Cup) }
            TogetherTile("Trophies & standings", "Your achievements and the chat leaderboard") { shelf = GameShelf.Scores }
            TogetherHeading("Choose a game")
            TogetherTile("Sports & reflexes", "Boxing, pool, darts, bowling, fishing, golf, air hockey, racing and more") {
                shelf = GameShelf.Sports
            }
            TogetherTile("Table games", "Chess, four in a row, five-card poker and naval search") {
                shelf = GameShelf.Table
            }
            TogetherTile("Play together", "Quiz, escape rooms, drawings, friendship and party games") {
                shelf = GameShelf.Party
            }
            TogetherHint("Take turns in your own time. All in this chat can read the plays. Friendly scores use visible messages only and can change if chat history changes. No prizes or real money.")
            TogetherHint("Arm wrestling, target range and penalty shootout are on the Together screen.")
        }
        shelf == GameShelf.Scores -> {
            ArcadeStandings(rounds, messages)
            earlierGames()
        }
        shelf == GameShelf.History -> {
            var count by remember { mutableIntStateOf(24) }
            var waiting by remember { mutableStateOf(false) }
            val shown = remember(rounds, waiting) {
                if (waiting) rounds.filter { it.due } else rounds.sortedByDescending { it.due }
            }
            TogetherHeading(if (waiting) "Waiting for you" else "Loaded rounds · waiting first")
            TogetherHint("A game needs its opening message. Load earlier chat pages if a game is missing.")
            earlierGames()
            if (rounds.isNotEmpty()) TextButton(onClick = { waiting = !waiting; count = 24 }) {
                Text(if (waiting) "Show all games" else "Only show my turns", color = arcadeBlue)
            }
            if (shown.isEmpty()) TogetherHint(if (waiting) "You’re up to date." else "No games on these pages.")
            shown.take(count).forEach {
                TogetherTile(it.root.label, it.status, it.due) { open(it) }
            }
            if (count < shown.size) ArcadeButton("Show more games") { count += 24 }
        }
        else -> {
            TogetherHeading(shelf.title)
            val games = when (shelf) {
                GameShelf.Sports -> ArcadeGame.entries.filter { it == ArcadeGame.Hockey || skillGame(it) }
                GameShelf.Table -> listOf(ArcadeGame.Chess, ArcadeGame.Stars, ArcadeGame.Draw, ArcadeGame.Fleet)
                else -> listOf(ArcadeGame.Trivia, ArcadeGame.Friends, ArcadeGame.Sketch, ArcadeGame.Escape, ArcadeGame.Dare, ArcadeGame.Either)
            }
            games.forEach { game -> IllustratedGame(game) { start(game) } }
        }
    }
}

@Composable
private fun ArcadeThread(
    round: ArcadeRound, canShare: Boolean, reference: (ArcadePost) -> Unit,
    play: (ArcadeAction) -> Unit, rematch: () -> Unit,
) {
    val game = round.root.game
    val players = round.players
    val rankings = round.rankings()
    val first = rankings.firstOrNull()?.second
    val reveal = round.reveal
    MedalHero(round.root.label, round.status)
    when {
        game.board -> {
            ArcadeBoardPreview(round, null)
            TogetherHint("${round.host.who} started. " +
                if (players.size > 1) "${players[1].who} took the second seat." else "The first valid reply takes the second seat.")
        }
        game == ArcadeGame.Escape -> {
            TogetherValue(round.root.detail.substringBefore(" ·") + "\n" + players.mapIndexed { i, p ->
                "Lock ${i + 1}  ·  ${p.who}"
            }.joinToString("\n"))
            TogetherHint("Anyone in this chat can solve the next lock. Play as a team.")
        }
        game == ArcadeGame.Friends -> {
            if (reveal == null) {
                TogetherHint(if (round.host.own) "Let your friends post predictions before revealing your answers. Revealing closes guesses."
                    else "Predict ${round.host.who}’s choices. Once the host reveals, the round closes.")
                if (players.size > 1) TogetherValue(players.drop(1).joinToString("\n") { it.who + " guessed" })
            } else {
                TogetherHeading("${round.host.who} chose")
                TogetherValue(friendshipDeck(round.root.key).mapIndexed { i, question ->
                    question.ask + " · " + question.choices[reveal.post.value[i] - '0']
                }.joinToString("\n"))
            }
        }
        game.mode == ArcadeMode.Party -> {
            val choices = partyCard(game, round.root.key)
            val names = if (choices.dare) listOf("Truth", "Dare", "Pass") else listOf(choices.first, choices.second)
            names.forEachIndexed { i, name ->
                TogetherValue(name + " · " + players.count { it.post.value == i.toString() })
            }
            TogetherHint("Only share what you’re comfortable posting. Continue in the chat.")
        }
    }
    if (round.due && (game != ArcadeGame.Sketch || round.mine == null)) {
        val label = when {
            game == ArcadeGame.Friends && round.host.own -> "Reveal my answers"
            game == ArcadeGame.Escape -> "Try the next lock"
            game.board -> "Choose my move"
            else -> "Take my turn"
        }
        ArcadeButton(label) {
            play(if (game == ArcadeGame.Friends && round.host.own) ArcadeAction.Reveal else ArcadeAction.Play)
        }
    }
    if (game == ArcadeGame.Sketch) {
        TogetherHeading("Draw · " + drawingPrompt(round.root.key))
        TogetherHint("One vote per player. You can vote for someone else’s picture. Votes are visible.")
        var limit by remember { mutableIntStateOf(6) }
        players.take(limit).forEach { row ->
            TogetherValue(row.who + " · Votes " + round.votes.count { it.post.value == row.post.value })
            ArcadePicture(row.post.value)
            if (canShare && !row.own && round.votes.none { it.own }) {
                ArcadeButton("Review vote for " + row.who) {
                    reference(round.root.copy(action = ArcadeAction.Vote, value = row.post.value))
                }
            }
        }
        if (players.size > limit) ArcadeButton("More drawings") { limit += 6 }
    } else if (rankings.isNotEmpty() && !game.board) {
        TogetherHeading("Standings")
        rankings.forEach { (entry, score) ->
            val label = when (game) {
                ArcadeGame.Friends -> "$score / 5"
                ArcadeGame.Draw -> pokerName(pokerCards(round.root.course, entry.post.value.toInt()))
                ArcadeGame.Cup -> "$score pts · " + entry.post.value.replace(".", " + ")
                else -> "$score pts"
            }
            TogetherValue(entry.who + (if (first == score && rankings.size > 1) "  ★" else "") + "  ·  " + label)
        }
    }
    TogetherTile("Start rematch", "Fresh round of " + game.title) { rematch() }
    TogetherHint("Only visible eligible messages count. Scores are friendly and self-reported.")
}

private class RosterScore(val name: String, val own: Boolean) {
    var wins = 0
    var played = 0
    override fun toString() = "RosterScore(private)"
}

@Composable
private fun ArcadeStandings(rounds: List<ArcadeRound>, messages: List<MessengerMessage>) {
    val top = remember(rounds, messages) {
        val byPlayer = mutableMapOf<String, RosterScore>()
        fun note(sender: String, own: Boolean, won: Boolean) {
            val entry = byPlayer.getOrPut(sender) { RosterScore(if (own) "You" else sender, own) }
            entry.played++
            if (won) entry.wins++
        }
        for (r in rounds) {
            val ranking = r.rankings()
            if (ranking.size >= 2) ranking.forEach { (event, value) ->
                note(event.sender, event.own, ranking.first().second == value)
            }
        }
        for (thread in togetherThreads(messages).filter { it.card.kind.game && it.results.size >= 2 })
            for (result in thread.results)
                note(result.message.sender, result.message.own, thread.results.first().card.score == result.card.score)
        byPlayer.values.sortedWith(compareByDescending<RosterScore> { it.wins }.thenByDescending { it.played })
    }
    val you = top.firstOrNull { it.own }
    val games = rounds.filter { it.mine != null }
    val classic = remember(messages) { togetherThreads(messages).filter { it.card.kind.game && it.mine != null } }
    val variety = games.map { it.root.game }.distinct().size + classic.map { it.card.kind }.distinct().size
    val daily = games.map { it.root.day }.filter { it != "-" }.distinct().size
    val wins = you?.wins ?: 0
    val awards = listOf(
        Award("First podium", "Win a round", wins, 1),
        Award("Five wins", "Win five rounds", wins, 5),
        Award("Daily regular", "Play on three daily courses", daily, 3),
        Award("All-rounder", "Play five different games", variety, 5),
        Award("Tournament finisher", "Finish all three events", games.count { it.root.game == ArcadeGame.Cup }, 1),
        Award("Escape artist", "Help to unlock a room", games.count { it.root.game == ArcadeGame.Escape && it.outcome != null }, 1)
    )
    MedalHero("Your trophy shelf", "${awards.count { it.earned }} / ${awards.size} trophies · " + winLabel(wins), true)
    Column(Modifier.fillMaxWidth().clip(arcadeShape).background(arcadeNavy).padding(15.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)) {
        for (award in awards) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text((if (award.earned) "★   " else "☆   ") + award.title,
                        color = if (award.earned) arcadeGold else arcadeBlue, fontWeight = FontWeight.Bold)
                    Text(award.goal, color = Color(0xFFC4D8ED), fontSize = 13.sp, lineHeight = 17.sp)
                }
                Text(if (award.earned) "Earned" else "${award.count} / ${award.needed}",
                    color = if (award.earned) arcadeGold else arcadeBlue, fontSize = 13.sp)
            }
        }
    }
    TogetherHeading("Leaderboard · this chat")
    TogetherHint("Includes the three Together sports. At least two ranked entries are needed. Equal top scores share first place. Removing messages can change the table and your trophies.")
    if (top.isEmpty()) TogetherHint("Play a round with a friend to start the leaderboard.")
    top.take(100).forEach { row ->
        val place = top.indexOfFirst { it.wins == row.wins } + 1
        TogetherValue("$place   ${row.name}\n" + winLabel(row.wins) + " in " +
            if (row.played == 1) "1 round" else "${row.played} rounds")
    }
}

private data class Award(val title: String, val goal: String, val count: Int, val needed: Int) {
    val earned get() = count >= needed
}

private fun winLabel(wins: Int) = if (wins == 1) "1 win" else "$wins wins"
