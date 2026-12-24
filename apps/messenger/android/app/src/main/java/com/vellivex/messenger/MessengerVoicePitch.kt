// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import kotlin.math.roundToInt

/**
 * Apply a pitch effect only to the input provided by the user. Two overlapping
 * variable delays crossfade as one reaches the edge of its 32 ms window. The
 * two read heads advance at 4/5 or 5/4 speed, without changing the number of
 * output frames. Channels share the clock, never each other's audio.
 *
 * Use one instance per recording. No allocation per frame, no PCM on disk.
 * This is an effect for playback, not a guarantee of anonymity.
 */
internal class MessengerVoicePitch(effect: MessengerVoiceEffect, rate: Int, private val channels: Int) : AutoCloseable {
    init {
        require(rate in 8_000..96_000 && channels in 1..2)
        require(effect != MessengerVoiceEffect.Original)
    }

    private val step = if (effect == MessengerVoiceEffect.Lower) 4 else -5
    private val half = rate * 16 / 1000
    private val span = 2 * half * TICKS
    private val frames = 2 * half + 2
    private val memory = ShortArray(frames * channels)
    private var cursor = 0
    private var phase = 0
    private var closed = false

    private fun sample(delay: Int, channel: Int): Double {
        var point = cursor - 1 - delay / TICKS
        if (point < 0) point += frames
        val earlier = if (point == 0) frames - 1 else point - 1
        val a = memory[point * channels + channel].toInt()
        val b = memory[earlier * channels + channel].toInt()
        return a + (b - a) * (delay % TICKS) / TICKS.toDouble()
    }

    // count is the number of interleaved PCM16 samples, including all channels.
    fun process(pcm: ShortArray, count: Int = pcm.size) {
        check(!closed)
        require(count in 0..pcm.size && count % channels == 0)
        var offset = 0
        while (offset < count) {
            val opposite = (phase + span / 2) % span
            val t = 2.0 * minOf(phase, span - phase) / span
            val weight = t * t * (3.0 - 2.0 * t)
            for (channel in 0 until channels) {
                memory[cursor * channels + channel] = pcm[offset]
                val a = sample(phase, channel)
                val b = sample(opposite, channel)
                pcm[offset++] = (b + weight * (a - b)).roundToInt().coerceIn(-32768, 32767).toShort()
            }
            cursor = (cursor + 1) % frames
            phase = (phase + step + span) % span
        }
    }

    override fun close() {
        memory.fill(0)
        closed = true
    }

    private companion object { const val TICKS = 20 }
}
