// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.net.CookieHandler
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The only network operation in VGuard. The URL, request and headers never use scanner input. */
internal object VGuardUpdates {
    private const val DAY = 86_400_000L
    private const val TIMEOUT = 10_000

    fun due(last: Long?, now: Long): Boolean =
        last != null && last >= 0L && now > 0L && (last == 0L || now < last || now - last >= DAY)

    // One opt-in per sign-in, even if a later sign-in uses the same name. Regular sign-out clears it.
    private fun preference(app: Context, owner: String): AtomicFile {
        val session = requireNotNull(MessengerSessionStore(app, "default").read())
        return try {
            require(session.session.userId == owner)
            val directory = File(app.noBackupFilesDir, "messenger/default/" + session.storeId)
            require(directory.isDirectory)
            AtomicFile(File(directory, "vguard-update-opt-in-v1"))
        } finally {
            session.storeKey.fill(0)
        }
    }

    @Synchronized fun read(app: Context, owner: String): Long? = try {
        val state = preference(app, owner).openRead().use { input ->
            require(input.channel.size() in 1L..19L)
            input.readBytes().toString(Charsets.US_ASCII)
        }
        state.toLong().takeIf { it >= 0L && it.toString() == state }
    } catch (_: Exception) { null }

    @Synchronized fun set(app: Context, owner: String, last: Long?) {
        val file = preference(app, owner)
        if (last == null) {
            file.delete()
        } else {
            require(last >= 0)
            val out = file.startWrite()
            try {
                out.write(last.toString().toByteArray(Charsets.US_ASCII))
                out.fd.sync()
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        }
        check(read(app, owner) == last)
    }

    internal suspend fun <T> gated(
        access: suspend () -> Boolean,
        fetch: suspend () -> ByteArray,
        commit: suspend (ByteArray) -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        check(access())
        val response = fetch()
        currentCoroutineContext().ensureActive()
        check(access())
        val result = commit(response)
        currentCoroutineContext().ensureActive()
        check(access())
        return result
    }

    internal fun validResponse(status: Int, size: Long, encoding: String?) =
        status == 200 && (size == -1L || size in 1L..VGuardFeed.LIMIT.toLong()) &&
            (encoding == null || encoding.equals("identity", ignoreCase = true))

    /** Separate from scanning. No redirects, credentials, cookies, URL parameters, result uploads or disk cache. */
    suspend fun download(): ByteArray = withContext(Dispatchers.IO) {
        check(CookieHandler.getDefault() == null)
        val feed = URL(VGuardFeed.ENDPOINT).openConnection() as HttpsURLConnection
        feed.instanceFollowRedirects = false
        feed.allowUserInteraction = false
        feed.doOutput = false
        feed.useCaches = false
        feed.requestMethod = "GET"
        feed.connectTimeout = TIMEOUT
        feed.readTimeout = TIMEOUT
        feed.setRequestProperty("Accept-Encoding", "identity")
        feed.setRequestProperty("User-Agent", "VGuard-Reference/1")
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { Dispatchers.IO.dispatch(continuation.context, Runnable { feed.disconnect() }) }
            try {
                val start = System.nanoTime()
                fun active() {
                    continuation.context.ensureActive()
                    check(System.nanoTime() - start < 25_000_000_000L)
                }
                active()
                require(validResponse(feed.responseCode, feed.contentLengthLong, feed.contentEncoding))
                val data = feed.inputStream.use { VGuardFeed.read(it, ::active) }
                active()
                continuation.resume(data)
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resumeWithException(e)
            } finally {
                feed.disconnect()
            }
        }
    }
}
