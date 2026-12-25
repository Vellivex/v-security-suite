package com.vellivex.messenger

import kotlin.math.abs
import kotlin.math.sign

/** Board positions are reconstructed from the visible, ordered moves in a single chat.
 * Coordinates run from a8 at the top left, displayed from White's point of view.
 * Neither a supplied position nor a supplied winner is ever trusted. */
internal fun chessTile(index: Int): String = "abcdefgh"[index % 8].toString() + (8 - index / 8)

internal class ArcadeChess private constructor(
    val tiles: String, val white: Boolean, private val castle: String, private val passant: Int,
    private val quiet: Int, private val repeats: Map<String, Int>,
) {
    constructor() : this(
        "rnbqkbnrpppppppp" + ".".repeat(32) + "PPPPPPPPRNBQKBNR", true, "KQkq", -1, 0, emptyMap()
    )
    val side get() = if (white) "White" else "Black"

    private fun clear(from: Int, to: Int, dx: Int, dy: Int): Boolean {
        val step = dx.sign + dy.sign * 8
        var i = from + step
        while (i != to) {
            if (tiles[i] != '.') return false
            i += step
        }
        return true
    }

    // Attack squares differ from ordinary pawn destinations and never include castling.
    private fun strikes(from: Int, to: Int): Boolean {
        if (from == to) return false
        val dx = to % 8 - from % 8
        val dy = to / 8 - from / 8
        val straight = dx == 0 || dy == 0
        val diagonal = abs(dx) == abs(dy)
        return when (tiles[from].uppercaseChar()) {
            'P' -> abs(dx) == 1 && dy == (if (tiles[from] == 'P') -1 else 1)
            'N' -> abs(dx * dy) == 2
            'K' -> maxOf(abs(dx), abs(dy)) == 1
            'B' -> diagonal && clear(from, to, dx, dy)
            'R' -> straight && clear(from, to, dx, dy)
            'Q' -> (straight || diagonal) && clear(from, to, dx, dy)
            else -> false
        }
    }

    private fun attacked(square: Int, byWhite: Boolean): Boolean = tiles.indices.any {
        tiles[it] != '.' && tiles[it].isUpperCase() == byWhite && strikes(it, square)
    }

    private fun checked(colour: Boolean) = attacked(tiles.indexOf(if (colour) 'K' else 'k'), !colour)
    val check get() = checked(white)

    private fun castleAllowed(from: Int, to: Int): Boolean {
        if (from != (if (white) 60 else 4) || abs(from - to) != 2) return false
        val right = to > from
        val permission = if (right) 'K' else 'Q'
        if ((if (white) permission else permission.lowercaseChar()) !in castle) return false
        val corner = from + if (right) 3 else -4
        if (tiles[corner] != (if (white) 'R' else 'r') ||
            !clear(from, corner, (corner - from).sign, 0)) return false
        return !check && !attacked((from + to) / 2, !white)
    }

    fun promotes(from: Int, to: Int) = from in 0..63 && to in 0..63 &&
        tiles[from].uppercaseChar() == 'P' && (to / 8 == 0 || to / 8 == 7)

    private fun trySquare(from: Int, to: Int, promote: Char = 'q'): ArcadeChess? {
        if (from !in 0..63 || to !in 0..63 || from == to) return null
        val piece = tiles[from]
        val caught = tiles[to]
        if (piece == '.' || piece.isUpperCase() != white ||
            (caught != '.' && (caught.isUpperCase() == white || caught.uppercaseChar() == 'K'))) return null
        val pawn = piece.uppercaseChar() == 'P'
        val king = piece.uppercaseChar() == 'K'
        val step = if (white) -8 else 8
        val leap = pawn && from / 8 == (if (white) 6 else 1) && to == from + 2 * step &&
            tiles[from + step] == '.' && caught == '.'
        val ep = pawn && to == passant && caught == '.' && strikes(from, to) &&
            tiles[to - step] == (if (white) 'p' else 'P')
        val swap = king && castleAllowed(from, to)
        if (pawn) {
            if (!(leap || ep || (to == from + step && caught == '.') ||
                    (strikes(from, to) && caught != '.'))) return null
        } else if (!swap && !strikes(from, to)) return null
        val next = tiles.toCharArray()
        next[from] = '.'
        next[to] = if (promotes(from, to)) {
            if (promote !in "qrbn") return null
            if (white) promote.uppercaseChar() else promote
        } else piece
        if (ep) next[to - step] = '.'
        if (swap) {
            val corner = from + if (to > from) 3 else -4
            next[(from + to) / 2] = tiles[corner]
            next[corner] = '.'
        }
        val rights = castle.filterNot { right ->
            val corner = when (right) { 'K' -> 63; 'Q' -> 56; 'k' -> 7; else -> 0 }
            (king && right.isUpperCase() == white) || from == corner || to == corner
        }
        val state = ArcadeChess(next.concatToString(), !white, rights, if (leap) from + step else -1,
            if (caught != '.' || pawn) 0 else quiet + 1, repeats)
        return state.takeUnless { it.checked(white) }
    }

    fun destinations(from: Int) = tiles.indices.filter { trySquare(from, it) != null }

    private fun signature(): String {
        val step = if (white) -8 else 8
        val ep = if (passant >= 0 && listOf(-1, 1).any { dx ->
                val from = passant - step + dx
                tiles[from].uppercaseChar() == 'P' && trySquare(from, passant) != null
            }) passant else -1
        return "$tiles/$white/$castle/$ep"
    }

    private fun bareMaterial(): Boolean {
        val men = tiles.indices.filter { tiles[it].uppercaseChar() !in ".K" }
        return men.isEmpty() || (men.size == 1 && tiles[men.single()].uppercaseChar() in "NB") ||
            (men.all { tiles[it].uppercaseChar() == 'B' } && men.map { (it % 8 + it / 8) % 2 }.distinct().size == 1)
    }

    val outcome: String? by lazy {
        when {
            tiles.indices.none { from -> tiles.indices.any { trySquare(from, it) != null } } ->
                if (!check) "Draw · stalemate" else if (white) "Black wins · checkmate" else "White wins · checkmate"
            bareMaterial() -> "Draw · insufficient material"
            quiet >= 100 -> "Draw · fifty moves"
            (repeats[signature()] ?: 0) >= 2 -> "Draw · repetition"
            else -> null
        }
    }

    fun play(move: String): ArcadeChess? {
        if (move.length !in 4..5 || move[0] !in 'a'..'h' || move[1] !in '1'..'8' ||
            move[2] !in 'a'..'h' || move[3] !in '1'..'8') return null
        fun square(i: Int) = ('8' - move[i + 1]) * 8 + (move[i] - 'a')
        val from = square(0)
        val to = square(2)
        if (promotes(from, to) != (move.length == 5)) return null
        val next = trySquare(from, to, move.getOrNull(4) ?: 'q') ?: return null
        if (outcome != null) return null
        val now = signature()
        return ArcadeChess(next.tiles, next.white, next.castle, next.passant, next.quiet,
            if (next.quiet == 0) emptyMap() else repeats + (now to (1 + (repeats[now] ?: 0))))
    }
}

