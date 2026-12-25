package com.vellivex.messenger

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/** Physics and hit tests run on a 1000 × 720 table, regardless of display density. */
internal data class TablePoint(val x: Float, val y: Float) {
    operator fun plus(p: TablePoint) = TablePoint(x + p.x, y + p.y)
    operator fun minus(p: TablePoint) = TablePoint(x - p.x, y - p.y)
    operator fun times(scale: Float) = TablePoint(x * scale, y * scale)
    val length get() = hypot(x, y)
    fun unit() = if (length < .0001f) TablePoint(0f, -1f) else this * (1f / length)
    infix fun dot(p: TablePoint) = x * p.x + y * p.y
    fun mix(p: TablePoint, amount: Float) = this + (p - this) * amount
    fun valid() = x in 0f..1000f && y in 0f..720f
}

internal data class SportingResult(
    val points: Int,
    val note: String,
    val stop: TablePoint? = null,
    val bounce: TablePoint? = null,
    val pins: Set<Int> = emptySet(),
)

internal val sportCentre = TablePoint(500f, 360f)
internal fun sportingGuide(game: ArcadeGame) = when (game) {
    ArcadeGame.Box -> "Tap the cyan opening when the guard drops. A coral glove means duck by tapping below the ropes. Wait for the signal."
    ArcadeGame.Pool -> "Tap the path for the white ball. Clip the coloured ball towards the glowing pocket. Aim slightly off centre for an angle."
    ArcadeGame.Darts -> "Tap to lock the vertical line, then tap to lock the other one. Aim for the bull. Each ring costs 40 points."
    ArcadeGame.Bowl -> "Tap to choose a starting lane for the ball. Tap again when the hook reaches the centre of the pins. Each pin is worth 20."
    ArcadeGame.Golf -> "Tap where you want to land. The arrow shows how far the wind will push your ball. Aim against it."
    ArcadeGame.Reel -> "Wait until the float dives. Tap to hook the fish, then tap again with the tension marker in the cyan band."
    ArcadeGame.Shift -> "Tap when the lights turn green to launch. Tap on the cyan rev band for the next four gear changes."
    ArcadeGame.Putt -> "Tap a height on the left or right rail. Bank one shot off that side into the cup. Keep clear of the sand."
    ArcadeGame.Reaction -> "Wait for the panel to turn green, then tap anywhere. Early taps lose that round."
    ArcadeGame.Hockey -> "Drag your cyan paddle across your end. Send the puck through the coral goal for 200. Keep it out of yours for 12 seconds for 80."
    else -> ""
}

internal fun skillGame(g: ArcadeGame) = g.mode == ArcadeMode.Score &&
    g !in listOf(ArcadeGame.Trivia, ArcadeGame.Cup, ArcadeGame.Draw, ArcadeGame.Fleet, ArcadeGame.Hockey)

internal class SportCourse(val game: ArcadeGame, seed: String, val index: Int) {
    private val random = arcadeRandom(seed, "${game.name}-$index")
    private fun span(start: Int, end: Int) = start.toFloat() + random.nextInt(end - start + 1)
    val cueTime = 950 + random.nextInt(1550)
    val angle = random.nextFloat() * 6.28f
    val period = 2080f - 160 * index
    val duck = random.nextInt(3) == 0
    val opening = TablePoint(if (random.nextBoolean()) 370f else 630f, span(204, 336))
    val pinX = span(410, 590)
    val pins = List(4) { row ->
        List(row + 1) { col -> TablePoint(pinX + (col - row * .5f) * 103, 292f - row * 71f) }
    }.flatten()
    val green = TablePoint(span(280, 720), span(146, 388))
    val wind = TablePoint(span(82, 204) * if (random.nextBoolean()) 1 else -1, span(-92, 92))
    val tee = TablePoint(span(352, 648), 622f)
    val cup = TablePoint(span(310, 690), 113f)
    val objectBall = TablePoint(span(380, 620), span(280, 370))
    val pocket = TablePoint(listOf(69f, 500f, 931f)[random.nextInt(3)], 64f)
    val cueBall = TablePoint(
        (objectBall.x + (objectBall.x - pocket.x) * .38f + span(-68, 68)).coerceIn(152f, 848f),
        589f,
    )
    val tension = span(276, 724)
    val gear = span(651, 842)
    val needsSignal = game in listOf(ArcadeGame.Box, ArcadeGame.Reaction, ArcadeGame.Reel) ||
        (game == ArcadeGame.Shift && index == 0)
    val twoTaps = game in listOf(ArcadeGame.Darts, ArcadeGame.Bowl, ArcadeGame.Reel)
    val limit = when {
        needsSignal -> cueTime + 1700
        game == ArcadeGame.Shift -> 2950 - index * 244
        game in listOf(ArcadeGame.Darts, ArcadeGame.Bowl) -> 8500
        else -> 22_000
    }
    fun meter(ms: Int, phase: Int = 0): Float =
        500f + 405f * sin(angle + phase * 2.3f + 6.283185f * (ms % 30_000) / period)

