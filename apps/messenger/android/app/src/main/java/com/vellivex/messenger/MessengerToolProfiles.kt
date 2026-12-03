package com.vellivex.messenger

import android.content.Context
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.UUID

private const val PREFIX = "vellivexTools-"

internal fun supportsHardenedWebProfiles(): Boolean = try {
    WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
} catch (_: RuntimeException) { false }

/** The active generation is destroyed alongside the Matrix session. The retry journal survives it. */
internal class HardenedProfileJournal(root: File) {
    private val active = File(root, "messenger/default/hardened-web-profile")
    private val used = File(root, "hardened-web-generation")
    private val retired = File(root, "hardened-web-retired")
    val pending: Boolean get() = retired.exists() || used.exists() && !active.exists()

    fun generation(deleteProfiles: () -> Boolean): String {
        if (pending) check(finish(deleteProfiles))
        if (active.exists()) return UUID.fromString(active.readText()).toString()
        val next = UUID.randomUUID().toString()
        if (!active.parentFile!!.isDirectory) check(active.parentFile!!.mkdirs())
        if (!used.exists()) check(used.createNewFile())
        android.util.AtomicFile(active).apply {
            val stream = startWrite()
            try { stream.write(next.toByteArray(Charsets.US_ASCII)); finishWrite(stream) }
            catch (e: Exception) { failWrite(stream); throw e }
        }
        return next
    }

    /** Once journalled, no new WebView can attach until the old profile has been deleted. */
    fun retire(): Boolean {
        if (!active.exists() && !used.exists() && !retired.exists()) return true
        if (!retired.exists() && !retired.createNewFile()) return false
        active.delete()
        return retired.isFile
    }

    fun finish(deleteProfiles: () -> Boolean): Boolean {
        if (!pending) return true
        if (!deleteProfiles()) return false
        if (active.exists() && !active.delete()) return false
        if (used.exists() && !used.delete()) return false
        return !retired.exists() || retired.delete()
    }
}

private fun deleteToolProfiles(): Boolean = try {
    val profiles = ProfileStore.getInstance()
    for (name in profiles.allProfileNames.filter { it.startsWith(PREFIX) }) profiles.deleteProfile(name)
    profiles.allProfileNames.none { it.startsWith(PREFIX) }
} catch (_: Exception) { false }

internal fun attachHardenedWebProfile(view: WebView, userId: String) {
    check(supportsHardenedWebProfiles())
    val generation = HardenedProfileJournal(view.context.noBackupFilesDir).generation(::deleteToolProfiles)
    val owner = MessageDigest.getInstance("SHA-256").digest(userId.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    WebViewCompat.setProfile(view, "$PREFIX$generation-$owner")
}

internal fun scheduleRetiredHardenedCleanup(context: Context) {
    if (HardenedProfileJournal(context.noBackupFilesDir).pending) try {
        WorkManager.getInstance(context).enqueueUniqueWork("messenger-retired-tool-data", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<MessengerRetiredToolsWorker>().build())
    } catch (_: Exception) { /* App restart and the next tool opening also retry the durable journal. */ }
}

internal suspend fun clearHardenedWebProfiles(context: Context): Boolean = withContext(Dispatchers.Main.immediate) {
    val journal = HardenedProfileJournal(context.noBackupFilesDir)
    try {
        if (!journal.retire()) return@withContext false
        if (!journal.finish(::deleteToolProfiles)) scheduleRetiredHardenedCleanup(context)
        true // Either physically cleared, or durably inaccessible with a deletion retry pending.
    } catch (_: Exception) { false }
}

class MessengerRetiredToolsWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.Main.immediate) {
        try {
            if (HardenedProfileJournal(applicationContext.noBackupFilesDir).finish(::deleteToolProfiles)) Result.success()
            else Result.retry()
        } catch (_: Exception) { Result.retry() }
    }
}
