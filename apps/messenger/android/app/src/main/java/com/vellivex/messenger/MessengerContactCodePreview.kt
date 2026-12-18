package com.vellivex.messenger

import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The camera's NV21 buffer starts with a tightly packed luminance plane. Read it
// directly so automatic scanning never captures a JPEG or creates a media draft.
internal suspend fun decodeContactPreview(frame: ByteArray, width: Int, height: Int): String? {
    try {
        if (width !in 64..1920 || height !in 64..1920 || frame.size < width * height) return null
        return withContext(Dispatchers.Default) {
            val light = PlanarYUVLuminanceSource(frame, width, height, 0, 0, width, height, false)
            try {
                QRCodeReader().decode(BinaryBitmap(HybridBinarizer(light))).text?.takeIf {
                    MessengerContactCode.isContactQr(it)
                }
            } catch (_: ReaderException) { null }
            catch (_: RuntimeException) { null } // A malformed image must not terminate the camera session.
        }
    } finally {
        // Also runs if the preview is closed between capture and dispatch.
        frame.fill(0)
    }
}