    fun rpm(ms: Int): Float = 106f + 788f * (ms.toFloat() / limit).coerceIn(0f, 1f)

    fun validHook(first: Int) = first in cueTime..(cueTime + 1200)

    fun firstTapEnds(first: Int) = !twoTaps || (game == ArcadeGame.Reel && !validHook(first))

    private fun reflex(ms: Int): SportingResult {
        val wait = ms - cueTime
        val score = (200 - (wait - 145) * .32f).roundToInt().coerceIn(0, 200)
        return if (wait < 0) SportingResult(0, "False start") else SportingResult(score, "$wait ms")
    }

    fun result(ms: Int, tap: TablePoint, firstMs: Int = 0, first: TablePoint = tap): SportingResult {
        if (ms !in 0 until limit || !tap.valid() || !first.valid() || firstMs !in 0..ms)
            return SportingResult(0, "Time up")
        fun precision(d: Float, radius: Float, falloff: Float, note: String, pos: TablePoint? = null) =
            SportingResult((200 - (d - radius).coerceAtLeast(0f) * falloff).roundToInt().coerceIn(0, 200), note, pos)
        return when (game) {
            ArcadeGame.Reaction -> reflex(ms)
            ArcadeGame.Box -> {
                val pulse = reflex(ms)
                val landed = if (duck) tap.y >= 507f else (opening - tap).length < 115f
                when {
                    ms < cueTime -> pulse
                    !landed -> SportingResult(0, if (duck) "Caught by the cross" else "Guard up", tap)
                    else -> pulse.copy(note = if (duck) "Ducked" else "Counter", stop = tap)
                }
            }
            ArcadeGame.Darts -> {
                val pos = TablePoint(meter(firstMs), 360 + (meter(ms, 1) - 500) * .73f)
                val ring = ((pos - sportCentre).length / 57f).toInt()
                SportingResult((200 - ring * 40).coerceAtLeast(0), when (ring) {
                    0 -> "Bullseye"; in 1..4 -> "Ring $ring"; else -> "Outside the board"
                }, pos)
            }
            ArcadeGame.Bowl -> {
                val start = first.x.coerceIn(220f, 780f)
                val target = TablePoint(start + (meter(ms) - 500) * .64f, 292f)
                val dropped = mutableSetOf<Int>()
                if (target.x in 196f..804f) for ((i, pin) in pins.withIndex()) {
                    val final = target.x + (target.x - start) * (292f - pin.y) / 680f
                    if (abs(pin.x - final) <= 76f || dropped.any {
                            val deflect = (pins[it].x - final).sign
                            abs(pins[it].y - pin.y - 71f) < 1f &&
                                abs(pins[it].x + deflect * 51f - pin.x) <= 54f
                        }) dropped.add(i)
                }
                SportingResult(dropped.size * 20, when (dropped.size) {
                    10 -> "Strike"; 0 -> "Gutter"; else -> "${dropped.size} pins"
                }, target, TablePoint(start, 635f), dropped)
            }
            ArcadeGame.Golf -> {
                val landing = tap + wind
                val distance = (landing - green).length
                precision(distance, 24f, .74f, if (distance <= 24f) "On the pin" else
                    "${(distance / 10).roundToInt()} m away", landing)
            }
            ArcadeGame.Pool -> poolShot(tap)
            ArcadeGame.Putt -> bankShot(tap)
            ArcadeGame.Reel -> {
                if (!validHook(firstMs)) return SportingResult(0, if (firstMs < cueTime) "Too soon" else "Escaped")
                val error = abs(meter(ms - firstMs, 1) - tension)
                if (error > 145f) SportingResult(0, "Escaped")
                else SportingResult((reflex(firstMs).points / 3 + 134 - error * .8f)
                    .roundToInt().coerceIn(1, 200), "Catch landed")
            }
            ArcadeGame.Shift -> if (index == 0) reflex(ms)
                else precision(abs(rpm(ms) - gear), 37f, 1.2f, if (abs(rpm(ms) - gear) < 38f)
                    "Clean shift" else if (rpm(ms) > gear) "Late shift" else "Early shift")
            else -> SportingResult(0, "No round")
        }
    }

