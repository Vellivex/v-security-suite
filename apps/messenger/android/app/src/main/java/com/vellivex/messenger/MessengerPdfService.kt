package com.vellivex.messenger

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.annotation.RequiresApi
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val PAGE_EDGE = 1152
private const val PAGE_LIMIT = 64
private const val WORK_LIMIT_MS = 6_000L
private const val RENDER_PAGE = IBinder.FIRST_CALL_TRANSACTION
private const val INTERFACE = "com.vellivex.messenger.PrivatePage"
private val rendering = Mutex()

internal class PrivatePdfPage(val bitmap: Bitmap, val count: Int)

// Each binding gets a fresh isolated UID. No session, storage or network access.
// The only inputs are a copy of this document in an anonymous memory file and
// a pipe for one raster. No URL, embedded actions or document metadata cross back.
class MessengerPdfService : Service() {
    private val used = AtomicBoolean()
    private fun terminate() {
        if (Build.VERSION.SDK_INT >= 30 && Process.isIsolated()) Process.killProcess(Process.myPid())
    }

    override fun onBind(intent: Intent): IBinder? {
        // The service is declared on all supported versions. Reject older devices even on a direct bind.
        if (Build.VERSION.SDK_INT < 30 || !Process.isIsolated()) return null
        Handler(Looper.getMainLooper()).postDelayed({ terminate() }, WORK_LIMIT_MS)
        return object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != RENDER_PAGE) return super.onTransact(code, data, reply, flags)
                if (!used.compareAndSet(false, true)) return false
                try {
                    data.enforceInterface(INTERFACE)
                    val index = data.readInt()
                    val document = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                    val output = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                    DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(output)).use { stream ->
                        PdfRenderer(document).use { pdf ->
                            require(pdf.pageCount in 1..PAGE_LIMIT && index in 0 until pdf.pageCount)
                            pdf.openPage(index).use { page ->
                                val w = page.width
                                val h = page.height
                                require(w in 1..8192 && h in 1..8192 && maxOf(w,h) <= 8 * minOf(w,h))
                                val width = w * PAGE_EDGE / maxOf(w,h)
                                val height = h * PAGE_EDGE / maxOf(w,h)
                                val raster = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                try {
                                    raster.eraseColor(Color.WHITE)
                                    page.render(raster, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    val pixels = ByteBuffer.allocate(width * height * 4)
                                    raster.copyPixelsToBuffer(pixels)
                                    stream.writeInt(pdf.pageCount)
                                    stream.writeInt(width)
                                    stream.writeInt(height)
                                    stream.write(pixels.array())
                                } finally { raster.recycle() }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Invalid, protected or interrupted input closes the pipe without a complete page.
                } finally { terminate() }
                return true
            }
        }
    }

    override fun onUnbind(intent: Intent): Boolean {
        terminate()
        return false
    }
}

internal suspend fun privatePdfPage(context: Context, meta: MessengerAttachment, bytes: ByteArray, index: Int): PrivatePdfPage? {
    if (Build.VERSION.SDK_INT < 30 || !meta.isPrivatePdf() || meta.size != bytes.size.toLong() ||
        index !in 0 until PAGE_LIMIT || !bytes.hasPdfHeader()) return null
    return withContext(Dispatchers.IO) {
        rendering.withLock {
            try { renderIsolatedPage(context.applicationContext, bytes, index) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        }
    }
}

@RequiresApi(30)
private suspend fun renderIsolatedPage(context: Context, bytes: ByteArray, index: Int): PrivatePdfPage? {
    val endpoint = CompletableDeferred<IBinder?>()
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) { endpoint.complete(service) }
        override fun onServiceDisconnected(name: ComponentName) { endpoint.complete(null) }
        override fun onBindingDied(name: ComponentName) { endpoint.complete(null) }
        override fun onNullBinding(name: ComponentName) { endpoint.complete(null) }
    }
    val name = UUID.randomUUID().toString().replace("-", "")
    val bound = context.bindIsolatedService(Intent(context, MessengerPdfService::class.java),
        Context.BIND_AUTO_CREATE, name, context.mainExecutor, connection)
    try {
        if (!bound) return null
        val service = withTimeoutOrNull(4_000L) { endpoint.await() } ?: return null
        val pipe = ParcelFileDescriptor.createPipe()
        pipe[0].use { reader ->
            pipe[1].use { writer ->
                val fd = Os.memfd_create("page", OsConstants.MFD_CLOEXEC)
                try {
                    var offset = 0
                    while (offset < bytes.size) {
                        currentCoroutineContext().ensureActive()
                        offset += Os.write(fd, bytes, offset, bytes.size - offset).also { check(it > 0) }
                    }
                    Os.lseek(fd, 0, OsConstants.SEEK_SET)
                    ParcelFileDescriptor.dup(fd).use { input ->
                        val message = Parcel.obtain()
                        try {
                            message.writeInterfaceToken(INTERFACE)
                            message.writeInt(index)
                            input.writeToParcel(message, 0)
                            writer.writeToParcel(message, 0)
                            check(service.transact(RENDER_PAGE, message, null, IBinder.FLAG_ONEWAY))
                        } finally { message.recycle() }
                    }
                } finally { Os.close(fd) }
            }
            // Treat all bytes from the renderer as untrusted. Never deserialize
            // a Bitmap, object graph, file descriptor or compressed image from it.
            val until = SystemClock.elapsedRealtime() + WORK_LIMIT_MS
            val poll = StructPollfd().apply { fd = reader.fileDescriptor; events = OsConstants.POLLIN.toShort() }
            suspend fun read(size: Int): ByteBuffer {
                val result = ByteArray(size)
                var offset = 0
                while (offset < size) {
                    currentCoroutineContext().ensureActive()
                    check(SystemClock.elapsedRealtime() < until)
                    if (Os.poll(arrayOf(poll), 150) == 0) continue
                    offset += Os.read(reader.fileDescriptor, result, offset, size - offset).also { check(it > 0) }
                }
                return ByteBuffer.wrap(result)
            }
            val header = read(12)
            val count = header.int
            val width = header.int
            val height = header.int
            require(count in 1..PAGE_LIMIT && index in 0 until count)
            require(width in 1..PAGE_EDGE && height in 1..PAGE_EDGE)
            val pixels = read(width * height * 4)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try { bitmap.copyPixelsFromBuffer(pixels) } finally { pixels.array().fill(0) }
            return PrivatePdfPage(bitmap, count)
        }
    } finally {
        context.unbindService(connection)
    }
}
