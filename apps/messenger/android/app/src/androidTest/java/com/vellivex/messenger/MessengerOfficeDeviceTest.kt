// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

/** Uses synthetic records and throwaway private directories only. No real inbox or storage provider. */
@RunWith(AndroidJUnit4::class)
class MessengerOfficeDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val note = "Private synthetic customer data 5a4f5e"

    @Test fun accountScopedEncryptedRecordsRejectSubstitutionAndCannotBeRecreatedAfterClear() {
        val namespace = "office-" + UUID.randomUUID()
        val storage = MessengerSessionStore(app, namespace)
        fun session(name: String) = storage.newSession(Session(accessToken = "synthetic", refreshToken = null,
            userId = "@" + name + ":example.invalid", deviceId = "EXAMPLE", homeserverUrl = "https://example.invalid",
            oauthData = null, slidingSyncVersion = SlidingSyncVersion.NATIVE))
        val first = session("first")
        val second = session("second")
        val book = OfficeBook(listOf(OfficeEntry(OfficeKind.Customer, "Synthetic customer", note = note)))
        try {
            storage.write(first)
            val a = storage.sdkDirectory(first)
            val b = storage.sdkDirectory(second)
            storage.saveOffice(first.storeId, book)
            assertEquals(book, MessengerSessionStore(app, namespace).loadOffice(first.storeId))
            assertEquals(OfficeBook(), storage.loadOffice(second.storeId))
            val record = File(a, "office-v1.gcm")
            val encrypted = record.readBytes()
            assertFalse(encrypted.decodeToString().contains(note))
            File(b, record.name).writeBytes(encrypted)
            assertTrue(runCatching { storage.loadOffice(second.storeId) }.isFailure)
            assertEquals(book, storage.loadOffice(first.storeId))
            storage.clear()
            assertFalse(a.exists() || b.exists())
            assertTrue(runCatching { storage.saveOffice(first.storeId, book) }.isFailure)
            assertFalse(a.exists())
        } finally {
            first.storeKey.fill(0)
            second.storeKey.fill(0)
            storage.clear()
        }
    }

    @Test fun longMultilingualDocumentsRenderAsReadableMultiPageA4Files() {
        val invoice = OfficeEntry(OfficeKind.Invoice, "Example installation", issuer = "Example team\nLondon",
            customer = "Example client\nCity", serial = 19, issued = 1_800_000_000_000, at = 1_802_000_000_000,
            lines = List(12) { OfficeLine("Item " + it + " • Déplacement " + "工".repeat(55), 3, 321) },
            message = List(85) { "Note " + it }.joinToString("\n"), note = note)
        val file = File.createTempFile("office-test-", ".pdf", app.cacheDir)
        try {
            val bytes = officePdf(invoice)
            assertTrue(bytes.decodeToString(0, 5) == "%PDF-")
            assertFalse(bytes.decodeToString().contains(note))
            file.writeBytes(bytes)
            val pdf = PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
            try {
                assertTrue(pdf.pageCount in 2..40)
                repeat(pdf.pageCount) { index ->
                    val page = pdf.openPage(index)
                    try {
                        assertEquals(595, page.width)
                        assertEquals(842, page.height)
                        val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.eraseColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            // Ignore the fixed header/footer. Require visible body text on every page.
                            val pixels = IntArray(519 * 700)
                            bitmap.getPixels(pixels, 0, 519, 38, 76, 519, 700)
                            assertTrue(pixels.any { Color.red(it) < 170 })
                        } finally { bitmap.recycle() }
                    } finally { page.close() }
                }
            } finally { pdf.close() }
            assertTrue(runCatching { officePdf(OfficeEntry(OfficeKind.Customer, "Private")) }.isFailure)
        } finally { file.delete() }
    }
}
