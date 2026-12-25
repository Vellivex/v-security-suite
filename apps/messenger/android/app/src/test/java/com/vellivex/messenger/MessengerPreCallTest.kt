// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerPreCallTest {
    private val plain = CallMediaChoice(MessengerVoiceEffect.Original, false)
    private val masked = plain.copy(blur = true)
    private val effect = plain.copy(voice = MessengerVoiceEffect.Deep)

    @Test fun aSecondDialogCannotDialOrRecordUntilPreviewHardwareIsReleased() {
        val gate = CallPreviewGate()
        val audio = Any()
        val camera = Any()
        var cancelling = false
        assertTrue(gate.acquire(audio) { cancelling = true })
        assertFalse(gate.stopForCall())
        assertTrue(cancelling)
        assertFalse(gate.acquire(camera) { fail() })
        gate.release(camera)
        assertFalse(gate.stopForCall())
        gate.release(audio)
        assertTrue(gate.stopForCall())
        var closed = false
        assertTrue(gate.acquire(camera) { closed = true; gate.release(camera) })
        gate.release(audio)
        assertTrue(gate.stopForCall())
        assertTrue(closed)
    }

    @Test fun localCameraTargetsTheSameAspectAndDimensionsAsCallCapture() {
        val modes = listOf(640 to 360, 480 to 360, 640 to 480, 320 to 240, 1280 to 720)
        assertEquals(640 to 480, callPreviewSize(modes, false))
        assertEquals(320 to 240, callPreviewSize(modes, true))
        assertEquals(480 to 360, callPreviewSize(modes - (640 to 480), false))
        assertEquals(640 to 360, callPreviewSize(listOf(640 to 360,1280 to 720), false))
        assertThrows(NoSuchElementException::class.java) { callPreviewSize(listOf(641 to 481), false) }
    }

    @Test fun blurIncludesTheWholePictureWithoutCroppingItsBorders() {
        for ((width,height) in listOf(640 to 480, 320 to 240, 640 to 360)) {
            val data = ByteArray(width * height * 3 / 2) { i ->
                when {
                    i >= width * height -> 128.toByte()
                    i % width in 1 until width - 1 && i / width in 1 until height - 1 -> 16
                    else -> 235.toByte()
                }
            }
            val (w,h,pixels) = preCallPixels(data, width, height, true)
            for (y in 0 until h) for (x in 0 until w) {
                val edge = x == 0 || x == w-1 || y == 0 || y == h-1
                assertEquals(edge, (pixels[y*w+x] and 255) > 0)
            }
        }
    }

    @Test fun aChoiceAppliesOnlyAgainstTheReviewedDefaultsAndCurrentAccess() {
        assertTrue(callMediaMatches(true,true,plain,plain,plain,false))
        for (choice in listOf(masked, effect, effect.copy(blur = true))) {
            assertTrue(callMediaMatches(true,true,choice,plain,plain,true))
            assertFalse(callMediaMatches(true,true,choice,plain,plain,false))
            assertFalse(callMediaMatches(true,true,choice,plain,null,true))
            assertFalse(callMediaMatches(true,true,choice,plain,effect,true))
            assertFalse(callMediaMatches(true,true,choice,plain,masked,true))
            assertFalse(callMediaMatches(true,true,plain,choice,choice,false))
            assertTrue(callMediaMatches(true,true,plain,choice,choice,true))
        }
    }

    @Test fun cameraFreeAnswerStillRequiresVideoVoiceAndNeverRequestsCamera() {
        val invite = newMessengerCallInvite("!chat:example.test","@a:example.test","@b:example.test",true)
        val choice = effect.copy(blur = true)
        val consent = AcceptedCall(invite,false,true,choice.forCamera(false),masked)
        assertEquals(effect,consent.media)
        assertArrayEquals(arrayOf(android.Manifest.permission.RECORD_AUDIO),consent.permissions())
        assertFalse(callMediaMatches(true,false,choice,masked,masked,true))
        assertTrue(callMediaMatches(true,false,effect,masked,masked,true))
        assertFalse(callMediaMatches(true,false,effect,masked,masked,false))
        assertFalse(callMediaMatches(true,false,plain,effect,effect,false))
        assertFalse(callMediaMatches(false,true,plain,plain,plain,true))
        assertFalse(callMediaMatches(false,false,plain,masked,masked,true))
        assertTrue(callMediaMatches(true,false,plain,masked,masked,false))
        assertThrows(IllegalArgumentException::class.java) { AcceptedCall(invite,false,true,masked,plain) }
        assertThrows(IllegalArgumentException::class.java) { AcceptedCall(invite,false,media = effect) }
        assertThrows(IllegalArgumentException::class.java) { AcceptedCall(invite,false,mediaBaseline = plain) }
    }

    @Test fun previewSamplesAreProcessedInMemoryAndThePlaybackCopyIsClearedEvenOnFailure() {
        val input = ShortArray(PREVIEW_SAMPLE_COUNT) { ((it % 101) * 131).toShort() }
        val unchanged = input.copyOf()
        for (voice in MessengerVoiceEffect.entries) {
            var playback: ShortArray? = null
            withPreviewPcm(input,voice) {
                playback = it
                assertNotSame(input,it)
                assertEquals(voice == MessengerVoiceEffect.Original, it.contentEquals(input))
            }
            assertTrue(checkNotNull(playback).all { it == 0.toShort() })
            assertThrows(IllegalStateException::class.java) {
                withPreviewPcm(input,voice) { playback = it; error("synthetic audio failure") }
            }
            assertTrue(checkNotNull(playback).all { it == 0.toShort() })
            assertArrayEquals(unchanged,input)
        }
    }

    @Test fun blurredPreviewProducesOnlyATinyFrameWithNoClearFallback() {
        val width = 640
        val height = 480
        val data = ByteArray(width*height*3/2) { if (it < width*height) (16 + it % 219).toByte() else 128.toByte() }
        val clear = preCallPixels(data,width,height,false)
        val blur = preCallPixels(data,width,height,true)
        assertEquals(320,clear.first)
        assertEquals(240,clear.second)
        assertEquals(9,blur.first)
        assertEquals(9,blur.second)
        assertEquals(81,blur.third.size)
        assertTrue(blur.third.all { it ushr 24 == 255 })
        assertTrue(blur.third.distinct().size > 1)
        assertThrows(IllegalArgumentException::class.java) { preCallPixels(data,641,height,true) }
        assertThrows(IllegalArgumentException::class.java) { preCallPixels(data.copyOf(10),width,height,true) }
    }
}
