package com.vellivex.messenger

import kotlin.math.roundToInt

internal const val MAX_CLIP_INPUT = 256L * 1024 * 1024
internal const val MAX_CLIP_US = 300_000_000L
internal const val MAX_CLIP_AUDIO = 8 * 1024 * 1024
internal const val MAX_CLIP_SAMPLES = 20_000

// Never persist the input URI, filename or media tags in this description.
// Null audio means no sound. A negative value requires an explicit silent copy.
internal data class ClipInfo(
    val size: Long, val durationUs: Long, val width: Int, val height: Int,
    val rotation: Int, val fps: Int, val audioBytes: Int?, val reviewed: Boolean = false,
) {
    init {
        if (reviewed) require(size in 1..MAX_ATTACHMENT_BYTES.toLong())
        else require(size in (MAX_ATTACHMENT_BYTES + 1L)..MAX_CLIP_INPUT)
        require(durationUs in 1..MAX_CLIP_US)
        require(width in 96..4096 && height in 96..4096 && width.toLong() * height <= 8_900_000L)
        require(maxOf(width, height) <= minOf(width, height) * 4)
        require(rotation in setOf(0, 90, 180, 270) && fps in 1..60)
        require(audioBytes == null || audioBytes == -1 || audioBytes in 1..MAX_CLIP_AUDIO)
    }

    val canKeepSound get() = audioBytes != null && audioBytes > 0
    val seconds get() = (durationUs + 999_999) / 1_000_000
}

internal data class ClipPlan(val width: Int, val height: Int, val fps: Int, val bitrate: Int, val sound: Boolean)

// Reserve space for the measured AAC packets, MP4 tables and codec variation.
// A second pass, if needed, can shrink video only. Never trim or discard audio.
internal fun ClipInfo.plan(sound: Boolean, smaller: Boolean = false): ClipPlan {
    require(!sound || canKeepSound)
    val available = MAX_ATTACHMENT_BYTES - 512 * 1024 - if (sound) requireNotNull(audioBytes) else 0
    val rate = (available * 8L * (if (smaller) 50 else 80) / (100L * seconds))
        .coerceIn(48_000L, if (smaller) 950_000L else 1_850_000L).toInt()
    val edge = when {
        rate >= 1_100_000 -> 960
        rate >= 650_000 -> 768
        rate >= 360_000 -> 640
        rate >= 220_000 -> 480
        rate >= 125_000 -> 384
        else -> 320
    }
    val scale = minOf(1.0, edge.toDouble() / maxOf(width, height))
    fun aligned(value: Int) = (value * scale / 16.0).roundToInt().coerceAtMost(value / 16) * 16
    val outFps = minOf(fps, when {
        rate < 125_000 -> 12
        rate < 360_000 -> 15
        else -> 24
    })
    return ClipPlan(aligned(width), aligned(height), outFps, rate, sound)
}

// Source presentation timestamps, never decoded frame numbers, define the
// timeline. This also handles a variable-rate recording without speeding it up.
internal class ClipCadence(private val fps: Int) {
    init { require(fps in 1..60) }
    private var next = 0L
    fun take(ptsUs: Long): Boolean {
        require(ptsUs in 0..MAX_CLIP_US)
        if (ptsUs < next) return false
        // Treat the floor of a fractional frame boundary as the next slot.
        next = ((ptsUs * fps + fps - 1) / 1_000_000L + 1L) * 1_000_000L / fps
        return true
    }
}
