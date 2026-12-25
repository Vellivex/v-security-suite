// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// No findings, app names, credentials, reports or returned intents. A visit never unlocks Messenger.
// This object belongs to one activity instance only. There is no saved-state or process restoration.
internal enum class VGuardVisitPage { Outside, Checklist, Return }
internal class VGuardVisitGrant(val owner: String, val store: String, val untilSeconds: Long)

internal class VGuardSettingsVisit private constructor(
    val grant: VGuardVisitGrant,
    private val start: Long,
    val steps: VGuardSettingsSteps,
    val page: VGuardVisitPage,
) {
    fun accepts(current: VGuardVisitGrant?, elapsed: Long, seconds: Long): Boolean =
        current != null && current.owner == grant.owner && current.store == grant.store &&
            current.untilSeconds > seconds && grant.untilSeconds > seconds &&
            elapsed >= start && elapsed - start < MAX_MILLIS

    fun returned(): VGuardSettingsVisit? = if (page == VGuardVisitPage.Outside)
        VGuardSettingsVisit(grant, start, steps, VGuardVisitPage.Checklist) else null

    fun next(action: String): VGuardSettingsVisit? {
        if (page != VGuardVisitPage.Checklist) return null
        val updated = steps.opened(action) ?: return null
        return VGuardSettingsVisit(grant, start, updated, VGuardVisitPage.Outside)
    }

    fun finish(): VGuardSettingsVisit? = if (page == VGuardVisitPage.Checklist)
        VGuardSettingsVisit(grant, start, steps, VGuardVisitPage.Return) else null

    fun visibleBeforeUnlock() = page != VGuardVisitPage.Return
    fun retainOnPause() = page == VGuardVisitPage.Outside

    companion object {
        const val MAX_MILLIS = 10 * 60_000L
        fun begin(grant: VGuardVisitGrant, steps: VGuardSettingsSteps, elapsed: Long): VGuardSettingsVisit? {
            if (grant.owner.isBlank() || grant.store.isBlank() || elapsed < 0L || steps.opened(steps.last) == null) return null
            return VGuardSettingsVisit(grant, elapsed, steps, VGuardVisitPage.Outside)
        }
    }
}

internal fun vGuardSystemSetting(context: Context, action: String): Intent? = try {
    val intent = Intent(action)
    val target = requireNotNull(context.packageManager.resolveActivity(intent,
        PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY)?.activityInfo)
    check(target.exported && target.enabled && target.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
    intent.setClassName(target.packageName, target.name)
} catch (_: Exception) { null }

internal class VGuardSettingsReview(
    private val activity: ComponentActivity,
    private val readGrant: (String) -> VGuardVisitGrant?,
) : DefaultLifecycleObserver {
    private val app get() = activity.application as MessengerApplication
    var visit by mutableStateOf<VGuardSettingsVisit?>(null)
        private set
    private val settings = activity.activityResultRegistry.register(
        "vellivex.vguard.review", ActivityResultContracts.StartActivityForResult()
    ) {
        // Back from Settings commonly reports RESULT_CANCELED. Never trust the status or data.
        val prior = visit
        if (prior?.page == VGuardVisitPage.Outside) visit = prior.returned()
    }

    init { activity.lifecycle.addObserver(this) }

    override fun onDestroy(owner: LifecycleOwner) {
        clear()
        settings.unregister()
        owner.lifecycle.removeObserver(this)
    }

    private fun eligible(route: VGuardSettingsVisit): Boolean = try {
        app.getSystemService(PowerManager::class.java)?.isInteractive == true &&
            app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
            route.accepts(readGrant(route.grant.owner), SystemClock.elapsedRealtime(), System.currentTimeMillis()/1000L)
    } catch (_: Exception) { false }

    fun clear() { visit = null }
    fun paused() { if (visit?.retainOnPause() != true) clear() }
    fun resume() { visit?.let { if (!eligible(it)) clear() } }

    fun start(owner: String, steps: VGuardSettingsSteps): Boolean {
        val previous = visit
        if (previous != null && previous.page != VGuardVisitPage.Return) return false
        val grant = readGrant(owner) ?: return false
        val route = VGuardSettingsVisit.begin(grant, steps, SystemClock.elapsedRealtime()) ?: return false
        return launch(previous, route)
    }

    private fun launch(expected: VGuardSettingsVisit?, route: VGuardSettingsVisit): Boolean {
        if (visit !== expected || !activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ||
            activity.isFinishing || activity.isDestroyed || !eligible(route)) return false
        val intent = vGuardSystemSetting(activity, route.steps.last) ?: return false
        visit = route
        return try {
            settings.launch(intent)
            true
        } catch (_: Exception) {
            if (visit === route) visit = expected
            false
        }
    }

    @Composable
    fun Render(route: VGuardSettingsVisit, foreground: Boolean, locked: Boolean) {
        // A new Activity result is a routing hint only. Recheck the actual grant before first paint.
        var valid by remember(route, foreground, locked) { mutableStateOf(false) }
        LaunchedEffect(route, foreground, locked) {
            if (!foreground) return@LaunchedEffect
            if (route.page == VGuardVisitPage.Outside) {
                // Resume without a corresponding result must not open a checklist.
                delay(1500L)
                if (visit === route) clear()
                return@LaunchedEffect
            }
            while (visit === route) {
                val ok = withContext(Dispatchers.IO) { eligible(route) }
                if (visit !== route) break
                if (!ok) {
                    clear()
                    break
                }
                valid = true
                delay(1500L)
            }
        }
        if (!foreground || !valid) {
            BackHandler { clear() }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Checking VGuard access…", color = VxMuted)
            }
        } else if (route.page == VGuardVisitPage.Checklist) {
            VGuardSettingsChecklist(route.steps, locked, open = { action ->
                if (visit !== route || !eligible(route)) {
                    if (visit === route) clear()
                    false
                } else route.next(action)?.let { launch(route, it) } == true
            }, finish = {
                if (visit === route) visit = if (eligible(route)) route.finish() else null
            }, cancel = { if (visit === route) clear() })
        } else if (!locked && route.page == VGuardVisitPage.Return) {
            // The normal PIN / biometric gate must already have succeeded. Start with a blank report.
            VGuardScreen(route.grant.owner, onBack = { clear() })
        }
    }
}

internal fun MessengerApplication.vGuardVisitGrant(owner: String): VGuardVisitGrant? = try {
        val repo = repository
        val store = requireNotNull(repo.historyStoreId(owner))
        check(!emergency.phase().blocksMessenger && !emergency.lock.quietUntilPin)
        check(!screenGuard.blocked)
        val expiry = requireNotNull(MessengerHardenedAccess(this).validUntil(owner))
        check(repo.historyStoreId(owner) == store && !emergency.phase().blocksMessenger)
        VGuardVisitGrant(owner, store, expiry)
    } catch (_: Exception) { null }
