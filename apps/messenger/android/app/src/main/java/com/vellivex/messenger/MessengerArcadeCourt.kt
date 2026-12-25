package com.vellivex.messenger

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val night = Color(0xFF071527)
private val sea = Color(0xFF11675C)
private val emerald = Color(0xFF27835D)
private val white = Color(0xFFF6FBFF)
private val translucent = white.copy(.18f)
private val cool = arcadeBlue
private val fire = arcadeCoral
private val sun = arcadeGold
private val fresh = arcadeMint

private val TablePoint.offset get() = Offset(x, y)

private fun DrawScope.border(x: Float, y: Float, w: Float, h: Float, r: Float, colour: Color, line: Float) {
    drawRoundRect(colour, Offset(x, y), Size(w, h), CornerRadius(r, r), style = Stroke(line))
}

private fun DrawScope.panel(x: Float, y: Float, w: Float, h: Float, r: Float, colour: Color) {
    drawRoundRect(colour, Offset(x, y), Size(w, h), CornerRadius(r, r))
}

private fun DrawScope.solidLine(a: Float, b: Float, c: Float, d: Float, colour: Color, width: Float) {
    drawLine(colour, Offset(a, b), Offset(c, d), width, StrokeCap.Round)
}

private fun DrawScope.ball(point: TablePoint, radius: Float, colour: Color) {
    drawCircle(night.copy(.4f), radius, Offset(point.x, point.y + radius * .16f))
    drawCircle(colour, radius, point.offset)
    drawCircle(white.copy(.56f), radius * .21f, Offset(point.x - radius * .29f, point.y - radius * .29f))
}

private fun DrawScope.court(colours: List<Color>, content: DrawScope.() -> Unit) {
    drawRect(Brush.verticalGradient(colours))
    scale(size.width / 1000f, size.height / 720f, pivot = Offset.Zero) { content() }
}

private fun DrawScope.glow(centre: Offset, radius: Float, colour: Color) {
    drawCircle(colour.copy(.09f), radius * 1.3f, centre)
    drawCircle(colour.copy(.19f), radius, centre)
    drawCircle(colour, radius * .82f, centre, style = Stroke(8f))
}

private fun DrawScope.rings(run: SportCourse, ms: Int, active: Boolean) {
    repeat(3) {
        val y = 200f + 126f * it
        solidLine(12f, y + 28f, 988f, y + 28f, night, 27f)
        solidLine(12f, y + 20f, 988f, y + 20f, if (it == 1) white else fire, 12f)
    }
    panel(0f, 508f, 1000f, 212f, 0f, Color(0xFF144269))
    // Head and padded guard, with two signal pads and a low duck zone.
    panel(326f, 354f, 348f, 174f, 89f, Color(0xFF134160))
    panel(437f, 264f, 126f, 160f, 48f, Color(0xFFAC6845))
    panel(387f, 104f, 226f, 264f, 104f, Color(0xFFDF9965))
    panel(379f, 92f, 242f, 149f, 82f, night)
    panel(402f, 169f, 196f, 86f, 42f, Color(0xFFDF9965))
    solidLine(443f, 209f, 464f, 209f, night, 11f)
    solidLine(536f, 209f, 557f, 209f, night, 11f)
    solidLine(479f, 305f, 521f, 305f, night, 8f)
    val ready = active && ms >= run.cueTime
    for (left in listOf(true, false)) {
        val x = if (left) 370f else 630f
        val attack = ready && run.duck && left
        val y = if (ready && !run.duck && x == run.opening.x) 450f else 270f
        solidLine(x, 443f, x, y, Color(0xFFAC6845), 97f)
        val glove = if (attack) 500f else x
        val radius = if (attack) 170f else 89f
        ball(TablePoint(glove, y), radius, if (attack) fire else Color(0xFF335C90))
        panel(glove - 49f, y + radius * .75f, 98f, 32f, 14f, white)
    }
    if (ready && !run.duck) glow(run.opening.offset, 112f, fresh)
    if (ready && run.duck) {
        panel(0f, 508f, 1000f, 212f, 0f, fresh.copy(.28f))
        for (x in listOf(232f, 500f, 768f)) {
            solidLine(x - 52f, 588f, x, 642f, fresh, 18f)
            solidLine(x, 642f, x + 52f, 588f, fresh, 18f)
        }
    }
}

