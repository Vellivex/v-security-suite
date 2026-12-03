package com.vellivex.messenger

import android.content.Context
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.WeakHashMap
import kotlin.coroutines.resume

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

private val retirementLock = Mutex()
private var clearingProfiles = false // Accessed only on the main thread.
private val toolPages = WeakHashMap<HardenedToolPage, Boolean>()

internal fun registerHardenedPage(page: HardenedToolPage) { toolPages[page] = true }
internal fun unregisterHardenedPage(page: HardenedToolPage) { toolPages.remove(page) }

// Chromium can retain a loaded profile object until process exit. Persist its opaque name so
// cold-start cleanup removes that profile without touching profiles from a later login.
private fun oldProfileDirectory(context: Context) = File(context.noBackupFilesDir, "hardened-web-shells")
private val profileName = Regex("vellivexTools-[a-f0-9-]{36}-[a-f0-9]{64}")

private fun deleteProfile(store: ProfileStore, name: String): Boolean = try {
    if (name in store.allProfileNames) store.deleteProfile(name)
    name !in store.allProfileNames
} catch (_: IllegalStateException) { false }

private fun removeRetiredShells(context: Context): Boolean {
    val directory = oldProfileDirectory(context)
    if (!directory.exists()) return true
    val items = directory.listFiles() ?: return false
    val store = ProfileStore.getInstance()
    for (item in items) {
        if (profileName.matches(item.name) && deleteProfile(store, item.name)) item.delete()
    }
    return directory.listFiles()?.isEmpty() == true
}

private fun deleteToolProfiles(): Boolean = try {
    val store = ProfileStore.getInstance()
    store.allProfileNames.filter { profileName.matches(it) }.all { deleteProfile(store, it) }
} catch (_: Exception) { false }

private suspend fun clearLoadedProfile(store: ProfileStore, name: String): Boolean {
    val profile = store.getProfile(name) ?: return true
    // Clear the authentication cookie even on older providers that need a process restart
    // before they can delete the remaining site data.
    withTimeoutOrNull(5_000) {
        suspendCancellableCoroutine<Unit> { done ->
            profile.cookieManager.removeAllCookies { if (done.isActive) done.resume(Unit) }
        }
    } ?: return false
    profile.cookieManager.flush()
    profile.geolocationPermissions.clearAll()
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
        profile.webStorage.deleteAllData()
        return false
    }
    return withTimeoutOrNull(8_000) {
        suspendCancellableCoroutine<Boolean> { done ->
            WebStorageCompat.deleteBrowsingData(profile.webStorage) {
                if (done.isActive) done.resume(true)
            }
        }
    } == true
}

private suspend fun wipeRetiredProfiles(context: Context): Boolean {
    val store = ProfileStore.getInstance()
    val directory = oldProfileDirectory(context)
    var cleared = true
    val names = store.allProfileNames.filter { profileName.matches(it) }
    for (name in names) {
        if (deleteProfile(store, name)) continue
        if (!directory.isDirectory && !directory.mkdirs()) return false
        val shell = File(directory, name)
        if (!shell.isFile && !shell.createNewFile()) return false
        if (!clearLoadedProfile(store, name)) cleared = false
    }
    return cleared
}

internal fun attachHardenedWebProfile(view: WebView, userId: String) {
    check(!clearingProfiles && supportsHardenedWebProfiles())
    removeRetiredShells(view.context)
    val generation = HardenedProfileJournal(view.context.noBackupFilesDir).generation(::deleteToolProfiles)
    val owner = MessageDigest.getInstance("SHA-256").digest(userId.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    WebViewCompat.setProfile(view, "$PREFIX$generation-$owner")
}

internal fun scheduleRetiredHardenedCleanup(context: Context) {
    val persisted = oldProfileDirectory(context).list()?.isNotEmpty() == true
    if (HardenedProfileJournal(context.noBackupFilesDir).pending || persisted) try {
        WorkManager.getInstance(context).enqueueUniqueWork("messenger-retired-tool-data", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<MessengerRetiredToolsWorker>().build())
    } catch (_: Exception) { /* App restart and the next tool opening also retry the durable journal. */ }
}

private suspend fun finishRetirement(journal: HardenedProfileJournal, context: Context): Boolean {
    if (!journal.pending) return true
    val wiped = wipeRetiredProfiles(context)
    return journal.finish { wiped }
}

internal suspend fun clearHardenedWebProfiles(context: Context): Boolean = withContext(Dispatchers.Main.immediate) {
    retirementLock.withLock {
        val journal = HardenedProfileJournal(context.noBackupFilesDir)
        try {
            clearingProfiles = true
            if (!journal.retire()) return@withLock false
            toolPages.keys.toList().forEach { it.close() }
            if (journal.pending) finishRetirement(journal, context)
            scheduleRetiredHardenedCleanup(context)
            true // The old generation was retired. Unsupported providers retry complete erasure.
        } catch (_: Exception) {
            scheduleRetiredHardenedCleanup(context)
            false
        } finally { clearingProfiles = false }
    }
}

internal suspend fun finishRetiredHardenedCleanup(context: Context): Boolean = withContext(Dispatchers.Main.immediate) {
    retirementLock.withLock {
        try {
            clearingProfiles = true
            val journal = HardenedProfileJournal(context.noBackupFilesDir)
            finishRetirement(journal, context) && removeRetiredShells(context)
        } catch (_: Exception) { false }
        finally { clearingProfiles = false }
    }
}

class MessengerRetiredToolsWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result =
        if (finishRetiredHardenedCleanup(applicationContext)) Result.success() else Result.retry()
}
