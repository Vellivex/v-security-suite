// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.annotation.WorkerThread
import java.security.KeyStore
import java.util.Date
import java.util.concurrent.CancellationException
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory

/**
 * User-initiated, local operation on synthetic input. No attestation certificate, identifier,
 * app data or existing Messenger key is requested. KeyInfo is the local OS's own account.
 * The independent system check stays UNKNOWN even when this one succeeds.
 */
internal object VGuardIntegrity {
    const val auditorGuide = "This scan cannot verify system integrity. On supported phones including " +
        "GrapheneOS Pixels, use the Auditor app on two phones. Choose Auditor on a trusted Android 13 " +
        "or newer phone and Auditee on this one. Scan the trusted phone’s code with this phone. " +
        "Tap the code on the trusted phone, then use it to scan this phone’s reply. Review the verified " +
        "boot result on the trusted phone. This separate check cannot rule out spyware."

    // Reserved exclusively for this single-process manual check. Never enumerate app aliases.
    internal const val ALIAS = "com.vellivex.messenger.vguard.disposable.hmac.v1"
    private const val PROVIDER = "AndroidKeyStore"
    private const val LIFETIME_MS = 60_000L
    private const val TITLE = "Key protection"

    @WorkerThread
    fun check(context: Context): List<VGuardFinding> {
        val preferStrongBox = Build.VERSION.SDK_INT >= 28 && safely {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        } == true
        return listOf(measure(AndroidSlot(), preferStrongBox))
    }

    internal enum class Protection { STRONGBOX, TEE, HARDWARE, SOFTWARE, UNKNOWN }
    internal enum class State { EMPTY, EXPIRED_TEST, OCCUPIED }

    internal interface Slot {
        fun state(): State
        fun exercise(strongBox: Boolean): Protection
        fun clear()
    }

    private inline fun <T> safely(read: () -> T): T? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Provider exceptions can contain implementation details. Neither log nor display them.
        null
    }

    private fun unavailable(message: String = "Android could not complete the temporary key check. Try again later.") =
        VGuardFinding("keystore", TITLE, VGuardStatus.UNKNOWN, message)

    private fun clear(slot: Slot): Boolean {
        safely { slot.clear() }
        // A one-use key may already have been deleted by Android. Confirm absence either way.
        return safely { slot.state() } == State.EMPTY
    }

    /**
     * Serialize acquisition, use and removal including overlapping scans after navigation.
     * A process kill can leave one short-lived key. Recover only an expired test entry under
     * our exact alias. Never overwrite a live, unrecognised or inaccessible entry.
     */
    @Synchronized
    internal fun measure(slot: Slot, preferStrongBox: Boolean): VGuardFinding {
        val cleanupMessage = "Android could not confirm removal of the temporary test key. " +
            "No private data was used. Try again in a minute."
        when (safely { slot.state() }) {
            State.EMPTY -> Unit
            State.EXPIRED_TEST -> if (!clear(slot)) return unavailable(cleanupMessage)
            State.OCCUPIED, null -> return unavailable()
        }
        val modes = if (preferStrongBox) listOf(true, false) else listOf(false)
        for (strongBox in modes) {
            val cleared: Boolean
            val level = try {
                safely { slot.exercise(strongBox) }
            } finally {
                cleared = clear(slot)
            }
            if (!cleared) return unavailable(cleanupMessage)
            if (level == null) continue
            val label = when (level) {
                Protection.STRONGBOX -> "StrongBox hardware"
                Protection.TEE -> "a trusted execution environment"
                Protection.HARDWARE -> "hardware protection without an exact type"
                Protection.SOFTWARE -> "software protection"
                Protection.UNKNOWN -> return unavailable("The temporary key worked, but Android did not report its protection level.")
            }
            val fallback = if (!strongBox && preferStrongBox) "The StrongBox test was unavailable. " else ""
            return VGuardFinding("keystore", TITLE, VGuardStatus.INFO,
                "${fallback}Android reported $label for a temporary key that VGuard used and removed. " +
                    "This tests one key. It cannot verify other keys, the operating system or whether spyware is present.")
        }
        return unavailable()
    }

    @Suppress("DEPRECATION")
    private fun protection(info: KeyInfo): Protection {
        if (Build.VERSION.SDK_INT < 31) {
            return if (info.isInsideSecureHardware) Protection.HARDWARE else Protection.SOFTWARE
        }
        return when (info.securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> Protection.STRONGBOX
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> Protection.TEE
            KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE -> Protection.HARDWARE
            KeyProperties.SECURITY_LEVEL_SOFTWARE -> Protection.SOFTWARE
            else -> Protection.UNKNOWN
        }
    }

    private class AndroidSlot : Slot {
        private val store by lazy { KeyStore.getInstance(PROVIDER).apply { load(null) } }

        private fun info(key: SecretKey): KeyInfo = SecretKeyFactory.getInstance(key.algorithm, PROVIDER)
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo

        override fun state(): State {
            if (!store.containsAlias(ALIAS)) return State.EMPTY
            val existing = store.getKey(ALIAS, null) as? SecretKey ?: return State.OCCUPIED
            if (existing.algorithm != KeyProperties.KEY_ALGORITHM_HMAC_SHA256) return State.OCCUPIED
            val details = info(existing)
            val expiry = details.keyValidityForOriginationEnd ?: return State.OCCUPIED
            return if (details.keystoreAlias == ALIAS && details.keySize == 256 &&
                details.purposes == KeyProperties.PURPOSE_SIGN && expiry.time <= System.currentTimeMillis()
            ) State.EXPIRED_TEST else State.OCCUPIED
        }

        override fun exercise(strongBox: Boolean): Protection {
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setKeySize(256)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setKeyValidityEnd(Date(System.currentTimeMillis() + LIFETIME_MS))
            if (Build.VERSION.SDK_INT >= 28 && strongBox) spec.setIsStrongBoxBacked(true)
            if (Build.VERSION.SDK_INT >= 31) spec.setMaxUsageCount(1)
            val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, PROVIDER)
                .apply { init(spec.build()) }.generateKey()
            // Read metadata before the one-use operation. Never request raw key bytes.
            val details = info(key)
            check(details.keystoreAlias == ALIAS && key.format == null)
            val level = protection(details)
            val mac = Mac.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256).apply { init(key) }
            val result = mac.doFinal("VGuard local check".encodeToByteArray())
            result.fill(0)
            check(result.size == 32)
            return level
        }

        override fun clear() {
            if (store.containsAlias(ALIAS)) store.deleteEntry(ALIAS)
        }
    }
}