private fun DrawScope.pool(run: SportCourse, shot: SportingResult?, t: Float) {
    panel(10f, 8f, 980f, 704f, 66f, Color(0xFF704F38))
    panel(40f, 42f, 920f, 636f, 43f, sea)
    border(43f, 42f, 914f, 636f, 43f, night.copy(.35f), 10f)
    for (x in listOf(69f, 500f, 931f)) for (y in listOf(64f, 656f)) drawCircle(night, 41f, Offset(x, y))
    repeat(10) { drawCircle(sun, 5f, Offset(141f + 80f * it, 25f)) }
    glow(run.pocket.offset, 58f, sun)
    val toPocket = (run.pocket - run.objectBall).unit()
    val ghost = run.objectBall - toPocket * 56f
    drawLine(translucent, run.pocket.offset, ghost.offset, 4f)
    drawCircle(white.copy(.38f), 28f, ghost.offset, style = Stroke(4f))
    val start = run.cueBall
    val whiteBall = start.mix(shot?.bounce ?: start, (t * 2).coerceAtMost(1f))
    val objectBall = run.objectBall.mix(shot?.stop ?: run.objectBall, (t * 2 - 1).coerceAtLeast(0f))
    if (shot != null) {
        drawLine(white.copy(.5f), start.offset, whiteBall.offset, 3f)
        drawLine(sun.copy(.6f), run.objectBall.offset, objectBall.offset, 4f)
    } else {
        val tail = start - (run.objectBall - start).unit() * 188f
        drawLine(sun, tail.offset, start.offset, 12f)
    }
    ball(whiteBall, 28f, white)
    ball(objectBall, 28f, fire)
}

private data class FirstTap(val ms: Int, val tap: TablePoint)

private fun DrawScope.darts(run: SportCourse, ms: Int, first: FirstTap?) {
    val centre = sportCentre.offset
    drawCircle(night, 320f, centre)
    repeat(5) { i ->
        val radius = 285f - 57f * i
        drawCircle(listOf(Color(0xFF284B78), Color(0xFF187064), night, Color(0xFF226797), fire)[i], radius, centre)
        drawCircle(white.copy(.6f), radius, centre, style = Stroke(4f))
    }
    repeat(24) { i ->
        val x = cos(i * PI / 12).toFloat()
        val y = sin(i * PI / 12).toFloat()
        solidLine(500 + x * 62, 360 + y * 62, 500 + x * 275, 360 + y * 275, translucent, 3f)
        solidLine(500 + x * 294, 360 + y * 294, 500 + x * 303, 360 + y * 303, sun, 5f)
    }
    val x = run.meter(first?.ms ?: ms)
    solidLine(x, 20f, x, 700f, if (first == null) white else fresh, 7f)
    if (first != null) {
        val y = 360 + (run.meter(ms, 1) - 500) * .73f
        solidLine(42f, y, 958f, y, white, 7f)
        glow(Offset(x, y), 26f, fresh)
    }
}

