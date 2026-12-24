// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.graphics.Bitmap
import android.graphics.PointF
import android.media.FaceDetector
import java.util.Base64
import org.json.JSONArray

/** One detector per clip or camera session. Only an upright, reduced luma
 * plane is used. Do not log samples, save them or pass them to a service. */
private class LocalFaceMasks(private val width: Int, private val height: Int) : AutoCloseable {
    private val photo = Bitmap.createBitmap(width,height,Bitmap.Config.RGB_565)
    private val pixels = IntArray(width * height)
    private val faces = arrayOfNulls<FaceDetector.Face>(MAX_VIDEO_MASKS + 1)
    private val detector = FaceDetector(width, height, faces.size)

    fun find(frame: ByteArray): List<VideoMask> {
        try {
            for (i in frame.indices) pixels[i] = -0x1000000 or ((frame[i].toInt() and 255) * 0x010101)
            photo.setPixels(pixels, 0, width, 0, 0, width, height)
            val count = detector.findFaces(photo,faces)
            if (count !in 1..MAX_VIDEO_MASKS) return emptyList()
            val result = mutableListOf<VideoMask>()
            for (i in 0 until count) {
                val face = faces[i] ?: return emptyList()
                val eyes = PointF().also { face.getMidPoint(it) }
                val span = face.eyesDistance().toDouble()
                if (!span.isFinite() || span < 5.0 || face.confidence() < .5f) return emptyList()
                result += VideoMask(
                    ((eyes.x - span * 1.85) / width).coerceIn(0.0,1.0),
                    ((eyes.y - span * 2.1) / height).coerceIn(0.0,1.0),
                    ((eyes.x + span * 1.85) / width).coerceIn(0.0,1.0),
                    ((eyes.y + span * 2.5) / height).coerceIn(0.0,1.0), true)
            }
            return result
        } finally {
            pixels.fill(0)
            faces.fill(null)
            photo.eraseColor(android.graphics.Color.BLACK)
        }
    }

    override fun close() { photo.recycle() }
}

internal class MovingVideoMasks(
    private val width: Int, private val height: Int, regions: List<VideoMask>,
) : AutoCloseable {
    private var detector: LocalFaceMasks? = null
    private val tracker = FrameMaskTracker(width,height,regions) { frame ->
        try {
            val engine = detector ?: LocalFaceMasks(width,height).also { detector = it }
            engine.find(frame)
        } catch (_: LinkageError) {
            // Some WebView devices ship without a native face detector.
            // An empty match instructs the common tracker to cover this frame.
            emptyList()
        }
    }

    fun next(frame: ByteArray) = tracker.next(frame)

    override fun close() {
        tracker.close()
        detector?.close()
        detector = null
    }
}

/** Bounded, local-only interface on the two bundled video call pages.
 * A blank result instructs the renderer to cover the full frame. */
internal class CallMaskTracking : AutoCloseable {
    private var session: MovingVideoMasks? = null
    private var w = 0
    private var h = 0
    private var retired = false
    private fun reset() { session?.close(); session = null }

    @Synchronized fun process(width: Int, height: Int, setup: String, luma: String): String {
        if (retired) return ""
        try {
            if (setup == "clear") { reset(); return "" }
            require(width in 32..TRACKING_EDGE && height in 32..TRACKING_EDGE &&
                width % 2 == 0 && height % 2 == 0 && setup.length <= 1024 &&
                luma.length == ((width * height + 2) / 3) * 4)
            if (setup.isNotEmpty()) {
                reset()
                val regions = if (setup == "faces") listOf(VideoMask(0.0,0.0,1.0,1.0,true,MaskMovement.Faces))
                else {
                    val boxes = JSONArray(setup)
                    require(boxes.length() in 1..MAX_FOLLOW_AREAS)
                    List(boxes.length()) { i ->
                        val b = boxes.getJSONArray(i)
                        require(b.length() == 4)
                        VideoMask(b.getDouble(0),b.getDouble(1),b.getDouble(2),b.getDouble(3),true,MaskMovement.Follow)
                    }
                }
                w = width
                h = height
                session = MovingVideoMasks(width,height,regions)
            }
            require(w == width && h == height)
            val frame = Base64.getDecoder().decode(luma)
            try {
                require(frame.size == width * height)
                val found = checkNotNull(session).next(frame)
                val result = JSONArray()
                for (box in found) result.put(JSONArray().put(box.left).put(box.top).put(box.right).put(box.bottom))
                return result.toString()
            } finally { frame.fill(0) }
        } catch (_: Exception) {
            reset()
            return ""
        }
    }

    @Synchronized override fun close() { retired = true; reset() }
}
