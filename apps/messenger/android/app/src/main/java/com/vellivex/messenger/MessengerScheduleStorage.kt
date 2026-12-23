package com.vellivex.messenger

import android.content.Context
import android.util.AtomicFile
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** All reads and writes run under MatrixRepository.gate. The session directory and key are
 * retired together on sign-out and during local emergency erasure. */
internal class ScheduledStorage(context: Context, namespace: String, storeId: String) {
    companion object {
        // Wake a visible chat without disclosing the account, destination or text.
        private val changes = MutableStateFlow(0L)
        val revisions = changes.asStateFlow()
    }

    // The fresh chat boundary applies to background workers as well as the inbox.
    // Use a separate file and authenticated domain. Old work IDs have no new entry.
    private val file = AtomicFile(File(context.noBackupFilesDir, "messenger/$namespace/$storeId/scheduled45.gcm"))
    private val alias = "com.vellivex.messenger.session.$namespace"
    private val contextTag = "$alias/scheduled/v2/$storeId".encodeToByteArray()
    private fun sessionKey(): SecretKey = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        .getKey(alias, null) as SecretKey

    fun read(): List<ScheduledText> {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyList()
        val box = file.readFully()
        require(box.size in 30..2_000_000)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, sessionKey(), GCMParameterSpec(128, box.copyOfRange(0, 12)))
        cipher.updateAAD(contextTag)
        val clear = cipher.doFinal(box, 12, box.size - 12)
        return try { unpackScheduled(clear) } finally { clear.fill(0) }
    }

    fun write(items: List<ScheduledText>) {
        // Encrypt the empty list too. A failed deletion must not resurrect a cancelled send.
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sessionKey())
        check(cipher.iv.size == 12)
        cipher.updateAAD(contextTag)
        val clear = packScheduled(items)
        val box = try { cipher.iv + cipher.doFinal(clear) } finally { clear.fill(0) }
        check(box.size <= 2_000_000)
        val stream = file.startWrite()
        try {
            stream.write(box)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        // AtomicFile on older Android versions can silently fail to rename a file.
        check(file.readFully().contentEquals(box))
        changes.update { it + 1L }
    }
}

internal fun enqueueText(context: Context, entry: ScheduledText) {
    val request = OneTimeWorkRequestBuilder<MessengerScheduledWorker>()
        .setId(entry.id)
        .setInitialDelay((entry.whenMillis - System.currentTimeMillis()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
    WorkManager.getInstance(context).enqueue(request).result.get(15, TimeUnit.SECONDS)
}

/** The job ID is random. No plaintext, destination or account identifier enters WorkManager. */
class MessengerScheduledWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val repository = (applicationContext as MessengerApplication).repository
            if (repository.deliverScheduled(id)) Result.success() else Result.retry()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Result.retry() }
    }
}
