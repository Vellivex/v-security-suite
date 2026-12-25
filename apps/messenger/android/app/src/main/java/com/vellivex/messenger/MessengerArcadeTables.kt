package com.vellivex.messenger

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

@Composable
private fun Grid(n: Int, tile: @Composable (Int, Modifier) -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 440.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(arcadePanel)) {
            repeat(n) { y ->
                Row(Modifier.fillMaxWidth()) {
                    repeat(n) { x -> tile(y * n + x, Modifier.weight(1f).aspectRatio(1f)) }
                }
            }
        }
    }
}

private val chessChars = mapOf('K' to "♚", 'Q' to "♛", 'R' to "♜", 'N' to "♞", 'B' to "♝", 'P' to "♟")
private val chessNames = mapOf('K' to "king", 'Q' to "queen", 'R' to "rook", 'N' to "knight", 'B' to "bishop", 'P' to "pawn")

@Composable
private fun ChessTable(board: ArcadeChess, history: String, submit: ((String) -> Unit)?) {
    var selected by remember(board) { mutableIntStateOf(-1) }
    var promotion by remember(board) { mutableIntStateOf(-1) }
    var letters by remember { mutableStateOf(false) }
    val targets = remember(board, selected, submit == null) {
        if (submit != null && selected >= 0) board.destinations(selected) else emptyList()
    }
    val head = if (history.isEmpty()) "" else "$history."
    val latest = history.substringAfterLast('.')
    TogetherHeading(board.outcome ?: ("${board.side} to play" + if (board.check) " · Check" else ""))
    if (submit != null) TogetherHint("Select one of your pieces, then a marked square. White starts at the bottom. Send each move in the chat.")
    Grid(8) { idx, modifier ->
        val p = board.tiles[idx]
        val square = chessTile(idx)
        val label = square + " " + when {
            p == '.' -> "empty"
            else -> (if (p.isUpperCase()) "white " else "black ") + chessNames[p.uppercaseChar()]
        }
        val mine = p != '.' && p.isUpperCase() == board.white
        val target = idx in targets
        val tone = when {
            idx == selected -> Color(0xFF327DB0)
            square in latest -> Color(0xFF597469)
            (idx / 8 + idx % 8) % 2 == 0 -> Color(0xFF8198AE)
            else -> Color(0xFF516B84)
        }
        val action = if (submit != null && (mine || target)) Modifier.clickable(role = Role.Button) {
            promotion = -1
            when {
                mine -> selected = if (selected == idx) -1 else idx
                selected < 0 -> Unit
                board.promotes(selected, idx) -> promotion = idx
                else -> submit(head + chessTile(selected) + square)
            }
        } else Modifier
        Box(modifier.background(tone).then(action).testTag("arcade_chess_$square")
            .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
            if (p != '.') Text(if (letters) p.uppercaseChar().toString() else chessChars[p.uppercaseChar()].orEmpty(),
                fontSize = if (letters) 17.sp else 22.sp, color = if (p.isUpperCase()) Color.White else Color(0xFF040C17),
                fontWeight = FontWeight.Bold, maxLines = 1)
            if (target) Canvas(Modifier.fillMaxSize()) {
                val r = size.minDimension * .4f
                if (p == '.') drawCircle(arcadeMint, r * .36f)
                else drawCircle(arcadeGold, r, style = Stroke(r * .16f))
            }
        }
    }
    if (promotion >= 0 && selected >= 0 && submit != null) {
        TogetherHeading("Promote this pawn")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (type in "qrbn") {
                Button(onClick = { submit(head + chessTile(selected) + chessTile(promotion) + type) },
                    contentPadding = PaddingValues(4.dp), modifier = Modifier.weight(1f)) {
                    Text(type.uppercaseChar().toString(), Modifier.semantics {
                        contentDescription = chessNames[type.uppercaseChar()].orEmpty()
                    })
                }
            }
        }
    }
    TextButton(onClick = { letters = !letters }) { Text(if (letters) "Show symbols" else "Use piece letters", color = arcadeBlue) }
    if (history.isNotBlank()) TogetherHint("Last moves · " + history.split('.').takeLast(10).joinToString("  "))
    TogetherHint("The first valid reply plays Black. A draw is automatic for stalemate, bare mating material, three repetitions, 50 moves without a pawn move or capture, or 240 individual turns.")
}

