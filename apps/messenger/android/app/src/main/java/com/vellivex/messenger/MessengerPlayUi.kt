package com.vellivex.messenger

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val jade = Color(0xFF66F3C8)
private val flame = Color(0xFFFF8566)
private val sky = Color(0xFF61BCFF)
private val midnight = Color(0xFF081932)

private fun DrawScope.scene(kind: TogetherKind, aim: Aim, points: Int, turns: Int, strike: Offset?) {
    val w = size.width
    val h = size.height
    fun at(x: Float, y: Float) = Offset(w * x, h * y)
    fun dot(x: Float, y: Float, r: Float, colour: Color) = drawCircle(colour, w * r, at(x, y))
    fun segment(x: Float, y: Float, u: Float, v: Float, colour: Color, thick: Float) =
        drawLine(colour, at(x, y), at(u, v), w * thick, StrokeCap.Round)
    drawRect(Brush.verticalGradient(listOf(Color(0xFF143965), midnight)))
    when (kind) {
        TogetherKind.Arm -> {
            val lean = (points - turns * 50) / 1200f
            // Hinged forearms above two elbow pads. Better timing moves the grip to the right.
            val grip = .5f + lean
            val high = .23f + kotlin.math.abs(lean) * .75f
            drawRect(Color(0xFF274B70), at(0f, .59f), Size(w, h * .09f))
            for (left in listOf(true, false)) {
                val elbow = if (left) .27f else .73f
                val side = if (left) .04f else .96f
                val colour = if (left) sky else flame
                val hand = grip + if (left) -.022f else .022f
                segment(elbow - .09f, .60f, elbow + .09f, .60f, midnight, .045f)
                segment(side, .39f, elbow, .525f, colour, .107f)
                segment(elbow, .525f, hand, high, colour, .093f)
                segment(elbow, .51f, hand, high, Color.White.copy(.19f), .024f)
                dot(hand, high, .064f, colour)
                repeat(3) { n -> segment(hand - .022f, high - .052f + n * .044f,
                    hand + .022f, high - .052f + n * .044f, Color.White.copy(.44f), .011f) }
            }
            segment(.08f, .8f, .92f, .8f, Color(0xFF315780), .036f)
            segment(.42f, .8f, .58f, .8f, jade, .036f)
            segment(.5f, .75f, .5f, .85f, jade, .007f)
            dot(aim.x, .80f, .036f, midnight)
            dot(aim.x, .80f, .026f, Color.White)
        }
        TogetherKind.Range -> {
            repeat(11) { n ->
                val grid = sky.copy(.13f)
                segment(.0f, n * .1f, 1f, n * .1f, grid, .002f)
                segment(n * .1f, 0f, n * .1f, 1f, grid, .002f)
            }
            drawCircle(sky.copy(.25f), aim.radius * w * 1.25f, at(aim.x, aim.y))
            listOf(Color.White, sky, midnight, flame, Color.White).forEachIndexed { i, colour ->
                dot(aim.x, aim.y, aim.radius * (5 - i) / 5f, colour)
            }
        }
        TogetherKind.Goal -> {
            drawRect(Color(0xFF096455), at(0f, .45f), Size(w, .55f * h))
            repeat(6) { n -> segment(.08f, .54f + .08f * n, .92f, .54f + .08f * n, jade.copy(.08f), .025f) }
            drawRect(midnight.copy(.5f), at(.1f,.13f), Size(.8f * w,.6f * h))
            repeat(17) { n -> segment(.1f + n * .05f,.13f,.1f + n * .05f,.73f,Color.White.copy(.2f),.002f) }
            repeat(9) { n -> segment(.1f,.13f + n * .075f,.9f,.13f + n * .075f,Color.White.copy(.2f),.002f) }
            for (x in listOf(.1f, .76f)) for (y in listOf(.13f, .54f))
                drawRect(jade.copy(.42f), at(x, y), Size(.14f * w, .19f * h))
            drawRect(Color.White, at(.1f,.13f), Size(.8f*w,.6f*h), style = Stroke(.012f*w))
            val x = aim.x
            for (side in listOf(-1f,1f)) {
                segment(x,.5f,x + .056f*side,.69f,sky,.034f)
                segment(x,.36f,x + aim.radius*side,.28f,flame,.037f)
                dot(x + aim.radius*side,.28f,.023f,Color.White)
            }
            segment(x,.35f,x,.50f,flame,.084f)
            dot(x,.226f,.04f,Color(0xFFFFD3AB))
            if (strike == null) { dot(.5f,.875f,.038f,Color.White); dot(.5f,.875f,.015f,midnight) }
        }
        else -> Unit
    }
    if (strike != null && kind != TogetherKind.Arm) {
        drawCircle(midnight,.027f*w,at(strike.x,strike.y))
        drawCircle(Color.White,.018f*w,at(strike.x,strike.y))
    }
}