private fun DrawScope.lanes(run: SportCourse, ms: Int, first: FirstTap?, shot: SportingResult?, t: Float) {
    panel(130f, -10f, 740f, 750f, 0f, night)
    panel(194f, -10f, 612f, 750f, 0f, Color(0xFFC0824C))
    repeat(14) { i ->
        panel(194f + i * 44f, -10f, 41f, 750f, 0f, if (i % 2 == 0) Color(0xFFE7B473) else Color(0xFFDAA162))
    }
    for (x in listOf(165f, 835f)) solidLine(x, 0f, x, 720f, translucent, 8f)
    val x = first?.tap?.x?.coerceIn(220f, 780f) ?: 500f
    val aim = x + (run.meter(ms) - 500) * .64f
    val p = TablePoint(x, 635f)
    val target = TablePoint(aim, 292f)
    if (first != null) {
        repeat(16) { i ->
            val f = i / 16f
            drawCircle(night.copy(.76f), 5f, Offset(x + (aim - x) * f * f, 635f - f * 343))
        }
        drawCircle(fresh, 28f, target.offset, style = Stroke(7f))
    }
    run.pins.forEachIndexed { i, pin ->
        val hit = shot != null && i in shot.pins && t > .6f
        val dx = if (hit) 71f * (t - .6f) else 0f
        val dy = if (hit) 153f * (.6f - t) else 0f
        val q = pin + TablePoint(dx, dy)
        val colour = if (hit) white.copy(.34f) else white
        drawCircle(night.copy(.4f), 37f, Offset(q.x + 2, q.y + 7))
        drawCircle(colour, 36f, q.offset)
        drawCircle(if (hit) translucent else fire, 19f, q.offset, style = Stroke(8f))
    }
    val f = (t / .66f).coerceAtMost(1f)
    val ballPoint = if (shot == null) p else
        TablePoint(x + (aim - x) * f * f, (635f - 343f * t / .66f).coerceAtLeast(113f))
    ball(ballPoint, 44f, Color(0xFF344688))
    repeat(3) { i -> drawCircle(night, 6f, Offset(ballPoint.x - 15 + i * 12, ballPoint.y + if (i == 1) 10f else -3f)) }
}

private fun DrawScope.links(run: SportCourse, shot: SportingResult?, t: Float) {
    val mini = run.game == ArcadeGame.Putt
    for (i in 0..10) {
        panel(i * 100f, 0f, 100f, 720f, 0f, if (i % 2 == 0) emerald else Color(0xFF227853))
    }
    val target = if (mini) run.cup else run.green
    if (mini) {
        for (x in listOf(39f, 961f)) {
            solidLine(x, 64f, x, 659f, night, 37f)
            solidLine(x, 64f, x, 659f, cool, 22f)
            repeat(12) { solidLine(x - 10f, 84f + 50f * it, x + 10f, 84f + 50f * it, white, 4f) }
        }
        panel(286f, 328f, 428f, 64f, 30f, Color(0xFFD9B783))
        repeat(24) { i -> drawCircle(night.copy(.2f), 3f, Offset(315f + i * 16, 342f + i % 4 * 11)) }
    } else {
        repeat(8) { i ->
            for (x in listOf(47f, 956f)) {
                val y = 68f + i * 94
                drawCircle(night.copy(.23f), 55f, Offset(x + 10, y + 14))
                drawCircle(Color(0xFF125543), 50f, Offset(x, y))
                drawCircle(Color(0xFF338860), 36f, Offset(x - 11, y - 8))
            }
        }
        // The on-screen wind vector has exactly the same scale as the displacement.
        val base = TablePoint(500f, 510f)
        val end = base + run.wind
        val delta = run.wind.unit()
        val cross = TablePoint(-delta.y, delta.x)
        drawLine(sun, base.offset, end.offset, 11f, StrokeCap.Round)
        for (side in listOf(-1f, 1f)) {
            val tip = end - delta * 30f + cross * (22f * side)
            drawLine(sun, end.offset, tip.offset, 11f, StrokeCap.Round)
        }
        drawCircle(sun, 10f, base.offset)
    }
    drawCircle(fresh.copy(.19f), if (mini) 71f else 124f, target.offset)
    drawCircle(white.copy(.65f), if (mini) 59f else 96f, target.offset, style = Stroke(4f))
    drawCircle(night, 27f, target.offset)
    solidLine(target.x, target.y, target.x, target.y - 97f, white, 7f)
    panel(target.x, target.y - 97f, 61f, 38f, 5f, fire)
    val hit = shot?.stop ?: run.tee
    val kink = shot?.bounce
    val position = if (kink == null) run.tee.mix(hit, t)
        else if (t < .5f) run.tee.mix(kink, 2 * t) else kink.mix(hit, 2 * t - 1)
    if (shot != null) {
        drawLine(white.copy(.56f), run.tee.offset, (kink ?: hit).offset, 4f)
        if (kink != null) drawLine(white.copy(.56f), kink.offset, hit.offset, 4f)
    }
    val height = if (mini) 0f else sin(PI * t).toFloat().coerceAtLeast(0f)
    drawCircle(night.copy(.4f), 17f, position.offset)
    ball(position - TablePoint(0f, height * 122), 18f + height * 12, white)
}

