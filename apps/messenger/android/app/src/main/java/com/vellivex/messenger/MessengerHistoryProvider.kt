package com.vellivex.messenger

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val HISTORY_MIME = "application/octet-stream"
private const val HISTORY_NAME = "Vellivex-Chat-Backup.vxh"

/** The URI is a random handle, never a file path. Only the exact, verified
 * encrypted staging file can be opened. Restarting the process loses access. */
internal class HistoryPhoneFile private constructor(
    private val repository: MatrixRepository, private val owner: String,
    private val access: HistoryPhoneAccess, private val file: File,
) {
    val uri: Uri = Uri.Builder().scheme("content").authority(BuildConfig.APPLICATION_ID + ".history-transfer")
        .appendPath(UUID.randomUUID().toString()).appendPath(HISTORY_NAME).build()
    val size = file.length()
    private var context: Context? = null
    private var stopped = false
    private var cleanup: Job? = null

    private fun available() = access.current(repository.state.value, repository.historyStoreId(owner),
        repository.safetyPolicy(owner), MessengerErasure.revision.value, SystemClock.elapsedRealtime()) &&
        Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && size > 0L && file.length() == size

    fun forAccount(repository: MatrixRepository, owner: String) = this.repository === repository && this.owner == owner

    fun shareIntent(context: Context): Intent {
        val previous = synchronized(lock) {
            check(!stopped && this.context == null && available())
            this.context = context.applicationContext
            offered.value.also { offered.value = this }
        }
        previous?.stop()
        return Intent(Intent.ACTION_SEND).setType(HISTORY_MIME).apply {
            clipData = ClipData.newRawUri(HISTORY_NAME, uri)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun stop() {
        val app = synchronized(lock) {
            if (stopped) return
            stopped = true
            if (offered.value === this) offered.value = null
            context.also { context = null }
        }
        cleanup?.cancel()
        // Stop serving the URI even when another app still has an Android grant.
        runCatching { app?.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        runCatching { file.delete() }
    }

    companion object {
        private val lock = Any()
        private val timer = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val offered = MutableStateFlow<HistoryPhoneFile?>(null)
        val active = offered.asStateFlow()

        fun verified(repository: MatrixRepository, stage: File, index: HistoryIndex, active: () -> Unit): HistoryPhoneFile {
            active()
            val owner = index.owner
            val access = HistoryPhoneAccess.verified(index, repository.state.value,
                checkNotNull(repository.safetyPolicy(owner)), MessengerErasure.revision.value, SystemClock.elapsedRealtime(), active)
            val directory = checkNotNull(stage.parentFile)
            check(directory.name == index.storeId && repository.historyStoreId(owner) == index.storeId)
            // Keep the bytes which passed full authenticated readback. Never give
            // another app access to a mutable document-provider URI or the archive.
            val copy = File.createTempFile("history-check-", ".partial", directory)
            try {
                Files.move(stage.toPath(), copy.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                check(copy.setReadOnly())
                active()
                val grant = HistoryPhoneFile(repository, owner, access, copy)
                check(grant.available())
                // The provider also checks elapsedRealtime on every open, even if
                // Android delayed this cleanup during sleep. Startup clears leftovers.
                grant.cleanup = timer.launch { delay(HISTORY_GRANT_LIFETIME); grant.stop() }
                return grant
            } catch (failure: Throwable) {
                copy.delete()
                throw failure
            }
        }

        fun size(uri: Uri): Long? = synchronized(lock) {
            offered.value?.takeIf { it.uri == uri && it.available() }?.size
        }

        fun open(uri: Uri, mode: String): ParcelFileDescriptor = synchronized(lock) {
            val grant = offered.value
            if (mode != "r" || grant == null || grant.uri != uri || !grant.available()) throw FileNotFoundException()
            try { ParcelFileDescriptor.open(grant.file, ParcelFileDescriptor.MODE_READ_ONLY) }
            catch (_: FileNotFoundException) { throw FileNotFoundException() }
        }
    }
}

class MessengerHistoryProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = if (HistoryPhoneFile.size(uri) != null) HISTORY_MIME else null
    override fun openFile(uri: Uri, mode: String) = HistoryPhoneFile.open(uri, mode)

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val size = HistoryPhoneFile.size(uri) ?: return null
        val columns = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
            ?.toTypedArray() ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        if (columns.isEmpty()) return null
        return MatrixCursor(columns, 1).apply {
            val row = newRow()
            for (column in columns) row.add(if (column == OpenableColumns.DISPLAY_NAME) HISTORY_NAME else size)
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
