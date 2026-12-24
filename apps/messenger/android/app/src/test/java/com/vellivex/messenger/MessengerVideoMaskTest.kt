// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerVideoMaskTest {
    @Test fun aDisplayedCornerRotatesBackToTheExactEncodedRegion() {
        val mask = VideoMask(0.0, 0.0, 0.5, 0.25, true)
        val expected = mapOf(0 to listOf(0, 0, 64, 16), 90 to listOf(0, 32, 32, 64),
            180 to listOf(64, 48, 128, 64), 270 to listOf(96, 0, 128, 32))
        for ((turn, bounds) in expected) {
            val box = mask.raw(128, 64, turn)
            assertEquals(bounds, listOf(box.left, box.top, box.right, box.bottom))
            for (chroma in listOf(false, true)) {
                val w = if (chroma) 64 else 128
                val h = w / 2
                val data = ByteArray(w * h) { 42 }
                VideoPlaneMasks(w, h, turn, listOf(mask), chroma).apply(data)
                val scale = if (chroma) 2 else 1
                for (index in data.indices) {
                    val included = index % w * scale in box.left until box.right &&
                        index / w * scale in box.top until box.bottom
                    val expectedValue = if (!included) 42 else if (chroma) 128 else 16
                    assertEquals(expectedValue, data[index].toInt() and 255)
                }
            }
        }
    }

    @Test fun blurFlattensFineDetailWithoutTouchingUnselectedPixels() {
        val first = VideoMask(0.25, 0.25, 0.75, 0.75, false)
        val before = ByteArray(128 * 128) { if ((it % 128 + it / 128) % 2 == 0) 0 else -1 }
        val after = before.copyOf()
        VideoPlaneMasks(128, 128, 0, listOf(first), false).apply(after)
        for (index in before.indices) {
            val inside = index % 128 in 32..95 && index / 128 in 32..95
            assertEquals(if (inside) 127 else before[index].toInt(), after[index].toInt())
        }
    }

    @Test fun anOverlappingBlurCannotSpreadDetailsFromUnderACover() {
        val blur = VideoMask(0.0, 0.0, 1.0, 1.0, false)
        val black = VideoMask(0.2, 0.3, 0.6, 0.81, true)
        for (regions in listOf(listOf(blur, black), listOf(black, blur))) {
            val first = ByteArray(192 * 160) { (it * 67).toByte() }
            val second = first.copyOf()
            val box = black.raw(192, 160, 90)
            for (y in box.top until box.bottom) second.fill(-1, y * 192 + box.left, y * 192 + box.right)
            val masks = VideoPlaneMasks(192, 160, 90, regions, false)
            masks.apply(first)
            masks.apply(second)
            assertArrayEquals(first, second)
            for (y in box.top until box.bottom) for (x in box.left until box.right)
                assertEquals(16, second[y * 192 + x].toInt())
        }
    }

    @Test fun outwardRoundingStillCoversTheWholeSelectionAfterTheSmallerPass() {
        val mask = VideoMask(0.122, 0.287, 0.513, 0.876, true)
        val clip = ClipInfo(1_200_000, 90_000_000L, 1920, 1080, 0, 30, null, reviewed = true)
        for (small in listOf(false, true)) {
            val plan = clip.plan(false, small)
            for (scale in 1..2) {
                val w = plan.width / scale
                val h = plan.height / scale
                val box = mask.raw(w, h, 0)
                assertTrue(box.left <= mask.left * w && box.top <= mask.top * h)
                assertTrue(box.right >= mask.right * w && box.bottom >= mask.bottom * h)
            }
        }
    }

    @Test fun incompleteOrMalformedEditsCannotStart() {
        val mask = VideoMask(0.0, 0.0, 1.0, 1.0, true)
        for (value in listOf(Double.NaN, Double.NEGATIVE_INFINITY, -1.0, 1.0, 1.1))
            assertThrows(IllegalArgumentException::class.java) { VideoMask(value, 0.0, 1.0, 1.0, false) }
        assertThrows(IllegalStateException::class.java) { mask.raw(96, 96, 45) }
        for (count in listOf(0, MAX_VIDEO_MASKS + 1)) assertThrows(IllegalArgumentException::class.java) {
            VideoPlaneMasks(96, 96, 0, List(count) { mask }, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            VideoPlaneMasks(96, 96, 0, listOf(mask), false).apply(ByteArray(96 * 95))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClipInfo(MAX_ATTACHMENT_BYTES + 1L, 1_000_000, 128, 128, 0, 24, null, reviewed = true)
        }
    }
}