private fun DrawScope.lake(run: SportCourse, ms: Int, first: FirstTap?, active: Boolean) {
    panel(0f, 150f, 1000f, 570f, 0f, Color(0xFF14567B))
    drawCircle(sun, 63f, Offset(746f, 85f))
    repeat(11) { i ->
        val h = 40f + (i * 63) % 89
        drawCircle(Color(0xFF0C4A4C), h, Offset(i * 105f, 140f + h * .36f))
    }
    panel(0f, 192f, 1000f, 530f, 0f, Color(0xFF104C72))
    repeat(12) { i ->
        val y = 214f + 39 * i
        val x = 125f + ((i * 193) % 700)
        solidLine(x - 65f, y, x + 65f, y, cool.copy(.3f), 6f)
    }
    val bite = active && ms >= run.cueTime
    val y = if (bite) 381f else 324f + 17 * sin(ms / 270f)
    val x = 500f + 41 * sin(ms / 510f)
    drawLine(white.copy(.8f), Offset(135f, 0f), Offset(x, y), 4f)
    repeat(3) { i -> drawOval(if (bite) fresh else translucent, Offset(x - 90 - 58 * i, y - 32 - 16 * i),
        Size(180f + i * 116, 64f + 32 * i), style = Stroke(6f)) }
    solidLine(x, y - 97, x, y, white, 10f)
    ball(TablePoint(x, y), 31f, if (bite) fresh else fire)
    if (bite) glow(Offset(x, y), 72f, fresh)
    if (first != null) {
        panel(44f, 538f, 912f, 118f, 40f, night)
        panel(run.tension - 101, 554f, 202f, 86f, 29f, sea)
        solidLine(run.tension, 556f, run.tension, 638f, fresh, 9f)
        ball(TablePoint(run.meter(ms - first.ms, 1), 597f), 32f, white)
    }
}

private fun DrawScope.strip(run: SportCourse, ms: Int, points: Int) {
    panel(115f, 0f, 770f, 720f, 0f, Color(0xFF293852))
    solidLine(123f, 0f, 123f, 720f, white, 9f)
    solidLine(877f, 0f, 877f, 720f, white, 9f)
    repeat(9) {
        val y = ((ms * (.23f + .068f * run.index) + it * 102) % 920) - 95f
        for (x in listOf(68f, 500f, 932f)) solidLine(x, y, x, y + 42, white, 11f)
    }
    fun car(x: Float, y: Float, colour: Color) {
        for (side in listOf(-1f, 1f)) {
            panel(x + side * 56 - 18, y - 82, 36f, 57f, 12f, night)
            panel(x + side * 56 - 18, y + 25, 36f, 57f, 12f, night)
        }
        panel(x - 58, y - 103, 116f, 211f, 34f, colour)
        panel(x - 46, y - 41, 92f, 109f, 22f, night)
        panel(x - 41, y - 16, 82f, 53f, 10f, colour)
        for (side in listOf(-1f, 1f)) drawCircle(white, 12f, Offset(x + side * 35, y - 82))
        solidLine(x - 58, y + 82, x + 58, y + 82, arcadePanel, 22f)
    }
    car(311f, 329f, cool)
    car(689f, (329f + (points - run.index * 134f) * .2f).coerceIn(157f, 452f), fire)
    if (run.index == 0) {
        panel(299f, 31f, 402f, 112f, 50f, night)
        repeat(3) { i ->
            drawCircle(if (ms >= run.cueTime) fresh else if (ms * 3 >= i * run.cueTime) fire else arcadePanel,
                35f, Offset(380f + i * 120, 88f))
        }
    } else {
        panel(46f, 563f, 908f, 95f, 33f, night)
        panel(run.gear - 42f, 569f, 84f, 82f, 13f, fresh)
        repeat(31) { i -> solidLine(110f + 26 * i, 582f, 110f + 26 * i, 607f,
            white.copy(.49f), 4f) }
        solidLine(run.rpm(ms), 567f, run.rpm(ms), 646f, sun, 14f)
    }
}

