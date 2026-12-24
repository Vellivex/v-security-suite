// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class MessengerMaskTrackingTest {
    private val w = 128
    private val h = 96
    private val template = Random(52).nextBytes(24 * 24)
    private val follow = VideoMask(24.0/w,24.0/h,48.0/w,48.0/h,true,MaskMovement.Follow)
    private val faces = VideoMask(0.0,0.0,1.0,1.0,false,MaskMovement.Faces)
    private fun frame(left: Int = 24, top: Int = 24): ByteArray {
        val pixels = ByteArray(w*h) { 45 }
        for (y in 0 until 24) template.copyInto(pixels,(top+y)*w+left,y*24,y*24+24)
        return pixels
    }
    private fun tracker() = FrameMaskTracker(w,h,listOf(follow)) { error("Unexpected face lookup") }
    private fun hidden(masks: List<VideoMask>) {
        val box = masks.single()
        assertTrue(box.cover)
        assertEquals(listOf(0.0,0.0,1.0,1.0),listOf(box.left,box.top,box.right,box.bottom))
        for (chroma in listOf(false,true)) {
            val data = ByteArray(w*h) { 77 }
            VideoPlaneMasks(w,h,90,masks,chroma).apply(data)
            assertTrue(data.all { (it.toInt() and 255) == if (chroma) 128 else 16 })
        }
    }

    @Test fun followsMotionWithPaddingWhileKeepingTheManualMask() {
        val fixed = VideoMask(0.0,0.0,.1,.1,false)
        FrameMaskTracker(w,h,listOf(fixed,follow)) { emptyList() }.use { tracker ->
            for (i in 0..16) {
                val x = 24 + 3*i
                val y = 24 + i
                val found = tracker.next(frame(x,y))
                assertSame(fixed,found.first())
                val box = found.last().raw(w,h,0)
                assertTrue(box.cover)
                assertTrue(box.left in (x-15)..(x-4) && box.top in (y-14)..(y-4))
                assertTrue(box.right >= x+28 && box.bottom >= y+28)
            }
        }
    }

    @Test fun lossNeverRevealsTheNextFramesOrReacquiresAnImpostor() {
        for (bad in listOf(ByteArray(w*h),ByteArray(0),frame(82,42),frame(36,24))) {
            tracker().use { tracker ->
                assertTrue(tracker.next(frame()).single().left > 0)
                hidden(tracker.next(bad))
                hidden(tracker.next(frame()))
            }
        }
        val closed = tracker()
        closed.close()
        hidden(closed.next(frame()))
    }

    @Test fun uniformAmbiguousAndSmallRegionsCoverEverythingInsteadOfDrifting() {
        tracker().use { hidden(it.next(ByteArray(w*h) { 73 })) }
        tracker().use { hidden(it.next(ByteArray(w*h) { i -> if ((i%w)%6 < 3) 40 else -30 })) }
        val small = VideoMask(.2,.2,.22,.22,false,MaskMovement.Follow)
        FrameMaskTracker(w,h,listOf(small)) { emptyList() }.use { hidden(it.next(frame())) }
        assertThrows(IllegalArgumentException::class.java) {
            FrameMaskTracker(w,h,List(4) { follow }) { emptyList() }
        }
    }

    @Test fun faceDetectionRunsOnThisFrameAndCoversOnZeroFewerOrExcessFaces() {
        val one = VideoMask(.1,.1,.3,.3,true)
        val two = VideoMask(.6,.1,.8,.3,true)
        val current = frame()
        var detections = emptyList<VideoMask>()
        FrameMaskTracker(w,h,listOf(faces)) { assertSame(current,it); detections }.use { tracker ->
            hidden(tracker.next(current))
            detections = listOf(one,two)
            val found = tracker.next(current)
            assertEquals(listOf(.1,.6),found.map { it.left })
            assertTrue(found.none { it.cover })
            detections = listOf(two)
            hidden(tracker.next(current))
            detections = listOf(two,one)
            assertEquals(2,tracker.next(current).size)
            detections = List(MAX_VIDEO_MASKS+1) { one }
            hidden(tracker.next(current))
        }
    }
}