@Composable
private fun GravityTable(board: ArcadeGravity, history: String, submit: ((String) -> Unit)?) {
    TogetherHeading(board.outcome ?: (if (board.side == 'A') "Sky to play" else "Coral to play"))
    if (submit != null) TogetherHint("Tap a lane. Four stars along any row, column or diagonal win. Send each turn.")
    Grid(6) { idx, modifier ->
        val lane = idx % 6
        val value = board.tiles[idx]
        val action = if (submit != null && board.tiles[lane] == '.')
            Modifier.clickable(role = Role.Button) { submit(history + (lane + 1)) } else Modifier
        val piece = when (value) { 'A' -> "sky"; 'B' -> "coral"; else -> "empty" }
        Box(modifier.then(action).testTag("arcade_lane_$idx").semantics {
            contentDescription = "Lane ${lane + 1}, row ${idx / 6 + 1}, $piece"
        }, contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val r = size.minDimension * .424f
                drawCircle(when (value) {
                    'A' -> arcadeBlue; 'B' -> arcadeCoral; else -> arcadeNavy
                }, r)
                if (idx in board.line) drawCircle(Color.White, r, style = Stroke(r * .13f))
            }
            if (value != '.') Text(if (value == 'A') "★" else "✦", fontSize = 22.sp, color = arcadeNavy)
            else if (idx < 6) Text((lane + 1).toString(), fontSize = 13.sp, color = arcadeBlue)
        }
    }
}

@Composable
internal fun ArcadeBoardPlay(current: ArcadeRound?, post: ArcadePost, submit: (String) -> Unit) {
    val history = current?.last?.value.orEmpty()
    if (post.game == ArcadeGame.Chess)
        ChessTable(current?.chess ?: remember { ArcadeChess() }, history, submit)
    else GravityTable(current?.stars ?: remember { ArcadeGravity() }, history, submit)
}

@Composable
internal fun ArcadeBoardPreview(round: ArcadeRound?, pending: ArcadePost?) {
    val post = pending ?: round?.last ?: return
    if (post.game == ArcadeGame.Chess) {
        val board = remember(round, pending) {
            val current = round?.chess ?: ArcadeChess()
            if (pending == null) current else current.play(post.value.substringAfterLast('.'))
        }
        if (board != null) ChessTable(board, post.value, null)
    } else {
        val board = remember(round, pending) {
            val current = round?.stars ?: ArcadeGravity()
            if (pending == null) current else current.play(post.value.last() - '1')
        }
        if (board != null) GravityTable(board, post.value, null)
    }
}

