package com.vellivex.messenger

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream

// Decode with the same orientation and pixel limits as the editor. A fresh
// surface omits metadata, flattens transparency and never touches external storage.
internal fun smallerChatPhoto(bytes: ByteArray): ByteArray? {
    require(bytes.size in 1..MAX_ATTACHMENT_BYTES)
    val image = editorBitmap(bytes)
    try {
        val factor = minOf(1f, 960f / maxOf(image.width, image.height))
        val width = (image.width * factor).toInt().coerceAtLeast(1)
        val height = (image.height * factor).toInt().coerceAtLeast(1)
        val surface = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(surface)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(image, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
            val stream = ByteArrayOutputStream()
            check(surface.compress(Bitmap.CompressFormat.JPEG, 72, stream))
            return if (stream.size() in 1 until bytes.size) stream.toByteArray() else null
        } finally { surface.recycle() }
    } finally { image.recycle() }
}