private fun DrawScope.flash(run: SportCourse, ms: Int, active: Boolean) {
    val go = active && ms >= run.cueTime
    val tint = if (go) fresh else sun
    if (go) panel(0f, 0f, 1000f, 720f, 0f, sea)
    for (i in 1..4) {
        drawCircle(tint.copy(.09f * i), 73f * i, sportCentre.offset, style = Stroke(5f))
    }
    glow(sportCentre.offset, 152f, tint)
    if (go) {
        solidLine(430f, 365f, 478f, 412f, fresh, 25f)
        solidLine(478f, 412f, 577f, 299f, fresh, 25f)
    } else for (x in listOf(468f, 532f)) solidLine(x, 318f, x, 402f, sun, 21f)
}

private fun DrawScope.renderCourse(run: SportCourse, ms: Int, first: FirstTap?, shot: SportingResult?,
    t: Float, active: Boolean, points: Int) {
    court(listOf(Color(0xFF143D65), night)) {
        when (run.game) {
            ArcadeGame.Box -> rings(run, ms, active)
            ArcadeGame.Pool -> pool(run, shot, t)
            ArcadeGame.Darts -> darts(run, ms, first)
            ArcadeGame.Bowl -> lanes(run, ms, first, shot, t)
            ArcadeGame.Putt, ArcadeGame.Golf -> links(run, shot, t)
            ArcadeGame.Shift -> strip(run, ms, points)
            ArcadeGame.Reel -> lake(run, ms, first, active)
            ArcadeGame.Reaction -> flash(run, ms, active)
            else -> Unit
        }
        if (shot?.stop != null && run.game in listOf(ArcadeGame.Box, ArcadeGame.Darts)) {
            ball(shot.stop, 22f, if (shot.points > 0) fresh else fire)
            glow(shot.stop.offset, 64f, if (shot.points > 0) fresh else fire)
        }
    }
}

private fun SportCourse.prompt(ms: Int, first: FirstTap?): String = when {
    game == ArcadeGame.Darts -> if (first == null) "Tap to lock the line" else "Tap to release"
    game == ArcadeGame.Bowl -> if (first == null) "Choose the starting line" else "Tap to bowl"
    game == ArcadeGame.Reel && first != null -> "Tap in the tension band"
    needsSignal && ms < cueTime -> "Wait for the signal"
    game == ArcadeGame.Reel -> "Bite · tap now"
    game == ArcadeGame.Box -> if (duck) "Duck below the ropes" else "Tap the opening"
    game == ArcadeGame.Shift && index != 0 -> "Shift into gear ${index + 1}"
    needsSignal -> "Go · tap now"
    game == ArcadeGame.Pool -> "Aim the cue ball"
    game == ArcadeGame.Putt -> "Pick a rail"
    else -> "Choose the landing spot"
}

