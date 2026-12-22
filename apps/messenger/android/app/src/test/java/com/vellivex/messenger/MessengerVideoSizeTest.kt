package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerVideoSizeTest {
    private val source = ClipInfo(MAX_CLIP_INPUT, MAX_CLIP_US, 3840, 2160, 90, 60, MAX_CLIP_AUDIO)

    @Test fun plansLeaveHeadroomForAudioAndNeverChangeTheSendLimit() {
        assertEquals(12 * 1024 * 1024, MAX_ATTACHMENT_BYTES)
        for (length in listOf(1L, 10_100_000L, 60_000_000L, 140_000_000L, MAX_CLIP_US)) {
            val clip = source.copy(durationUs = length)
            for (sound in listOf(true, false)) {
                val first = clip.plan(sound)
                val second = clip.plan(sound, smaller = true)
                assertTrue(second.bitrate < first.bitrate)
                for (plan in listOf(first, second)) {
                    val audio = if (sound) MAX_CLIP_AUDIO else 0
                    assertTrue(plan.bitrate * clip.seconds / 8 + audio + 512 * 1024 <= MAX_ATTACHMENT_BYTES)
                    assertEquals(sound, plan.sound)
                    assertTrue(plan.fps in 1..24)
                    assertTrue(plan.width in 96..960 && plan.height in 80..960)
                    assertEquals(0, plan.width % 16)
                    assertEquals(0, plan.height % 16)
                }
            }
        }
    }

    @Test fun soundIsNeverSilentlyLostAndSmallClipsAreNotEnlarged() {
        assertTrue(source.canKeepSound)
        assertTrue(source.plan(true).sound)
        assertFalse(source.plan(false).sound)
        for (audio in listOf(null, -1)) {
            val clip = source.copy(width = 160, height = 288, audioBytes = audio, fps = 10)
            assertFalse(clip.canKeepSound)
            assertThrows(IllegalArgumentException::class.java) { clip.plan(true) }
            val plan = clip.plan(false)
            assertEquals(160, plan.width)
            assertEquals(288, plan.height)
            assertEquals(10, plan.fps)
        }
    }

    @Test fun malformedOrUnboundedInputsAreRejectedBeforeAPlatformCodecIsOpened() {
        val invalid = listOf<() -> ClipInfo>(
            { source.copy(size = MAX_ATTACHMENT_BYTES.toLong()) }, { source.copy(size = MAX_CLIP_INPUT + 1) },
            { source.copy(durationUs = 0) }, { source.copy(durationUs = MAX_CLIP_US + 1) },
            { source.copy(rotation = 45) }, { source.copy(audioBytes = MAX_CLIP_AUDIO + 1) },
            { source.copy(width = Int.MAX_VALUE) }, { source.copy(height = 4096) },
            { source.copy(fps = 61) }, { source.copy(width = 100) },
        )
        invalid.forEach { input -> assertThrows(IllegalArgumentException::class.java) { input() } }
    }

    @Test fun presentationTimesSurviveRateReductionAndDuplicateFramesCannotBeSent() {
        for (fps in listOf(10, 12, 15, 24)) {
            val clock = ClipCadence(fps)
            val times = (0 until 600).map { it * 1_000_000L / 60 }.filter(clock::take)
            assertEquals(10 * fps, times.size)
            assertEquals(0L, times.first())
            assertTrue(times.last() in 9_900_000L..9_999_999L)
            assertFalse(clock.take(times.last()))
        }
        val variable = ClipCadence(24)
        assertTrue(variable.take(0))
        assertTrue(variable.take(41_666))
        assertFalse(variable.take(41_666))
        assertTrue(variable.take(9_000_000))
        assertFalse(variable.take(9_000_001))
        assertThrows(IllegalArgumentException::class.java) { variable.take(MAX_CLIP_US + 1) }
    }
}