@Composable
private fun PokerDraw(seed: String, submit: (String) -> Unit) {
    var kept by remember { mutableIntStateOf(0) }
    val cards = remember(seed) { pokerCards(seed, 31) }
    TogetherHint("Everyone gets the same opening hand and replacement cards. Tap cards to keep, then replace all others once. Best five-card hand wins. No bets or money.")
    TogetherHeading(pokerName(cards))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        cards.forEachIndexed { i, id ->
            val chosen = kept and (1 shl i) != 0
            Column(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(if (chosen) arcadeMint else Color.White)
                .clickable(role = Role.Checkbox) { kept = kept xor (1 shl i) }.padding(vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(cardLabel(id), color = if (id / 13 in listOf(1, 3)) Color(0xFFAD2141) else arcadeNavy,
                    fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Text(if (chosen) "Keep" else "Swap", color = arcadeNavy, fontSize = 12.sp)
            }
        }
    }
    ArcadeButton(if (kept == 31) "Keep all five" else "Draw ${5 - Integer.bitCount(kept)} cards") {
        submit(kept.toString())
    }
}

@Composable
private fun NavalSweep(seed: String, submit: (String) -> Unit) {
    val water = remember(seed) { fleetCells(seed) }
    var checked by remember { mutableStateOf(emptySet<Int>()) }
    val hits = checked.count { it in water }
    val done = checked.size >= 14 || hits == 7
    TogetherHint("Find three boats covering 7 tiles in 14 scans. A number shows how many occupied tiles touch that spot, including diagonals. Everyone gets the same bay.")
    TogetherHeading("${14 - checked.size} scans left  ·  $hits / 7 found")
    Grid(6) { idx, modifier ->
        val mark = idx in checked
        val hit = mark && idx in water
        val label = when {
            hit -> "★"
            mark -> sonar(seed, idx).toString()
            done && idx in water -> "×"
            else -> "·"
        }
        Box(modifier.padding(1.dp).background(if (hit) arcadeMint else if (mark) arcadePanel else arcadeNavy)
            .clickable(enabled = !mark && !done, role = Role.Button) { checked = checked + idx }
            .semantics { contentDescription = "Scan ${idx + 1} · $label" }, contentAlignment = Alignment.Center) {
            Text(label, color = when { hit -> arcadeNavy; done && !mark -> arcadeCoral; else -> arcadeBlue },
                fontWeight = FontWeight.Bold)
        }
    }
    if (done) ArcadeButton("Finish sweep") { submit(fleetPoints(hits, checked.size).toString()) }
}

@Composable
private fun QuizRun(seed: String, done: (Int) -> Unit) {
    val deck = remember(seed) { quizDeck(seed) }
    var index by remember { mutableIntStateOf(0) }
    var answer by remember { mutableIntStateOf(-1) }
    var points by remember { mutableIntStateOf(0) }
    val item = deck[index]
    TogetherHeading("Question ${index + 1} of 5  ·  $points points")
    TogetherValue(item.ask)
    if (answer < 0) item.choices.forEachIndexed { i, choice ->
        TogetherTile(choice, "Option " + ('A' + i)) {
            if (answer < 0) {
                answer = i
                if (i == item.correct) points += 200
            }
        }
    } else {
        TogetherValue(if (item.correct == answer) "Correct · +200" else "Answer · " + item.choices[item.correct])
        ArcadeButton(if (index == 4) "Finish quiz" else "Next question") {
            if (answer >= 0) {
                if (index == 4) done(points) else { index++; answer = -1 }
            }
        }
    }
}

@Composable
private fun Tournament(seed: String, submit: (String) -> Unit) {
    var scores by remember { mutableStateOf(emptyList<Int>()) }
    TogetherHeading("Group tournament · event ${scores.size + 1} of 3")
    TogetherHint("Everyone plays reaction sprint, darts and the quiz. Each event is worth 1,000 points. Highest total in this chat leads. Finish all three in one sitting.")
    if (scores.isNotEmpty()) TogetherValue("Running total · ${scores.sum()} / 3000")
    val event = scores.size
    val next: (Int) -> Unit = {
        if (event == scores.size) {
            if (event == 2) submit((scores + it).joinToString(".")) else scores = scores + it
        }
    }
    key(event) {
        when (event) {
            0 -> ArcadeSportPlay(ArcadeGame.Reaction, seed, next)
            1 -> ArcadeSportPlay(ArcadeGame.Darts, seed, next)
            else -> QuizRun(seed, next)
        }
    }
}

@Composable
private fun FriendlyPredictions(post: ArcadePost, submit: (String) -> Unit) {
    if (post.root) {
        TogetherHint("Invite friends to guess five choices about you. After one or more predictions arrive, come back to choose your answers and close the round. Your choices and their guesses are visible to everyone in the chat.")
        friendshipDeck(post.course).forEach { TogetherValue(it.ask) }
        ArcadeButton("Create invitation") { submit("?") }
    } else {
        val reveal = post.action == ArcadeAction.Reveal
        val questions = remember(post.key) { friendshipDeck(post.course) }
        var answers by remember { mutableStateOf("") }
        TogetherHint(if (reveal) "Choose your own answers. Posting them will close the guesses." else
            "Guess what the host likes. Your answers can be read in this chat.")
        if (answers.length < 5) {
            val n = answers.length
            val question = questions[n]
            TogetherHeading("${n + 1} of 5  ·  " + question.ask)
            question.choices.forEachIndexed { i, choice ->
                ArcadeButton(choice) { if (answers.length == n) answers += i }
            }
        } else {
            TogetherValue(questions.mapIndexed { i, q -> q.ask + " · " + q.choices[answers[i] - '0'] }.joinToString("\n"))
            ArcadeButton("Check my answers") { submit(answers) }
        }
        if (answers.isNotEmpty()) TextButton(onClick = { answers = answers.dropLast(1) }) { Text("Back one question", color = arcadeBlue) }
    }
}

@Composable
private fun EscapePuzzle(seed: String, previous: String, submit: (String) -> Unit) {
    val index = previous.length
    if (index >= 4) return
    val q = remember(seed, index) { escapeLock(seed, index) }
    var tried by remember { mutableStateOf(emptySet<Int>()) }
    TogetherHeading(escapeName(seed) + " · Lock ${index + 1} of 4")
    TogetherHint("Open a lock, post your progress and let anyone in this chat take the next one.")
    TogetherValue(q.ask)
    q.choices.forEachIndexed { i, choice ->
        ArcadeButton(if (i in tried) "$choice · Locked" else choice, i !in tried) {
            if (i == q.correct) submit(previous + i) else tried = tried + i
        }
    }
}

@Composable
private fun PartyChoice(game: ArcadeGame, seed: String, submit: (String) -> Unit) {
    val prompt = partyCard(game, seed)
    TogetherHint("Your choice goes to the draft first. Share your answer in chat if you like.")
    TogetherTile(if (prompt.dare) "Truth" else "Option A", prompt.first, true) { submit("0") }
    TogetherTile(if (prompt.dare) "Dare" else "Option B", prompt.second, true) { submit("1") }
    if (prompt.dare) ArcadeButton("Pass") { submit("2") }
}

@Composable
internal fun ArcadePicture(bits: String) {
    val cells = remember(bits) { sketchCells(bits) }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        PixelGrid(cells, Modifier.widthIn(max = 180.dp).fillMaxWidth().aspectRatio(1f))
    }
}