@Composable
internal fun ArcadeSportPlay(game: ArcadeGame, seed: String, done: (Int) -> Unit) {
    var turn by remember { mutableIntStateOf(0) }
    var points by remember { mutableIntStateOf(0) }
    val run = remember(game, seed, turn) { SportCourse(game, seed, turn) }
    var started by remember(run) { mutableLongStateOf(-1L) }
    var ms by remember(run) { mutableIntStateOf(0) }
    var first by remember(run) { mutableStateOf<FirstTap?>(null) }
    var shot by remember(run) { mutableStateOf<SportingResult?>(null) }
    var progress by remember(run) { mutableFloatStateOf(0f) }
    val active = started >= 0
    val finalShot = shot
    fun strike(tap: TablePoint) {
        if (started < 0 || shot != null) return
        val clock = SystemClock.elapsedRealtime() - started
        val tick = if (clock >= run.limit) run.limit else ms
        val a = first
        if (a == null && tick < run.limit && !run.firstTapEnds(tick)) {
            first = FirstTap(tick, tap)
            return
        }
        shot = run.result(tick, tap, a?.ms ?: 0, a?.tap ?: tap)
    }
    LaunchedEffect(run, started, finalShot) {
        if (finalShot != null) {
            val at = withFrameNanos { it }
            while (progress < 1f) {
                progress = ((withFrameNanos { it } - at) / 550_000_000f).coerceIn(0f, 1f)
            }
        } else if (started >= 0) {
            while (shot == null && ms < run.limit) {
                withFrameNanos { ms = (SystemClock.elapsedRealtime() - started).coerceIn(0, run.limit.toLong()).toInt() }
            }
            if (shot == null) strike(sportCentre)
        }
    }
    TogetherHint(sportingGuide(game))
    TogetherHeading("${turn + 1} / 5     ·     ${points + (finalShot?.points ?: 0)} / 1000")
    val tap by rememberUpdatedState<(TablePoint) -> Unit> { point -> strike(point) }
    Canvas(Modifier.fillMaxWidth().aspectRatio(1000f / 720f).clip(arcadeShape)
        .testTag("arcade_sport").semantics { contentDescription = game.title + " play area" }
        .pointerInput(run, active) {
            detectTapGestures { p -> tap(TablePoint(p.x * 1000f / size.width, p.y * 720f / size.height)) }
        }) { renderCourse(run, ms, first, finalShot, progress, active, points) }
    when {
        finalShot != null -> {
            TogetherHeading("${finalShot.note}  ·  +${finalShot.points}")
            ArcadeButton(if (turn == 4) "Finish round" else "Next turn", progress >= 1f) {
                if (turn != run.index) return@ArcadeButton
                if (turn == 4) done(points + finalShot.points) else {
                    points += finalShot.points
                    turn++
                }
            }
        }
        !active -> ArcadeButton(if (turn == 0) "Start game" else "Start turn ${turn + 1}") {
            started = SystemClock.elapsedRealtime()
        }
        else -> {
            Box(Modifier.fillMaxWidth().height(6.dp).background(arcadePanel)) {
                Box(Modifier.fillMaxWidth((1f - ms.toFloat() / run.limit).coerceIn(0f, 1f))
                    .fillMaxHeight().background(fresh))
            }
            TogetherHeading(run.prompt(ms, first))
        }
    }
}
private fun DrawScope.airTable(state: AirState) {
    court(listOf(arcadePanel, night, Color(0xFF15416A))) {
        repeat(14) { x -> repeat(10) { y ->
            drawCircle(translucent, 2.5f, Offset(44f + x * 70, 45f + y * 70))
        } }
        border(20f, 20f, 960f, 680f, 45f, cool, 13f)
        solidLine(19f, 360f, 981f, 360f, cool.copy(.4f), 6f)
        drawCircle(cool.copy(.4f), 121f, sportCentre.offset, style = Stroke(7f))
        drawCircle(fire.copy(.26f), 227f, Offset(500f, 0f), style = Stroke(7f))
        drawCircle(fresh.copy(.26f), 227f, Offset(500f, 720f), style = Stroke(7f))
        solidLine(315f, 20f, 685f, 20f, fire, 26f)
        solidLine(315f, 700f, 685f, 700f, fresh, 26f)
        for ((p, tint) in listOf(state.yours to fresh, state.theirs to fire)) {
            drawCircle(night.copy(.56f), 71f, Offset(p.x, p.y + 8))
            drawCircle(tint, 69f, p.offset)
            drawCircle(night, 54f, p.offset)
            ball(p, 38f, tint)
        }
        val trail = state.puck - state.velocity.unit() * 112f
        drawLine(sun.copy(.2f), trail.offset, state.puck.offset, 27f, StrokeCap.Round)
        ball(state.puck, 29f, white)
    }
}

