// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import kotlin.math.ceil
import kotlin.math.floor

internal const val MAX_VIDEO_MASKS = 12

// Coordinates are relative to the upright, fully displayed picture. Never
// put coordinates, an unmodified thumbnail or an edit list in the output.
internal class VideoMask(val left: Double, val top: Double, val right: Double, val bottom: Double,
    val cover: Boolean, val movement: MaskMovement = MaskMovement.Fixed) {
    init {
        require(left in 0.0..1.0 && top in 0.0..1.0 && right in 0.0..1.0 && bottom in 0.0..1.0 &&
            left < right && top < bottom)
    }

    fun raw(width: Int, height: Int, rotation: Int): VideoBox {
        require(width in 1..4096 && height in 1..4096)
        fun box(l: Double, t: Double, r: Double, b: Double) = VideoBox(
            floor(l * width).toInt(), floor(t * height).toInt(),
            ceil(r * width).toInt(), ceil(b * height).toInt(), cover)
        return when (rotation) {
            0 -> box(left, top, right, bottom)
            90 -> box(top, 1.0 - right, bottom, 1.0 - left)
            180 -> box(1.0 - right, 1.0 - bottom, 1.0 - left, 1.0 - top)
            270 -> box(1.0 - bottom, left, 1.0 - top, right)
            else -> error("Unknown video orientation")
        }.also { require(it.left < it.right && it.top < it.bottom) }
    }
    override fun toString() = "VideoMask(private)"
}

internal class VideoBox(val left: Int, val top: Int, val right: Int, val bottom: Int, val cover: Boolean)

// Apply masks to every Y, U and V plane before handing it to the encoder.
// A full cover is painted both before and after the blur pass. This also
// stops overlapping blurs from spreading covered details outside the box.
internal class VideoPlaneMasks(private val width: Int, private val height: Int, rotation: Int,
    regions: List<VideoMask>, private val chroma: Boolean) {
    init { require(regions.size in 1..MAX_VIDEO_MASKS) }
    private val boxes = regions.map { it.raw(width, height, rotation) }
    private val grid = IntArray(8 * 8)

    fun apply(data: ByteArray) {
        require(data.size == width * height)
        cover(data)
        try {
            for (box in boxes) if (!box.cover) blur(data, box)
        } finally { grid.fill(0) }
        if (boxes.any { !it.cover }) cover(data)
    }

    private fun cover(data: ByteArray) {
        val black = (if (chroma) 128 else 16).toByte()
        for (box in boxes) if (box.cover) {
            for (y in box.top until box.bottom) data.fill(black, y * width + box.left, y * width + box.right)
        }
    }

    // Average entire blocks, then bilinearly expand a deliberately coarse
    // grid. No unfiltered source pixel survives inside the selected area.
    private fun blur(data: ByteArray, box: VideoBox) {
        val w = box.right - box.left
        val h = box.bottom - box.top
        val step = if (chroma) 16 else 32
        val nx = (w / step).coerceIn(1, 8)
        val ny = (h / step).coerceIn(1, 8)
        for (gy in 0 until ny) {
            val y0 = box.top + gy * h / ny
            val y1 = box.top + (gy + 1) * h / ny
            for (gx in 0 until nx) {
                val x0 = box.left + gx * w / nx
                val x1 = box.left + (gx + 1) * w / nx
                var sum = 0
                for (y in y0 until y1) {
                    var index = y * width + x0
                    for (x in x0 until x1) sum += data[index++].toInt() and 255
                }
                grid[gy * nx + gx] = sum / ((y1 - y0) * (x1 - x0))
            }
        }
        for (y in 0 until h) {
            val v = y * (ny - 1) * 256 / maxOf(1, h - 1)
            val row = (v shr 8) * nx
            val next = minOf(row + nx, (ny - 1) * nx)
            val weight = v and 255
            fun column(x: Int) = grid[row + x] * (256 - weight) + grid[next + x] * weight
            var start = (y + box.top) * width + box.left
            if (nx == 1) {
                data.fill((column(0) shr 8).toByte(), start, start + w)
                continue
            }
            for (gx in 0 until nx - 1) {
                val a = column(gx)
                val b = column(gx + 1)
                val count = (gx + 1) * w / (nx - 1) - gx * w / (nx - 1)
                val slope = (b - a) * 256 / count
                var value = a * 256
                repeat(count) {
                    data[start++] = (value shr 16).toByte()
                    value += slope
                }
            }
        }
    }
}
