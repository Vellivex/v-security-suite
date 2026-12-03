package com.vellivex.messenger

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal val ErasurePhase.blocksMessenger: Boolean get() = when (this) {
    ErasurePhase.Off, ErasurePhase.Preparing, ErasurePhase.Armed -> false
    else -> true
}

internal class MessengerEmergencyCoordinator(private val app: MessengerApplication) {
    val lock = MessengerAppLockStore(app)
    val ticket = MessengerErasure(app)
    val operationMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun phase(): ErasurePhase {
        val raw = ticket.phase()
        if (raw.blocksMessenger) return raw
        if (lock.emergencyPending) {
            return if (raw == ErasurePhase.Armed) ErasurePhase.LocalPurgeRequired else ErasurePhase.Unavailable
        }
        return if ((raw == ErasurePhase.Armed) != lock.emergencyEnabled) ErasurePhase.Preparing else raw
    }

    suspend fun unlock(pin: String): MessengerUnlockResult = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            val current = phase()
            if (current.blocksMessenger) return@withLock MessengerUnlockResult.Denied
            // An incomplete enrollment can authenticate the ordinary PIN but cannot trigger erasure.
            val result = if (current == ErasurePhase.Armed) lock.unlock(pin)
                else if (lock.verify(pin)) MessengerUnlockResult.Unlocked else MessengerUnlockResult.Denied
            if (result == MessengerUnlockResult.Emergency) {
                // The authenticated trigger survives cancellation, process death and a failed enqueue.
                withContext(NonCancellable) { advancePending() }
            }
            result
        }
    }

    fun resumePending() {
        scope.launch {
            operationMutex.withLock { advancePending() }
        }
    }

    private suspend fun advancePending() {
        try {
            if (ticket.phase() == ErasurePhase.Armed && lock.emergencyPending) {
                try { ticket.beginErase() } finally {
                    if (ticket.phase() == ErasurePhase.LocalPurgeRequired) purgeLocal()
                }
            } else if (ticket.phase() == ErasurePhase.LocalPurgeRequired) {
                try { ticket.resumePending() } finally { purgeLocal() }
            } else {
                ticket.resumePending()
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            // The authenticated journal determines the next operation on a worker retry or relaunch.
        }
    }

    suspend fun finishLocalPurge(): Boolean = withContext(Dispatchers.IO) {
        operationMutex.withLock { purgeLocal() }
    }

    private suspend fun purgeLocal(): Boolean {
        if (ticket.phase() != ErasurePhase.LocalPurgeRequired) return false
        MessengerBackgroundSyncService.stop(app)
        app.getSystemService(NotificationManager::class.java)?.cancelAll()
        clearRecoveryClipboard()
        val toolsRetired = clearHardenedWebProfiles(app)
        // Each category gets an attempt on every pass, even when another provider is unavailable.
        val sessionCleared = app.repository.purgeForEmergency()
        val mediaCleared = runCatching { clearMessengerMediaData(app) }.getOrDefault(false)
        val relayCleared = runCatching { MessengerRelayStore(app).clear() }.getOrDefault(false)
        val alertsCleared = runCatching { app.alertPreferences.clearForEmergency() }.getOrDefault(false)
        if (!sessionCleared || !mediaCleared || !relayCleared || !alertsCleared || !toolsRetired) return false
        if (!lock.clearAfterEmergencyHandoff()) return false
        ticket.localPurgeCompleted()
        return true
    }

    private fun clearRecoveryClipboard() {
        val clipboard = app.getSystemService(ClipboardManager::class.java) ?: return
        try {
            if (clipboard.primaryClipDescription?.extras?.containsKey("com.vellivex.messenger.recovery_clip") == true) {
                if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        } catch (_: SecurityException) {
            // Android restricts access to the clipboard after the app leaves the foreground.
        }
    }
}

internal suspend fun MessengerApplication.finishEmergencyLocalPurge(): Boolean = emergency.finishLocalPurge()
