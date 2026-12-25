package com.vellivex.messenger

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Unique WorkManager jobs contain no account identifier, deletion credential, or session token. */
internal object MessengerErasureWork {
    fun enqueueClosureCheck(context: Context, replace: Boolean) {
        val request = OneTimeWorkRequestBuilder<MessengerVoluntaryClosureWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork("messenger-voluntary-closure-check", policy, request)
            .result.get(15, TimeUnit.SECONDS)
    }

    fun enqueue(context: Context, phase: ErasurePhase, replace: Boolean) {
        val remote = phase == ErasurePhase.PendingServer
        val request = if (remote) {
            OneTimeWorkRequestBuilder<MessengerAccountEraseWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        } else {
            OneTimeWorkRequestBuilder<MessengerLocalEraseWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS).build()
        }
        val name = if (remote) "messenger-account-erasure" else "messenger-local-erasure"
        val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        // The Operation completes when WorkManager stores the request, independently of the
        // worker and the application coordinator mutex. Callers run on IO.
        WorkManager.getInstance(context).enqueueUniqueWork(name, policy, request).result.get(15, TimeUnit.SECONDS)
    }
}

/** Reconcile an already submitted request. This worker stores and sends no email code. */
class MessengerVoluntaryClosureWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val journal = MessengerErasure(applicationContext)
        try {
            val done = journal.checkSubmittedClosure(runAttemptCount)
            journal.resumePending()
            if (done) Result.success() else Result.retry()
        } catch (e: CancellationException) { throw e }
        catch (error: ErasureHttpFailure) {
            if (error.status in setOf(408, 425, 429) || error.status in 500..599) Result.retry() else Result.failure()
        } catch (_: java.io.IOException) { Result.retry() }
        catch (_: Exception) { Result.retry() }
    }
}

class MessengerAccountEraseWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            if (MessengerErasure(applicationContext).submitPending()) Result.success() else Result.retry()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (MessengerErasure(applicationContext).phase() == ErasurePhase.PendingServer) Result.retry() else Result.failure() }
    }
}

class MessengerLocalEraseWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val application = applicationContext as MessengerApplication
            val journal = MessengerErasure(application)
            when (journal.phase()) {
                ErasurePhase.LocalPurgeRequired -> if (application.finishEmergencyLocalPurge()) Result.success() else Result.retry()
                ErasurePhase.PendingServer -> { journal.resumePending(); Result.success() }
                else -> Result.success()
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Result.retry() }
    }
}
