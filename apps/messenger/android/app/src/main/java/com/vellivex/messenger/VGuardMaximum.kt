// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A failed check pauses sensitive actions. Only an authenticated choice may relax the restrictions. */
internal enum class MaximumStatus(val label: String) {
    Off("Off"),
    Active("On · Messenger protections active"),
    Access("Paused · refresh Hardened access"),
    Lock("Paused · check App Lock"),
    Interrupted("Paused · review the stopped firewall"),
    ExtraDevice("Paused · review linked devices"),
    Unchecked("Paused · phone check needed"),
    Unknown("Paused · could not verify this phone")
}

internal object MaximumPolicy {
    const val FRESH_MS = 5L * 60_000
    const val REFRESH_MS = 4L * 60_000
    const val RETRY_MS = 60_000L

    fun singlePhone(devices: List<SafetyDevice>, expected: String): MaximumStatus = when {
        devices.size > 1 -> MaximumStatus.ExtraDevice
        expected.isNotBlank() && devices.singleOrNull()?.let { it.current && it.id == expected } == true ->
            MaximumStatus.Active
        else -> MaximumStatus.Unknown
    }

    fun evaluate(selected: Boolean, grant: Boolean, hasLock: Boolean, interrupted: Boolean,
        same: Boolean, age: Long, result: MaximumStatus?): MaximumStatus = when {
        !selected -> MaximumStatus.Off
        !grant -> MaximumStatus.Access
        !hasLock -> MaximumStatus.Lock
        interrupted -> MaximumStatus.Interrupted
        !same -> MaximumStatus.Unchecked
        result == MaximumStatus.ExtraDevice -> MaximumStatus.ExtraDevice
        age !in 0L until FRESH_MS -> MaximumStatus.Unchecked
        result == MaximumStatus.Active -> MaximumStatus.Active
        else -> MaximumStatus.Unknown
    }
}

/**
 * The local file is a restrictive preference in the current non-backed-up session directory.
 * It holds only the existing random local store ID, never a grant, PIN, user ID or device list.
 * Sign-out removes the whole directory. Presence alone can only tighten behaviour. A current
 * signed receipt, the exact session and a recent authenticated server response are required.
 */
internal object VGuardMaximum {
    private const val NAME = "maximum-protection-v1"
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private val writeLock = Any()
    private val refreshLock = Any()
    private class Check(val store: String, val user: String, val time: Long, val result: MaximumStatus)
    @Volatile private var last: Check? = null
    fun resetAfterSignOut() = synchronized(writeLock) {
        last = null
        changes.value++
    }
    private fun file(context: Context) = File(context.noBackupFilesDir, "messenger/default/" + NAME)
    fun selected(context: Context): Boolean = try {
        val f = file(context)
        f.exists() || File(f.path + ".bak").exists()
    } catch (_: Exception) { true }

    fun restricted(context: Context, userId: String): Boolean =
        userId.isNotEmpty() && selected(context)

    private fun matches(context: Context, store: String): Boolean = synchronized(writeLock) {
        val f = file(context)
        f.isFile && f.length() == 36L && f.readText(Charsets.US_ASCII) == store
    }

    private fun owner(context: Context, userId: String): StoredMessengerSession? {
        val sessions = MessengerSessionStore(context, "default")
        val saved = sessions.read() ?: return null
        saved.storeKey.fill(0)
        return saved.takeIf { it.session.userId == userId && sessions.hasSdkStore(it) }
    }

    private fun allowed(context: Context, user: String): Boolean =
        MessengerErasure(context).permitsSessionAccess() && MessengerHardenedAccess(context).validUntil(user) != null

    fun enabled(context: Context, userId: String): Boolean = try {
        restricted(context, userId) && allowed(context, userId) &&
            owner(context, userId)?.let { matches(context, it.storeId) } == true
    } catch (_: Exception) { false }

    fun suspended(context: Context, userId: String): Boolean =
        restricted(context, userId) && status(context, userId) != MaximumStatus.Active

    fun status(context: Context, userId: String): MaximumStatus {
        if (!selected(context)) return MaximumStatus.Off
        return try {
            if (!allowed(context, userId)) return MaximumStatus.Access
            val p = last
            val account = owner(context, userId) ?: return MaximumStatus.Unknown
            val same = p != null && p.user == userId && p.store == account.storeId && matches(context, p.store)
            MaximumPolicy.evaluate(true, true, MessengerAppLockStore(context).historyEnrolment != null,
                MessengerGuardGate.interrupted(context, userId), same,
                SystemClock.elapsedRealtime() - (p?.time ?: 0), p?.result)
        } catch (_: Exception) { MaximumStatus.Unknown }
    }

    /** Foreground only. The ordinary devices endpoint receives no scan or protection state. */
    fun refresh(context: Context, userId: String, force: Boolean = false, current: () -> Boolean): MaximumStatus {
        if (!selected(context)) return MaximumStatus.Off
        try {
            synchronized(refreshLock) {
                if (!current() || !enabled(context, userId)) return status(context, userId)
                val account = owner(context, userId) ?: return MaximumStatus.Unknown
                val cached = last
                val now = SystemClock.elapsedRealtime()
                if (!force && cached?.store == account.storeId && cached.user == userId &&
                    now - cached.time in 0L until (if (cached.result == MaximumStatus.Active)
                        MaximumPolicy.REFRESH_MS else MaximumPolicy.RETRY_MS)) return status(context,userId)
                val epoch = changes.value
                val result = try {
                    val devices = MessengerSafetyHttp(MessengerEmailAuth(context), account.session).list()
                    MaximumPolicy.singlePhone(devices, account.session.deviceId)
                } catch (_: Exception) { MaximumStatus.Unknown }
                if (!current() || !enabled(context, userId) ||
                    owner(context,userId)?.storeId != account.storeId) return MaximumStatus.Unknown
                synchronized(writeLock) {
                    if (current() && changes.value == epoch && matches(context, account.storeId))
                        last = Check(account.storeId, userId, now, result)
                }
            }
            return status(context, userId)
        } catch (_: Exception) { return MaximumStatus.Unknown }
    }

    /** Use the existing rate-limited settings PIN. A decoy or emergency PIN cannot change this. */
    fun change(context: Context, userId: String, pin: String, turnOn: Boolean, current: () -> Boolean): Boolean = try {
        val app = context.applicationContext as MessengerApplication
        val lock = MessengerAppLockStore(app)
        val before = owner(app,userId)
        if (before == null || !current() || selected(app) == turnOn ||
            (turnOn && !allowed(app, userId)) || !lock.verify(pin)) false
        else {
            fun applySetting(): Boolean {
                if (!current() || !MessengerErasure(app).permitsSessionAccess() ||
                    owner(app,userId)?.storeId != before.storeId || lock.historyEnrolment == null) return false
                synchronized(writeLock) {
                    if (!current() || selected(app) == turnOn) return false
                    val marker = AtomicFile(file(app))
                    if (turnOn) {
                        val out = marker.startWrite()
                        try {
                            out.write(before.storeId.toByteArray(Charsets.US_ASCII))
                            out.fd.sync()
                            check(current())
                            marker.finishWrite(out)
                        } catch (e: Exception) {
                            marker.failWrite(out)
                            throw e
                        }
                        check(matches(app,before.storeId))
                    } else {
                        marker.delete()
                        check(!selected(app))
                    }
                    last = null
                    changes.value++
                }
                app.alertPreferences.protectionChanged()
                return true
            }
            if (turnOn) MessengerHardenedAccess(app).withValidReceipt(userId) { applySetting() } == true
            else applySetting()
        }
    } catch (_: Exception) { false }
}