@Composable
internal fun TogetherPlay(kind: TogetherKind, key: String, opponent: Int?, finish: (Int) -> Unit) {
    var running by remember { mutableStateOf(false) }
    var turn by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    var last by remember { mutableStateOf<Int?>(null) }
    var mark by remember { mutableStateOf<Offset?>(null) }
    var start by remember { mutableLongStateOf(0L) }
    var elapsed by remember { mutableLongStateOf(0L) }
    val complete = turn == kind.turns
    fun hit(x: Float, y: Float) {
        if (!running || last != null || complete) return
        val ms = (SystemClock.elapsedRealtime() - start).coerceAtLeast(0)
        val drawn = challengeAim(kind, key, turn, elapsed)
        val earned = challengePoints(kind, drawn, x, y, ms)
        if (ms < 5000) mark = Offset(x, y)
        last = earned
        total += earned
    }
    LaunchedEffect(running, turn, last) {
        if (!running || complete) return@LaunchedEffect
        if (last != null) {
            delay(550)
            last = null
            turn++
            elapsed = 0L
            mark = null
            start = SystemClock.elapsedRealtime()
        } else {
            while (elapsed < 5000L && last == null) {
                withFrameNanos { elapsed = SystemClock.elapsedRealtime() - start }
            }
            if (last == null) hit(.5f, .5f)
        }
    }
    Text(when (kind) {
        TogetherKind.Arm -> "Tap anywhere as the white marker crosses the centre. Five pulls. Closer is stronger."
        TogetherKind.Range -> "Tap eight targets. Hit the bullseye quickly to score more."
        else -> "Tap inside the goal, away from the keeper. Green corners score 100. Other goals score 65."
    }, color = VxWhite)
    Text(if (complete) "Final score · $total" else "Turn " + (turn + 1) + " of " + kind.turns + "     •     $total pts",
        fontSize = 19.sp, fontWeight = FontWeight.Bold, color = VxWhite)
    if (!complete) {
        val currentHit by rememberUpdatedState<(Float, Float) -> Unit> { x, y -> hit(x, y) }
        Canvas(Modifier.fillMaxWidth().aspectRatio(1.5f).clip(RoundedCornerShape(20.dp)).testTag("vx_pitch")
            .semantics { contentDescription = kind.title + " play area" }
            .pointerInput(running, turn) {
                detectTapGestures { p -> currentHit(p.x / size.width, p.y / size.height) }
            }) {
            scene(kind, challengeAim(kind, key, turn, elapsed), total, turn + if (last == null) 0 else 1, mark)
        }
        if (running) {
            Box(Modifier.fillMaxWidth().height(5.dp).background(midnight)) {
                Box(Modifier.fillMaxWidth((1f - elapsed / 5000f).coerceIn(0f, 1f)).fillMaxHeight().background(jade))
            }
            Text(last?.let { if (it == 0) "Miss" else "+$it" } ?: "Five seconds per turn", color = jade)
        } else {
            opponent?.let { Text("Score to beat · $it", color = jade) }
            Button(onClick = { start = SystemClock.elapsedRealtime(); running = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Start round")
            }
        }
    } else {
        opponent?.let { Text(when {
            it == total -> "Level on $it"
            total > it -> "Ahead by " + (total - it)
            else -> "Behind by " + (it - total)
        }, color = jade) }
        Button(onClick = { finish(total) }, modifier = Modifier.fillMaxWidth()) { Text("Review score") }
    }
}