    private fun poolShot(aim: TablePoint): SportingResult {
        val travel = (aim - cueBall).unit()
        val ahead = objectBall - cueBall
        val along = ahead dot travel
        val offset = (ahead - travel * along).length
        // Equal ball radius 28. Resolve only the component of momentum along the contact normal.
        if (along <= 0 || offset >= 56f) return SportingResult(0, "Missed the ball",
            objectBall, cueBall + travel * 620f)
        val contact = cueBall + travel * (along - sqrt(56f * 56f - offset * offset))
        val normal = (objectBall - contact).unit()
        val distance = ((pocket - objectBall) dot normal).coerceAtLeast(0f)
        val stop = objectBall + normal * distance
        val miss = (pocket - stop).length
        val points = (200 - (miss - 48f).coerceAtLeast(0f) * .56f).roundToInt().coerceIn(0, 200)
        return SportingResult(points, if (miss <= 48f) "Pocketed" else "Near the rail",
            if (miss <= 48f) pocket else stop, contact)
    }

    private fun bankShot(tap: TablePoint): SportingResult {
        val wall = if (tap.x < 500f) 60f else 940f
        val contact = TablePoint(wall, tap.y.coerceIn(cup.y + 3f, tee.y - 5f))
        val slope = (wall - tee.x) / (tee.y - contact.y)
        val last = TablePoint(wall - slope * (contact.y - cup.y), cup.y)
        val sandX = if (contact.y < 360f) tee.x + slope * (tee.y - 360f) else wall - slope * (contact.y - 360f)
        if (sandX in 286f..714f) return SportingResult(0, "In the sand", TablePoint(sandX, 360f),
            contact.takeIf { it.y >= 360f })
        val diff = abs(last.x - cup.x)
        return SportingResult((200 - (diff - 31).coerceAtLeast(0f) * .49f).roundToInt().coerceIn(0, 200),
            if (diff <= 31f) "In the cup" else "Rolled wide",
            if (diff <= 31f) cup else last.copy(x = last.x.coerceIn(60f, 940f)), contact)
    }
}

/** Small fixed time steps avoid a puck tunnelling through a paddle on a slow phone. */
internal data class AirState(
    val puck: TablePoint,
    val velocity: TablePoint,
    val yours: TablePoint = TablePoint(500f, 581f),
    val theirs: TablePoint = TablePoint(500f, 127f),
    val time: Int = 0,
    val result: SportingResult? = null,
)

internal fun airStart(key: String, index: Int): AirState {
    val rng = arcadeRandom(key, "air$index")
    return AirState(sportCentre, TablePoint(rng.nextFloat() * 730f - 365f, 468f + 35f * index))
}

internal fun airStep(state: AirState, goal: TablePoint, millis: Int, index: Int): AirState {
    if (state.result != null || !goal.valid()) return state
    var next = state
    var remaining = millis.coerceIn(0, 200)
    while (remaining > 0 && next.result == null) {
        val tick = min(remaining, 8)
        remaining -= tick
        val dt = tick / 1000f
        fun move(start: TablePoint, target: TablePoint, speed: Float): TablePoint {
            val d = target - start
            return if (d.length <= speed * dt) target else start + d.unit() * (speed * dt)
        }
        val own = move(next.yours, TablePoint(goal.x.coerceIn(92f, 908f), goal.y.coerceIn(436f, 612f)), 2160f)
        val ai = move(next.theirs, TablePoint(next.puck.x.coerceIn(140f, 860f),
            if (next.puck.y < 300) 172f else 110f), 340f + 54f * index)
        var v = next.velocity
        var p = next.puck + v * dt
        fun bounce(pad: TablePoint, previous: TablePoint) {
            if ((p - pad).length >= 98f) return
            val normal = (p - pad).unit()
            val towards = v dot normal
            val hit = (((pad - previous) * (1f / dt)) dot normal).coerceIn(0f, 640f)
            p = pad + normal * 98f
            if (towards < 0 || hit > 0) {
                val outgoing = v + normal * (hit - 2 * towards.coerceAtMost(0f))
                v = outgoing.unit() * outgoing.length.coerceIn(420f, 1230f)
            }
        }
        bounce(own, next.yours)
        bounce(ai, next.theirs)
        if (p.x < 49f || p.x > 951f) {
            v = v.copy(x = if (p.x < 49f) abs(v.x) else -abs(v.x))
            p = p.copy(x = p.x.coerceIn(49f, 951f))
        }
        val time = next.time + tick
        var result: SportingResult? = null
        if (p.y < 46f || p.y > 674f) {
            if (p.x in 322f..678f)
                result = if (p.y < 46f) SportingResult(200, "Goal") else SportingResult(0, "They scored")
            else {
                v = v.copy(y = if (p.y < 46f) abs(v.y) else -abs(v.y))
                p = p.copy(y = p.y.coerceIn(46f, 674f))
            }
        }
        if (result == null && time >= 12_000) result = SportingResult(80, "Held out")
        next = AirState(p, v, own, ai, time, result)
    }
    return next
}
