// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val OFFICE_CHANNEL = "vellivex_life_private_reminders_v1"
private const val OFFICE_TAG = "vellivex.life.reminders"
private const val OFFICE_NOTICE = 715

internal fun officeNotificationsOn(context: Context, setup: Boolean = false): Boolean = runCatching {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (setup && manager.getNotificationChannel(OFFICE_CHANNEL) == null) {
        manager.createNotificationChannel(NotificationChannel(OFFICE_CHANNEL, "Private reminders",
            NotificationManager.IMPORTANCE_DEFAULT).apply { lockscreenVisibility = Notification.VISIBILITY_SECRET })
    }
    (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED) && manager.areNotificationsEnabled() &&
        (manager.getNotificationChannel(OFFICE_CHANNEL)?.importance ?: 0) > NotificationManager.IMPORTANCE_NONE
}.getOrDefault(false)

internal fun dismissOfficeNotifications(context: Context) {
    runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(OFFICE_TAG, OFFICE_NOTICE) }
}

internal fun retireOfficeAlerts(context: Context) {
    dismissOfficeNotifications(context)
    OfficePdfPicker.forget()
    runCatching { WorkManager.getInstance(context).cancelAllWorkByTag(OFFICE_TAG) }
}

// WorkManager receives a random job ID and a delay. No amount, text, account, document or record ID.
private fun enqueueOffice(context: Context, alarm: OfficeAlarm) {
    val delay = alarm.time - System.currentTimeMillis()
    check(delay > 0)
    val work = OneTimeWorkRequestBuilder<MessengerOfficeWorker>().setId(UUID.fromString(alarm.job))
        .setInitialDelay(delay, TimeUnit.MILLISECONDS).addTag(OFFICE_TAG).build()
    WorkManager.getInstance(context).enqueue(work).result.get(15, TimeUnit.SECONDS)
}

private fun cancelOffice(context: Context, alarm: OfficeAlarm) {
    runCatching { WorkManager.getInstance(context).cancelWorkById(UUID.fromString(alarm.job)) }
}

/**
 * Never ask the repository to open a session or sync contacts. These records are in the
 * existing authenticated, no-backup session directory. Serialise the short disk transaction
 * with clear() and verify the owner again after asynchronous picker/alarm operations.
 * Erasure has its own lock. Never take it inside the session directory lock.
 */
private class OfficeSession(
    private val app: Context,
    private val owner: String,
    private val store: String,
    private val live: () -> Boolean,
) {
    private val files = MessengerSessionStore(app, "default")
    private val erasure = MessengerErasure(app)
    private fun <T> record(block: () -> T): T {
        val revision = MessengerErasure.revision.value
        check(live() && erasure.permitsSessionAccess())
        val value = synchronized(automaticReceiptLock) {
            check(live() && MessengerErasure.revision.value == revision)
            val saved = checkNotNull(files.read())
            try {
                check(saved.recoveryConfirmed && saved.storeId == store && saved.session.userId == owner)
                block()
            } finally { saved.storeKey.fill(0) }
        }
        check(live() && erasure.permitsSessionAccess())
        return value
    }

    fun load() = record { files.loadOffice(store) }

    fun update(before: OfficeBook, after: OfficeBook, worker: Boolean = false) {
        val was = before.rows.mapNotNull { it.alarm }.toSet()
        val next = after.rows.mapNotNull { it.alarm }.toSet()
        val added = next - was
        require(added.size <= 1)
        val fresh = added.singleOrNull()
        if (fresh != null && !worker) check(officeNotificationsOn(app))
        try {
            if (fresh != null) enqueueOffice(app, fresh)
            record {
                check(files.loadOffice(store) == before)
                files.saveOffice(store, after)
            }
        } catch (failure: Exception) {
            if (fresh != null) cancelOffice(app, fresh)
            throw failure
        }
        if (!worker) (was - next).forEach { cancelOffice(app, it) }
    }
}

internal interface OfficeStorage {
    val store: String
    fun active(): Boolean
    suspend fun read(): OfficeBook
    suspend fun save(before: OfficeBook, after: OfficeBook)
    suspend fun requireCurrent(entry: OfficeEntry) {
        check(read().rows.contains(entry))
    }
}

internal class OfficeAccess(context: Context, private val inbox: InboxController, override val store: String) : OfficeStorage {
    private val app = context.applicationContext
    private val lock = MessengerAppLockStore(app)
    private val files = OfficeSession(app, inbox.owner, store) { active() }
    override fun active() = inbox.repository.historyStoreId(inbox.owner) == store

    override suspend fun read(): OfficeBook = withContext(Dispatchers.IO) {
        check(!lock.quietUntilPin)
        files.load()
    }

    override suspend fun save(before: OfficeBook, after: OfficeBook) = withContext(Dispatchers.IO) {
        check(!lock.quietUntilPin)
        currentCoroutineContext().ensureActive()
        files.update(before, after)
    }
}

internal suspend fun messengerOfficeCounts(context: Context, inbox: InboxController): OfficeCounts? {
    val store = inbox.repository.historyStoreId(inbox.owner) ?: return null
    return try { OfficeAccess(context, inbox, store).read().counts(System.currentTimeMillis()) }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }
}

private fun postOffice(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    if (!officeNotificationsOn(context)) return
    val activity = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
    val open = PendingIntent.getActivity(context, OFFICE_NOTICE, activity,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val notice = Notification.Builder(context, OFFICE_CHANNEL)
        .setSmallIcon(R.drawable.ic_messenger_notification)
        .setContentTitle("Vellivex reminder")
        .setContentText("Open Vellivex Life to check what’s due.")
        .setContentIntent(open)
        .setVisibility(Notification.VISIBILITY_SECRET)
        .setAutoCancel(true)
        .setTimeoutAfter(TimeUnit.HOURS.toMillis(24))
        .build()
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    manager.notify(OFFICE_TAG, OFFICE_NOTICE, notice)
}

class MessengerOfficeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try { deliver() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { if (runAttemptCount < 4) Result.retry() else Result.failure() }
    }

    private fun deliver(): Result {
        val app = applicationContext
        val lock = MessengerAppLockStore(app)
        val erasure = MessengerErasure(app)
        if (!erasure.permitsSessionAccess()) return Result.success()
        val files = MessengerSessionStore(app, "default")
        val saved = synchronized(automaticReceiptLock) { files.read() } ?: return Result.success()
        saved.storeKey.fill(0)
        if (!saved.recoveryConfirmed) return Result.success()
        val access = OfficeSession(app, saved.session.userId, saved.storeId) { !isStopped }
        val before = access.load()
        val row = before.rows.singleOrNull { it.alarm?.job == id.toString() } ?: return Result.success()
        val alarm = checkNotNull(row.alarm)
        val now = System.currentTimeMillis()
        if (now < alarm.time) return Result.retry()
        val next = officeNext(row.anchor, row.cycle, now, row.zone)?.let { OfficeAlarm(it) }
        val updated = row.copy(alarm = next)
        access.update(before, before.change(row, updated), worker = true)
        // Lockdown skips the notice but keeps the next private recurrence.
        if (!lock.quietUntilPin && !isStopped && erasure.permitsSessionAccess() && access.load().rows.contains(updated)) {
            postOffice(app)
            if (lock.quietUntilPin || isStopped || !erasure.permitsSessionAccess() ||
                runCatching { !access.load().rows.contains(updated) }.getOrDefault(true)) dismissOfficeNotifications(app)
        }
        return Result.success()
    }
}
