// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import androidx.annotation.WorkerThread
import androidx.core.app.NotificationManagerCompat
import java.time.LocalDate
import java.util.concurrent.CancellationException

/**
 * Synchronous, user-initiated scan of Android's public, profile-scoped data. The caller owns
 * Hardened authorisation, cancellation and the short lifetime of the visible report.
 * No sockets, traffic capture, Wi-Fi scans, location requests, log output or writes.
 */
internal object VGuardScanner {
    @WorkerThread
    fun scan(
        context: Context,
        previous: VGuardReport? = null,
        indicators: ((Set<String>?) -> List<VGuardFinding>)? = null,
    ): VGuardReport {
        val app = context.applicationContext ?: context
        val facts = VGuardObservations(
            secure = read { app.getSystemService(KeyguardManager::class.java)?.isDeviceSecure },
            patch = read { Build.VERSION.SECURITY_PATCH },
            services = read { accessibility(app) },
            listeners = read { NotificationManagerCompat.getEnabledListenerPackages(app).toSet() },
            admins = read {
                val manager = app.getSystemService(DevicePolicyManager::class.java) ?: return@read null
                manager.activeAdmins.orEmpty().map { it.packageName }.toSet()
            },
            keyboard = read {
                if (Build.VERSION.SDK_INT >= 34) {
                    app.getSystemService(InputMethodManager::class.java)?.currentInputMethodInfo?.packageName
                } else {
                    Settings.Secure.getString(app.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                        ?.let { ComponentName.unflattenFromString(it) }?.packageName
                }
            },
            connection = read { connection(app) },
        )
        val permissions = VGuardPermissions(legacyLocation = Build.VERSION.SDK_INT < 29)
        val ids = read { packages(app, permissions) }
        if (ids == null) permissions.incomplete()
        val session = read { MessengerSessionStore(app, "default").keyProtection() }
        val additional = indicatorChecks(ids, indicators) + permissions.findings() +
            VGuardReview.sessionProtection(session ?: SessionKeyProtection.Unknown)
        return VGuardReview.evaluate(facts, LocalDate.now(), previous, additional)
    }

    internal fun indicatorChecks(
        ids: Set<String>?,
        indicators: ((Set<String>?) -> List<VGuardFinding>)?,
    ): List<VGuardFinding> {
        val findings = read { indicators?.invoke(ids) }
        return if (findings.isNullOrEmpty()) {
            listOf(VGuardFinding("indicatorUnavailable", "Known monitoring apps", VGuardStatus.UNKNOWN,
                "The indicator check did not complete. No conclusion can be drawn about installed apps."))
        } else findings
    }

    @Suppress("DEPRECATION")
    private fun packages(context: Context, permissions: VGuardPermissions): Set<String>? {
        val manager = context.packageManager
        val packages = if (Build.VERSION.SDK_INT >= 33) {
            manager.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        } else {
            manager.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        }
        val ids = mutableSetOf<String>()
        var complete = true
        for (pkg in packages) {
            val id = pkg.packageName
            if (id.isNullOrBlank()) {
                complete = false
                permissions.incomplete()
                continue
            }
            ids += id
            val app = pkg.applicationInfo
            when {
                app == null -> permissions.incomplete()
                app.enabled -> {
                    val builtIn = app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    permissions.inspect(id, pkg.requestedPermissions, pkg.requestedPermissionsFlags, builtIn)
                }
            }
        }
        return ids.takeIf { complete && context.packageName in it }
    }

    private fun accessibility(context: Context): List<VGuardAccessService>? {
        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return null
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).map { service ->
            val flags = service.capabilities
            val abilities = buildSet {
                if (flags and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0) add("screen content")
                if (flags and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0) add("gestures")
                if (flags and AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS != 0) add("key filtering")
                if (Build.VERSION.SDK_INT >= 30 &&
                    flags and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0) add("screenshots")
            }
            VGuardAccessService(service.resolveInfo.serviceInfo.packageName, abilities)
        }
    }

    private fun connection(context: Context): VGuardConnection? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val active = manager.activeNetwork ?: return null
        val caps = manager.getNetworkCapabilities(active) ?: return null
        val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val link = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> VGuardLink.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> VGuardLink.MOBILE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> VGuardLink.ETHERNET
            else -> VGuardLink.OTHER
        }
        val wifi = if (Build.VERSION.SDK_INT >= 31 && !vpn && link == VGuardLink.WIFI) read {
            when ((caps.transportInfo as? WifiInfo)?.currentSecurityType) {
                WifiInfo.SECURITY_TYPE_OPEN -> VGuardWifi.OPEN
                WifiInfo.SECURITY_TYPE_WEP -> VGuardWifi.WEP
                WifiInfo.SECURITY_TYPE_OWE -> VGuardWifi.ENHANCED_OPEN
                WifiInfo.SECURITY_TYPE_PSK -> VGuardWifi.PSK
                WifiInfo.SECURITY_TYPE_SAE -> VGuardWifi.SAE
                WifiInfo.SECURITY_TYPE_EAP, WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE,
                WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT -> VGuardWifi.ENTERPRISE
                else -> null
            }
        } else null
        val dns = if (Build.VERSION.SDK_INT >= 28) read {
            val linkProperties = manager.getLinkProperties(active) ?: return@read null
            when {
                !linkProperties.isPrivateDnsActive -> VGuardDns.INACTIVE
                linkProperties.privateDnsServerName != null -> VGuardDns.NAMED
                else -> VGuardDns.AUTOMATIC
            }
        } else null
        val proxy = read { manager.defaultProxy != null }
        // Discard mixed observations if Android switched default networks mid-read.
        if (manager.activeNetwork != active) return null
        return VGuardConnection(vpn, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), link, wifi, dns, proxy)
    }

    private inline fun <T> read(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A restricted, absent or failing provider is an unavailable check. Never log its data.
        null
    }
}
