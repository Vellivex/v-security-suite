// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MessengerVoicePitchTest {
    private val presets = MessengerVoiceEffect.entries.filter { it != MessengerVoiceEffect.Original }
    private fun note() = MessengerMediaDraft("Voice note.m4a", "audio/mp4",
        byteArrayOf(1, 2, 3), voice = true, durationMillis = 1_500)

    @Test fun pitchDirectionIsCorrectWithoutChangingTheFrameCount() {
        // A linear ramp makes the read-head speed measurable at the centre
        // of each crossfade window. No microphone or playback is involved.
        for ((effect, centre, delta) in listOf(Triple(presets.first(), 1280, 26), Triple(MessengerVoiceEffect.Higher, 1024, 40))) {
            val samples = ShortArray(2000) { (it * 8 - 12000).toShort() }
            MessengerVoicePitch(effect, 8000, 1).use { it.process(samples) }
            assertEquals(0, samples.first().toInt())
            assertTrue(abs(samples[centre + 2] - samples[centre - 2] - delta) <= 1)
            assertEquals(2000, samples.size)
        }
    }

    @Test fun allPresetRatesAreDistinctAndRetainOlderSettings() {
        assertEquals(4, presets.size)
        assertEquals(setOf(4, -5, 7, -9), presets.map { it.delayTicks }.toSet())
        for (effect in presets) assertEquals(effect, storedEffect(effect.name))
        assertThrows(IllegalArgumentException::class.java) { storedEffect("unknown") }
        val outputs = presets.map { effect ->
            val data = ShortArray(4096) { ((it * 27 % 5000) - 2500).toShort() }
            MessengerVoicePitch(effect, 16000, 1).use { it.process(data) }
            data.toList()
        }
        assertEquals(presets.size, outputs.distinct().size)
    }

    @Test fun processingIsStableAcrossCodecBoundariesAndNeverMixesChannels() {
        for (rate in listOf(8000, 22050, 24000, 44100, 48000, 96000)) for (effect in presets) {
            val input = ShortArray(24_576) { if (it % 2 == 0) (it * 731).toShort() else 0 }
            val whole = input.copyOf()
            MessengerVoicePitch(effect, rate, 2).use { it.process(whole) }
            assertFalse(whole.contentEquals(input))
            assertTrue(whole.indices.all { it % 2 == 0 || whole[it].toInt() == 0 })
            val parts = ShortArray(input.size)
            MessengerVoicePitch(effect, rate, 2).use { processor ->
                for (offset in input.indices step 510) {
                    val count = minOf(input.size - offset, 510)
                    val partial = ShortArray(512) { -3 }
                    input.copyInto(partial, 0, offset, offset + count)
                    processor.process(partial, count)
                    assertEquals(-3, partial[count].toInt())
                    partial.copyInto(parts, offset, 0, count)
                }
            }
            assertArrayEquals(whole, parts)
        }
    }

    @Test fun silenceStaysSilentAndInvalidOrClosedStreamsCannotPassThrough() {
        for (effect in presets) {
            val pitch = MessengerVoicePitch(effect, 24000, 2)
            val zero = ShortArray(8192)
            pitch.process(zero)
            assertArrayEquals(ShortArray(zero.size), zero)
            assertThrows(IllegalArgumentException::class.java) { pitch.process(zero, -1) }
            assertThrows(IllegalArgumentException::class.java) { pitch.process(zero, zero.size + 2) }
            assertThrows(IllegalArgumentException::class.java) { pitch.process(zero, 3) }
            pitch.close()
            assertThrows(IllegalStateException::class.java) { pitch.process(zero) }
        }
        assertThrows(IllegalArgumentException::class.java) { MessengerVoicePitch(presets.first(), 0, 1) }
        assertThrows(IllegalArgumentException::class.java) { MessengerVoicePitch(presets.first(), 24000, 3) }
        assertThrows(IllegalArgumentException::class.java) { MessengerVoicePitch(MessengerVoiceEffect.Original, 24000, 1) }
    }

    @Test fun onlyExplicitOriginalPreservesTheSourceWithoutCheckingSubscription() = runBlocking<Unit> {
        val unedited = note()
        val draft = prepareVoiceNote(unedited, MessengerVoiceEffect.Original, { error("Unexpected access check") }) {
            _, _ -> error("Unexpected codec operation")
        }
        assertSame(unedited, draft)
        assertArrayEquals(byteArrayOf(1, 2, 3), draft.bytes)
    }

    @Test fun onlyProcessedBytesReachReviewAndTheSourceIsWiped() = runBlocking<Unit> {
        for (effect in presets) {
            val original = note()
            var checks = 0
            val draft = prepareVoiceNote(original, effect, { ++checks <= 2 }) { bytes, chosen ->
                assertSame(effect, chosen)
                assertArrayEquals(byteArrayOf(1, 2, 3), bytes)
                byteArrayOf(4, 5)
            }
            assertEquals(2, checks)
            assertArrayEquals(ByteArray(3), original.bytes)
            assertArrayEquals(byteArrayOf(4, 5), draft.bytes)
            assertTrue(draft.voice)
            assertEquals(original.name, draft.name)
            assertEquals(original.durationMillis, draft.durationMillis)
        }
    }

    @Test fun expiredOrRevokedAccessDiscardsBothCopies() {
        for (permitted in 0..1) {
            val original = note()
            val changed = byteArrayOf(4, 5)
            var checks = 0
            var transforms = 0
            assertThrows(IllegalStateException::class.java) { runBlocking {
                prepareVoiceNote(original, presets.first(), { ++checks <= permitted }) { _, _ ->
                    transforms++
                    changed
                }
            } }
            assertEquals(permitted, transforms)
            assertArrayEquals(ByteArray(3), original.bytes)
            if (transforms == 1) assertArrayEquals(ByteArray(2), changed)
        }
    }

    @Test fun unchangedOutputFailureAndCancellationNeverExposeTheOriginal() {
        for (mode in 0..3) {
            val original = note()
            val unchanged = original.bytes.copyOf()
            val type = if (mode == 3) CancellationException::class.java else IllegalStateException::class.java
            assertThrows(type) { runBlocking {
                prepareVoiceNote(original, presets.last(), { true }) { bytes, _ ->
                    when (mode) {
                        0 -> unchanged
                        1 -> bytes
                        2 -> error("Codec failure")
                        else -> throw CancellationException("Dismissed")
                    }
                }
            } }
            assertArrayEquals(ByteArray(3), original.bytes)
            if (mode == 0) assertArrayEquals(ByteArray(3), unchanged)
        }
    }
}
