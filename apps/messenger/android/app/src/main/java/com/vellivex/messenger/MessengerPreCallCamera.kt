// SPDX-License-Identifier: GPL-3.0-or-later
@file:Suppress("DEPRECATION")

package com.vellivex.messenger

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Handler
import android.os.Looper
import android.view.Surface
import kotlin.math.abs

/** Match call capture's 4:3 targets. Prefer the same shape if that exact mode
 * isn't available, and always show the whole frame that the camera supplies. */
internal fun callPreviewSize(modes: List<Pair<Int,Int>>, reduced: Boolean): Pair<Int,Int> {
    val target = if (reduced) 320 else 640
    return modes.asSequence().filter { (w,h) ->
        w in 160..1280 && h in 120..1280 && w % 2 == 0 && h % 2 == 0
    }.minWith(compareBy<Pair<Int,Int>>(
        { (w,h) -> abs(w.toDouble()/h - 4.0/3) },
        { (w,h) -> abs(w - target) + abs(h - target * 3/4) }))
}

/** Convert a front-camera frame into its only displayable local preview. The masked
 * path produces at most the same 9 × 9 samples as the bundled camera mask renderer.
 * It never creates a full-resolution RGB image or displays the camera surface. */
internal fun preCallPixels(nv21: ByteArray, width: Int, height: Int, blur: Boolean): Triple<Int, Int, IntArray> {
    require(width in 32..1920 && height in 32..1920 && width % 2 == 0 && height % 2 == 0)
    val size = width * height
    require(nv21.size >= size * 3 / 2)
    val step = (maxOf(width, height) + 319) / 320
    val w = if (blur) minOf(9, width / 16) else width / step
    val h = if (blur) minOf(9, height / 16) else height / step
    val rgb = IntArray(w * h)
    fun channel(value: Int) = (value shr 8).coerceIn(0,255)
    for (row in 0 until h) for (col in 0 until w) {
        var y = 0
        var v = 0
        var u = 0
        val left = if (blur) col * width / w else (2 * col + 1) * width / (2 * w)
        val top = if (blur) row * height / h else (2 * row + 1) * height / (2 * h)
        val right = if (blur) (col + 1) * width / w else left + 1
        val bottom = if (blur) (row + 1) * height / h else top + 1
        for (z in top until bottom) for (x in left until right) {
            val offset = size + z / 2 * width + (x and -2)
            y += nv21[z * width + x].toInt() and 255
            v += nv21[offset].toInt() and 255
            u += nv21[offset + 1].toInt() and 255
        }
        val samples = (right - left) * (bottom - top)
        y = 298 * (y / samples - 16).coerceAtLeast(0) + 128
        v = v / samples - 128
        u = u / samples - 128
        rgb[row*w+col] = (255 shl 24) or (channel(y+409*v) shl 16) or
            (channel(y-100*u-208*v) shl 8) or channel(y+516*u)
    }
    return Triple(w,h,rgb)
}

internal data class LocalCallFrame(val image: Bitmap, val aspect: Float)

/** A detached camera texture supplies preview buffers to this process only. */
internal class PreCallCamera(private val displayRotation: Int, private val blur: Boolean, private val reduced: Boolean,
    private val frame: (LocalCallFrame) -> Unit, private val failed: () -> Unit) : AutoCloseable {
    private var camera: Camera? = null
    private var texture: SurfaceTexture? = null
    private val handler = Handler(Looper.getMainLooper())

    @SuppressLint("MissingPermission")
    fun start() {
        try {
            val info = Camera.CameraInfo()
            val id = (0 until Camera.getNumberOfCameras()).first {
                Camera.getCameraInfo(it, info)
                info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
            }
            val degrees = when (displayRotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val angle = (info.orientation + degrees) % 360
            val transform = Matrix().apply { postRotate(angle.toFloat()); postScale(-1f,1f) }
            val lens = Camera.open(id)
            camera = lens
            val settings = lens.parameters
            val (width,height) = callPreviewSize(settings.supportedPreviewSizes.map { it.width to it.height }, reduced)
            settings.setPreviewSize(width,height)
            settings.previewFormat = ImageFormat.NV21
            lens.parameters = settings
            val applied = lens.parameters
            check(applied.previewFormat == ImageFormat.NV21)
            val size = applied.previewSize
            val ratio = if (angle % 180 == 0) size.width.toFloat()/size.height else size.height.toFloat()/size.width
            texture = SurfaceTexture(false)
            lens.setPreviewTexture(texture)
            lens.setErrorCallback { _, who -> if (camera === who) fail() }
            val callback = object : Camera.PreviewCallback {
                override fun onPreviewFrame(data: ByteArray?, who: Camera?) {
                    try {
                        if (who !== camera || camera == null) return
                        val (w,h,pixels) = preCallPixels(checkNotNull(data),size.width,size.height,blur)
                        val image = try { Bitmap.createBitmap(pixels,w,h,Bitmap.Config.ARGB_8888) }
                            finally { pixels.fill(0) }
                        val result = Bitmap.createBitmap(image,0,0,w,h,transform,true)
                        if (result !== image) image.recycle()
                        frame(LocalCallFrame(result,ratio))
                        handler.postDelayed({
                            if (camera === lens) try { lens.setOneShotPreviewCallback(this) }
                            catch (_: Exception) { fail() }
                        }, 110L)
                    } catch (_: Exception) { fail() }
                    finally { data?.fill(0) }
                }
            }
            lens.setOneShotPreviewCallback(callback)
            lens.startPreview()
        } catch (_: Exception) { fail() }
    }

    private fun fail() { close(); failed() }
    override fun close() {
        handler.removeCallbacksAndMessages(null)
        val lens = camera
        camera = null
        runCatching { lens?.setOneShotPreviewCallback(null) }
        runCatching { lens?.stopPreview() }
        runCatching { lens?.release() }
        runCatching { texture?.release() }
        texture = null
    }
}
