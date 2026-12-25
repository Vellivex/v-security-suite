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

private const val DAY_CHANNEL = "vx_personal_reminders_v1"
private const val DAY_NOTIFICATION = 714

internal fun dismissDayNotifications(context: Context) {
    runCatching {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.activeNotifications.filter { it.id == DAY_NOTIFICATION && it.notification.channelId == DAY_CHANNEL }
            .forEach { manager.cancel(it.tag, it.id) }
    }
}

internal fun dayAlertsEnabled(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (manager.getNotificationChannel(DAY_CHANNEL) == null)
        manager.createNotificationChannel(NotificationChannel(DAY_CHANNEL, "My Day reminders", NotificationManager.IMPORTANCE_DEFAULT)
            .apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
    return (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED) && manager.areNotificationsEnabled() &&
        (manager.getNotificationChannel(DAY_CHANNEL)?.importance ?: 0) > NotificationManager.IMPORTANCE_NONE
}

// The job receives only a fresh random ID. It can neither send chat content
// nor fetch contacts. A new session, edited time or deleted entry invalidates it.
internal fun queueDayAlarm(context: Context, item: DayItem) {
    val id = UUID.fromString(requireNotNull(item.alarm))
    val delay = item.time - System.currentTimeMillis()
    check(delay > 0 && dayAlertsEnabled(context))
    val task = OneTimeWorkRequestBuilder<MessengerDayWorker>().setId(id)
        .setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
    WorkManager.getInstance(context).enqueue(task).result.get(15, TimeUnit.SECONDS)
}

internal fun retireDayAlarm(context: Context, job: String) {
    runCatching { WorkManager.getInstance(context).cancelWorkById(UUID.fromString(job)) }
    runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(job, DAY_NOTIFICATION) }
}

internal fun showDayNotification(context: Context, id: UUID): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    val app = context.applicationContext as? MessengerApplication ?: return false
    fun suppressed() = app.emergency.lock.quietUntilPin || app.emergency.phase().blocksMessenger
    // A silenced occurrence has been handled. Future occurrences can still be scheduled.
    if (suppressed()) return true
    if (!dayAlertsEnabled(context)) return false
    val launch = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val open = PendingIntent.getActivity(context, 714, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val notification = Notification.Builder(context, DAY_CHANNEL)
        .setSmallIcon(R.drawable.ic_messenger_notification)
        .setContentTitle("Vellivex reminder")
        .setContentText("Open My Day to see what’s due.")
        .setVisibility(Notification.VISIBILITY_SECRET)
        .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true)
        .setTimeoutAfter(TimeUnit.DAYS.toMillis(1)).build()
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
    if (!suppressed()) manager.notify(id.toString(), DAY_NOTIFICATION, notification)
    if (suppressed()) manager.cancel(id.toString(), DAY_NOTIFICATION)
    return true
}

class MessengerDayWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        val repository = (applicationContext as MessengerApplication).repository
        if (repository.deliverDayAlarm(id)) Result.success() else Result.retry()
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { if (runAttemptCount < 4) Result.retry() else Result.failure() }
}