/** A square six-lane gravity board. Compete for four connected stars. */
internal class ArcadeGravity private constructor(val tiles: String, val turn: Int, val line: Set<Int>) {
    constructor() : this(".".repeat(36), 0, emptySet())
    val side get() = if (turn % 2 == 0) 'A' else 'B'
    val outcome get() = when {
        line.isNotEmpty() -> if (side == 'A') "Coral wins" else "Sky wins"
        turn == 36 -> "Draw · board full"
        else -> null
    }

    fun play(column: Int): ArcadeGravity? {
        if (column !in 0..5 || tiles[column] != '.' || outcome != null) return null
        val y = (5 downTo 0).first { tiles[it * 6 + column] == '.' }
        val next = tiles.toCharArray().also { it[y * 6 + column] = side }.concatToString()
        for ((dx, dy) in listOf(1 to 0, 0 to 1, 1 to 1, 1 to -1)) {
            for (offset in -3..0) {
                val line = (offset..offset + 3).map { i ->
                    val x1 = column + dx * i
                    val y1 = y + dy * i
                    if (x1 in 0..5 && y1 in 0..5) y1 * 6 + x1 else -1
                }
                if (line.all { it >= 0 && next[it] == side })
                    return ArcadeGravity(next, turn + 1, line.toSet())
            }
        }
        return ArcadeGravity(next, turn + 1, emptySet())
    }
}