@Composable
internal fun ArcadeHockey(seed: String, done: (Int) -> Unit) {
    var round by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    var running by remember(round) { mutableStateOf(false) }
    var table by remember(round) { mutableStateOf(airStart(seed, round)) }
    var target by remember(round) { mutableStateOf(table.yours) }
    val finish = table.result
    val current = round
    LaunchedEffect(round, running) {
        if (!running) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (table.result == null) {
            val now = withFrameNanos { it }
            val delta = ((now - last) / 1_000_000).toInt()
            table = airStep(table, target, delta, round)
            last = now
        }
    }
    TogetherHint(sportingGuide(ArcadeGame.Hockey))
    TogetherHeading("Serve ${round + 1} / 5  ·  ${total + (finish?.points ?: 0)} / 1000")
    Canvas(Modifier.fillMaxWidth().aspectRatio(1000f / 720f).clip(arcadeShape)
        .semantics { contentDescription = "Air hockey table. Slide across the lower half." }
        .testTag("arcade_hockey").pointerInput(round) {
            fun position(p: Offset) = TablePoint((p.x * 1000f / size.width).coerceIn(0f, 1000f),
                (p.y * 720f / size.height).coerceIn(0f, 720f))
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                target = position(down.position)
                do {
                    val step = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    step.consume()
                    target = position(step.position)
                } while (step.pressed)
            }
        }) { airTable(table) }
    if (finish != null) {
        TogetherHeading("${finish.note}  ·  +${finish.points}")
        ArcadeButton(if (round == 4) "Finish match" else "Next serve") {
            if (current != round) return@ArcadeButton
            if (round == 4) done(total + finish.points) else {
                total += finish.points
                round++
            }
        }
    } else if (!running) ArcadeButton("Serve puck") { running = true }
    else Text("${((12_000 - table.time + 999) / 1000).coerceAtLeast(0)} seconds left",
        color = arcadeBlue, fontSize = 16.sp, fontWeight = FontWeight.Bold)
}
/** Still previews reuse the same original table art as play. There are no clocks on the menu. */
@Composable
internal fun ArcadeIllustration(game: ArcadeGame) {
    val course = remember(game) { SportCourse(game, "cover", 1) }
    val sample = remember { airStart("cover", 2) }
    Canvas(Modifier.width(72.dp).aspectRatio(1000f / 720f)
        .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))) {
        when {
            skillGame(game) -> renderCourse(course, course.cueTime + 80, null, null, 0f, true, 134)
            game == ArcadeGame.Hockey -> airTable(sample)
            else -> court(listOf(Color(0xFF0E2139), Color(0xFF071329))) {
                when (game) {
                    ArcadeGame.Chess -> {
                        repeat(6) { x -> repeat(4) { y ->
                            if ((x + y) % 2 == 0) panel(x * 180f - 40f, y * 180f, 180f, 180f, 0f, cool.copy(.28f))
                        } }
                        panel(300f, 100f, 400f, 128f, 5f, night)
                        for (i in 0..2) panel(303f + i * 146, 110f, 102f, 182f, 12f, white)
                        panel(304f, 218f, 392f, 82f, 8f, white)
                        panel(377f, 296f, 246f, 236f, 18f, white)
                        panel(318f, 495f, 364f, 68f, 16f, white)
                        panel(276f, 573f, 448f, 65f, 22f, white)
                    }
                    ArcadeGame.Stars -> {
                        repeat(6) { x -> repeat(4) { y ->
                            val tint = when {
                                x + y == 4 -> fresh
                                x + y == 5 || (x == 5 && y >= 2) -> fire
                                x + y > 5 -> cool
                                else -> arcadePanel
                            }
                            drawCircle(tint, 65f, Offset(110f + x * 156, 120f + y * 156))
                        } }
                        solidLine(265f, 590f, 735f, 120f, white, 18f)
                    }
                    ArcadeGame.Draw -> {
                        panel(160f, 144f, 420f, 474f, 44f, cool)
                        panel(340f, 77f, 454f, 530f, 46f, night)
                        panel(354f, 63f, 454f, 530f, 46f, white)
                        for (p in listOf(Offset(437f, 156f), Offset(580f, 330f), Offset(721f, 497f)))
                            drawCircle(Color(0xFFD0395A), 54f, p)
                    }
                    ArcadeGame.Fleet -> {
                        drawCircle(sea, 320f, sportCentre.offset)
                        for (r in listOf(164f, 294f)) drawCircle(fresh.copy(.65f), r, sportCentre.offset, style = Stroke(16f))
                        solidLine(500f, 360f, 699f, 156f, fresh, 23f)
                        glow(Offset(363f, 276f), 69f, sun)
                        ball(TablePoint(592f, 493f), 54f, sun)
                    }
                    ArcadeGame.Sketch -> {
                        val dots = listOf("01100110", "11111111", "11111111", "01111110", "00111100", "00011000")
                        for ((y, line) in dots.withIndex()) for ((x, digit) in line.withIndex())
                            if (digit == '1') panel(106f + x * 100, 64f + y * 100, 89f, 89f, 9f, if (x + y < 5) sun else fire)
                    }
                    ArcadeGame.Escape -> {
                        drawCircle(cool, 166f, Offset(500f, 256f), style = Stroke(61f))
                        panel(232f, 281f, 536f, 337f, 53f, sun)
                        drawCircle(night, 68f, Offset(500f, 411f))
                        solidLine(500f, 415f, 500f, 531f, night, 58f)
                    }
                    ArcadeGame.Trivia -> {
                        for (i in 0..2) {
                            panel(118f, 111f + i * 190, 764f, 136f, 42f, if (i == 1) sea else arcadePanel)
                            drawCircle(if (i == 1) fresh else cool, 38f, Offset(205f, 178f + i * 190))
                            solidLine(325f, 178f + i * 190, 768f - i * 88, 178f + i * 190, white, 32f)
                        }
                    }
                    ArcadeGame.Dare, ArcadeGame.Either, ArcadeGame.Friends -> {
                        val left = when (game) { ArcadeGame.Dare -> fire; ArcadeGame.Either -> sun; else -> cool }
                        val right = if (game == ArcadeGame.Either) fire else fresh
                        val i = if (game == ArcadeGame.Friends) -41f else 49f
                        for (side in listOf(-1, 1)) {
                            val x = 500f + 193f * side
                            val y = 362f + i * side
                            drawCircle(if (side == -1) left else right, 211f, Offset(x, y))
                            for (d in listOf(-1, 1)) drawCircle(night, 22f, Offset(x + d * 66, y - 53))
                            drawArc(night, 16f, 148f, false, Offset(x - 93f, y - 29f), Size(186f, 146f), style = Stroke(23f))
                        }
                    }
                    else -> Unit
                }
            }
        }
    }
}