@Composable
private fun PixelGrid(cells: Set<Int>, modifier: Modifier) {
    Canvas(modifier.clip(arcadeShape).background(arcadeNavy)
        .semantics { contentDescription = "Pixel drawing, ${cells.size} filled squares" }) {
        val unit = size.width / 16
        for (i in 0..255) {
            val point = Offset(i % 16 * unit, i / 16 * unit)
            drawRect(if (i in cells) arcadeMint else arcadeBlue.copy(.19f), point,
                Size(unit, unit), style = if (i in cells) androidx.compose.ui.graphics.drawscope.Fill else Stroke(1f))
        }
    }
}

@Composable
private fun DrawingTable(seed: String, submit: (String) -> Unit) {
    var cells by remember { mutableStateOf(setOf<Int>()) }
    var erasing by remember { mutableStateOf(false) }
    TogetherHeading("Draw a " + drawingPrompt(seed).lowercase(java.util.Locale.UK))
    TogetherHint("Draw with your finger. Others can post a drawing and vote for a favourite. Only share a picture you want the whole chat to see.")
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        PixelGrid(cells, Modifier.widthIn(max = 320.dp).fillMaxWidth().aspectRatio(1f)
            .testTag("arcade_drawing").pointerInput(erasing) {
                fun tile(p: Offset): Int = (16 * p.x / size.width).toInt().coerceIn(0, 15) +
                    (16 * p.y / size.height).toInt().coerceIn(0, 15) * 16
                fun paint(i: Int) { cells = if (erasing) cells - i else cells + i }
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    var last = tile(down.position)
                    paint(last)
                    do {
                        val sample = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        sample.consume()
                        val now = tile(sample.position)
                        if (now != last) {
                            val dx = now % 16 - last % 16
                            val dy = now / 16 - last / 16
                            val steps = max(abs(dx), abs(dy))
                            for (i in 1..steps) paint(last + (dx.toFloat() * i / steps).roundToInt() +
                                (dy.toFloat() * i / steps).roundToInt() * 16)
                            last = now
                        }
                    } while (sample.pressed)
                }
            })
    }
    Row {
        TextButton(onClick = { erasing = !erasing }) { Text(if (erasing) "Switch to pencil" else "Switch to eraser", color = arcadeBlue) }
        TextButton(onClick = { cells = emptySet() }) { Text("Clear", color = arcadeCoral) }
    }
    ArcadeButton("Finish drawing", cells.isNotEmpty()) { submit(sketchBits(cells)) }
}

@Composable
internal fun ArcadeOther(post: ArcadePost, round: ArcadeRound?, submit: (String) -> Unit) {
    val seed = post.course
    when (post.game) {
        ArcadeGame.Draw -> PokerDraw(seed, submit)
        ArcadeGame.Fleet -> NavalSweep(seed, submit)
        ArcadeGame.Trivia -> QuizRun(seed) { submit(it.toString()) }
        ArcadeGame.Cup -> Tournament(seed, submit)
        ArcadeGame.Friends -> FriendlyPredictions(post, submit)
        ArcadeGame.Escape -> EscapePuzzle(seed, round?.last?.value.orEmpty(), submit)
        ArcadeGame.Dare, ArcadeGame.Either -> PartyChoice(post.game, seed, submit)
        ArcadeGame.Sketch -> DrawingTable(seed, submit)
        else -> Unit
    }
}
