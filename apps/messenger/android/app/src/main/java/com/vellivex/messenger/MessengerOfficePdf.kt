// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Android can lock Messenger while showing the picker. Retain opaque references for five
 * minutes, never customer or invoice data. A fresh confirmation in the unlocked app is
 * required, including after returning from the picker. No persistent URI grants. */
internal class OfficePdfTarget(
    val store: String, val row: String, val uri: Uri, val epoch: Long, val expires: Long,
)

internal object OfficePdfPicker {
    private val revision = AtomicLong(0L)
    private val result = MutableStateFlow<OfficePdfTarget?>(null)
    val selected = result.asStateFlow()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var picker: ActivityResultLauncher<String>? = null

    fun forget() {
        val epoch = revision.incrementAndGet()
        result.value = null
        fun remove() {
            if (revision.get() == epoch) {
                picker?.unregister()
                picker = null
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) remove() else main.post { remove() }
    }

    fun valid(target: OfficePdfTarget) = selected.value === target && target.epoch == revision.get() &&
        SystemClock.elapsedRealtime() < target.expires

    fun choose(activity: ComponentActivity, store: String, row: OfficeEntry) {
        check(row.kind.document)
        forget()
        val epoch = revision.incrementAndGet()
        val expires = SystemClock.elapsedRealtime() + 300_000L
        val rowId = row.id
        val name = if (row.kind == OfficeKind.Invoice) "Invoice.pdf" else "Quote.pdf"
        main.postDelayed({ if (revision.get() == epoch) forget() }, 300_000L)
        val launcher = activity.activityResultRegistry.register("life.pdf." + UUID.randomUUID(),
            ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
            if (revision.get() == epoch) {
                picker?.unregister()
                picker = null
                if (uri != null && uri.scheme == "content" && SystemClock.elapsedRealtime() < expires) {
                    result.value = OfficePdfTarget(store, rowId, uri, epoch, expires)
                }
            }
        }
        picker = launcher
        try { launcher.launch(name) }
        catch (failure: RuntimeException) { forget(); throw failure }
    }
}

internal suspend fun exportOfficePdf(context: Context, access: OfficeStorage, target: OfficePdfTarget, row: OfficeEntry) =
    withContext(Dispatchers.IO) {
        check(target.store == access.store && target.row == row.id && row.kind.document)
        check(OfficePdfPicker.valid(target) && target.uri.scheme == "content" && DocumentsContract.isDocumentUri(context, target.uri))
        access.requireCurrent(row)
        val bytes = officePdf(row)
        try {
            currentCoroutineContext().ensureActive()
            check(access.active() && OfficePdfPicker.valid(target))
            // A slow provider must not hold a session lock. Recheck after opening it.
            checkNotNull(context.contentResolver.openOutputStream(target.uri, "wt")).use { output ->
                access.requireCurrent(row)
                currentCoroutineContext().ensureActive()
                check(OfficePdfPicker.valid(target))
                output.write(bytes)
                output.flush()
            }
        } finally { bytes.fill(0) }
    }

/** A4, in points. Text flows across pages including long unbroken descriptions. The
 * renderer takes only the explicitly shareable parts of one saved document. */
internal fun officePdf(row: OfficeEntry, zone: ZoneId = row.zone): ByteArray {
    require(row.kind.document)
    val ink = Color.rgb(18, 37, 53)
    val accent = Color.rgb(0, 94, 120)
    val secondary = Color.rgb(65, 89, 106)
    val rule = Paint().apply { color = Color.rgb(202, 218, 228); strokeWidth = 1f }
    fun font(pt: Int, tone: Int, bold: Boolean) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tone
        textSize = pt.toFloat()
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }
    val pdf = PdfDocument()
    return try {
        var number = 0
        fun page(): PdfDocument.Page {
            check(number < 40)
            val sheet = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, ++number).create())
            with(sheet.canvas) {
                drawRect(38f, 30f, 75f, 34f, font(10, accent, true))
                drawText(row.kind.label.uppercase(Locale.UK) + "     " + row.reference, 38f, 57f, font(12, accent, true))
                drawLine(38f, 796f, 557f, 796f, rule)
                drawText(row.reference + "     /     " + number, 38f, 814f, font(9, secondary, false))
            }
            return sheet
        }
        var sheet = page()
        var y = 78
        fun advance() {
            pdf.finishPage(sheet)
            sheet = page()
            y = 78
        }
        fun paragraph(text: String, size: Int = 12, tone: Int = ink, bold: Boolean = false, gap: Int = 7) {
            val style = font(size, tone, bold)
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, style, 519)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(true).build()
            if (layout.height <= 690 && y + layout.height > 779) advance()
            var first = 0
            while (first < layout.lineCount) {
                val top = layout.getLineTop(first)
                if (layout.getLineBottom(first) - top > 779 - y) advance()
                var end = first
                while (end + 1 < layout.lineCount && layout.getLineBottom(end + 1) - top <= 779 - y) end++
                val height = layout.getLineBottom(end) - top
                with(sheet.canvas) {
                    save()
                    clipRect(38, y, 557, y + height)
                    translate(38f, (y - top).toFloat())
                    layout.draw(this)
                    restore()
                }
                y += height
                first = end + 1
            }
            y += gap
        }
        fun separator() {
            if (y + 12 > 779) advance()
            sheet.canvas.drawLine(38f, y.toFloat(), 557f, y.toFloat(), rule)
            y += 12
        }
        try {
            paragraph(row.title, 23, ink, true, 10)
            paragraph("Issued " + officeDate(row.issued, zone = zone) +
                (if (row.kind == OfficeKind.Invoice) "      Due " else "      Valid until ") +
                officeDate(row.at, zone = zone), 11, secondary, false, 16)
            paragraph("FROM", 10, accent, true, 2)
            paragraph(row.issuer, gap = 12)
            paragraph("FOR", 10, accent, true, 2)
            paragraph(row.customer, gap = 14)
            separator()
            for (line in row.lines) {
                if (y + 76 > 779) advance()
                paragraph(line.label, 12, ink, true, 3)
                paragraph(line.count.toString() + " × " + officePounds(line.unit) + "     ·     " +
                    officePounds(line.total), 11, secondary, false, 12)
            }
            if (y + 55 > 779) advance()
            separator()
            paragraph("Total (GBP)    " + officePounds(row.total), 18, accent, true, 18)
            if (row.message.isNotEmpty()) paragraph(row.message, 11)
        } finally { pdf.finishPage(sheet) }
        ByteArrayOutputStream().use { bytes ->
            pdf.writeTo(bytes)
            bytes.toByteArray()
        }
    } finally { pdf.close() }
}
