// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class MaskMovement { Fixed, Follow, Faces }
internal const val TRACKING_EDGE = 240
internal const val MAX_FOLLOW_AREAS = 3

/** Upright coordinates for both the clip encoder and the local camera editor.
 * The original template is deliberately never updated. A lost lock requires
 * a new selection. A similar pattern on another object can still fool tracking.
 */
internal class FrameMaskTracker(
    private val width: Int,
    private val height: Int,
    regions: List<VideoMask>,
    private val faces: (ByteArray) -> List<VideoMask>,
) : AutoCloseable {
    private val fixed = regions.filter { it.movement == MaskMovement.Fixed }
    private val selected = regions.filter { it.movement == MaskMovement.Follow }
    private val faceMode = regions.firstOrNull { it.movement == MaskMovement.Faces }
    private val hidden = listOf(VideoMask(0.0, 0.0, 1.0, 1.0, true))
    private var first = true
    private var lost = false
    private var expectedFaces = 0
    private val patterns = mutableListOf<Pattern>()
    private val available = MAX_VIDEO_MASKS - fixed.size - selected.size

    init {
        require(width in 32..TRACKING_EDGE && height in 32..TRACKING_EDGE)
        require(regions.size in 1..MAX_VIDEO_MASKS && selected.size <= MAX_FOLLOW_AREAS)
        require(regions.count { it.movement == MaskMovement.Faces } <= 1)
    }

    fun next(frame: ByteArray): List<VideoMask> {
        if (lost || frame.size != width * height) return stop()
        val masks = fixed.toMutableList()
        if (first) {
            for (area in selected) {
                val box = area.raw(width, height, 0)
                val shape = Pattern(box)
                patterns.add(shape)
                if (!shape.start(frame)) return stop()
            }
            first = false
        }
        for (pattern in patterns) masks += pattern.follow(frame) ?: return stop()
        if (faceMode != null) {
            val detected = faces(frame)
            expectedFaces = maxOf(expectedFaces, detected.size)
            if (detected.size !in 1..available || detected.size < expectedFaces) return hidden
            for (face in detected) masks += VideoMask(face.left, face.top, face.right, face.bottom, faceMode.cover)
        }
        return masks.ifEmpty { hidden }
    }

    private fun stop(): List<VideoMask> { close(); return hidden }

    override fun close() {
        lost = true
        patterns.forEach { it.clear() }
        patterns.clear()
    }

    private inner class Pattern(box: VideoBox) {
        private var x = box.left
        private var y = box.top
        private val w = box.right - x
        private val h = box.bottom - y
        private val cover = box.cover
        private val offsets = IntArray(SIDE * SIDE) {
            ((2 * (it / SIDE) + 1) * h / (2 * SIDE)) * width + (2 * (it % SIDE) + 1) * w / (2 * SIDE)
        }
        private val base = IntArray(offsets.size)
        private val radius = (minOf(w,h) / 3 + 4).coerceIn(6, 14)
        private val stride = 2 * radius + 1
        private val scores = IntArray(stride * stride)
        private var threshold = 0

        fun start(frame: ByteArray): Boolean {
            if (w < SIDE || h < SIDE) return false
            for (i in base.indices) base[i] = frame[width * y + x + offsets[i]].toInt() and 255
            val avg = base.sum() / base.size
            val contrast = base.sumOf { abs(it - avg) } / base.size
            if (contrast < 13) return false
            threshold = minOf(29, (contrast * .58).roundToInt()) * base.size
            return true
        }

        fun follow(frame: ByteArray): VideoMask? {
            var best = threshold + 1
            var bx = 0
            var by = 0
            scores.fill(Int.MAX_VALUE)
            val left = maxOf(-x,-radius)
            val top = maxOf(-y,-radius)
            val right = minOf(width - w - x,radius)
            val bottom = minOf(height - h - y,radius)
            for (dy in top..bottom) for (dx in left..right) {
                val row = (y + dy) * width + x + dx
                var cost = 0
                for (i in offsets.indices) {
                    cost += abs((frame[row + offsets[i]].toInt() and 255) - base[i])
                    if (cost > threshold + base.size * 5) break
                }
                scores[(dy + radius) * stride + dx + radius] = cost
                if (cost < best) {
                    best = cost
                    bx = dx
                    by = dy
                }
            }
            // A second plausible match, or reaching the edge of the search,
            // means the target may be lost. Do not keep showing a stale region.
            if (best > threshold || abs(bx) >= radius || abs(by) >= radius) return null
            for (dy in top..bottom) for (dx in left..right) {
                if (abs(dx - bx) <= maxOf(2, w / 6) && abs(dy - by) <= maxOf(2, h / 6)) continue
                if (scores[(dy + radius) * stride + dx + radius] <= best + base.size * 4) return null
            }
            val padX = w / 3 + 3
            val padY = h / 3 + 3
            val mask = VideoMask(
                (x + minOf(bx,0) - padX).coerceAtLeast(0).toDouble() / width,
                (y + minOf(by,0) - padY).coerceAtLeast(0).toDouble() / height,
                (x + maxOf(bx,0) + w + padX).coerceAtMost(width).toDouble() / width,
                (y + maxOf(by,0) + h + padY).coerceAtMost(height).toDouble() / height, cover)
            x += bx
            y += by
            return mask
        }

        fun clear() { base.fill(0); scores.fill(0); offsets.fill(0) }
    }

    private companion object { const val SIDE = 10 }
}
