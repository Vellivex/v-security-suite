// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.ApplicationExitInfo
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
import android.os.Process
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import androidx.annotation.WorkerThread
import androidx.core.app.NotificationManagerCompat
import java.time.LocalDate
import java.util.concurrent.CancellationException

/**
 * Synchronous, user-initiated checks of Android's public, profile-scoped data. The caller owns
 * Hardened authorisation, cancellation and the short lifetime of the visible report. No sockets,
 * packet inspection, location or logging. The optional foreground watch skips certificates,
 * hardware checks, incident history and reference data.
 */
internal object VGuardScanner {
    @WorkerThread
    fun scan(
        context: Context,
        previous: VGuardReport? = null,
        indicators: ((Set<String>?) -> List<VGuardFinding>)? = null,
    ): VGuardReport = scan(context, previous, {}, indicators)

    @WorkerThread
    fun scan(
        context: Context,
        previous: VGuardReport?,
        active: () -> Unit,
        indicators: ((Set<String>?) -> List<VGuardFinding>)?,
    ): VGuardReport {
        active()
        val app = context.applicationContext ?: context
        val session = previous?.snapshot?.session ?: VGuardSession()
        val hosts = mutableMapOf<String, String>()
        val facts = observations(app, session, hosts, active)
        val permissions = VGuardPermissions(legacyLocation = Build.VERSION.SDK_INT < 29)
        val ids = read { packages(app, permissions, active) }
        if (ids == null) permissions.incomplete()
        val probe = VGuardWatch.compare(session, facts, permissions, previous?.snapshot, active)
        val now = System.currentTimeMillis()
        val additional = buildList {
            active()
            addAll(indicatorChecks(ids, indicators))
            active()
            add(hostCheck(hosts) { active(); VGuardFeed.domainHit(app, it) })
            active()
            addAll(permissions.findings())
            // Inspect the existing Messenger session separately from the disposable
            // hardware probe. This read must never generate or rotate a session key.
            active()
            val storage = read { MessengerSessionStore(app, "default").keyProtection() }
            add(VGuardReview.sessionProtection(storage ?: SessionKeyProtection.Unknown))
            active()
            addAll(VGuardWatch.overlaps(facts, permissions, now, active))
            active()
            add(VGuardWatch.exits(read { exitRecords(app) }, now))
            active()
            addAll(read { VGuardIntegrity.check(app) } ?: listOf(
                VGuardFinding("keystore", "Hardware key check", VGuardStatus.UNKNOWN, "Android could not complete the hardware key check.")))
            active()
            // The full report already explains changes in these modes. Include same-mode provider changes.
            addAll(probe.changes.filter { row -> when (row.id) {
                "lockChange", "vpnChange", "wifiChange", "portalChange" -> false
                "proxyChange" -> previous?.connection?.proxy == facts.connection?.proxy
                "dnsChange" -> previous?.connection?.dns == facts.connection?.dns
                else -> true
            } })
        }
        return VGuardReview.evaluate(facts, LocalDate.now(), previous, additional).copy(snapshot = probe.state)
    }

    @WorkerThread
    fun followUp(context: Context, previous: VGuardSnapshot, includeApps: Boolean, active: () -> Unit = {}): VGuardProbe {
        active()
        val app = context.applicationContext ?: context
        val facts = observations(app, previous.session, null, active)
        val permissions = if (!includeApps) null else VGuardPermissions(legacyLocation = Build.VERSION.SDK_INT < 29).also {
            if (read { packages(app, it, active) } == null) it.incomplete()
        }
        return VGuardWatch.compare(previous.session, facts, permissions, previous, active)
    }

    private fun observations(
        app: Context, session: VGuardSession, hosts: MutableMap<String, String>?, active: () -> Unit,
    ): VGuardObservations {
        fun <T> query(block: () -> T): T? {
            active()
            return read(block)
        }
        return VGuardObservations(
            secure = query { app.getSystemService(KeyguardManager::class.java)?.isDeviceSecure },
            patch = query { Build.VERSION.SECURITY_PATCH },
            services = query { accessibility(app) },
            listeners = query { NotificationManagerCompat.getEnabledListenerPackages(app).toSet() },
            admins = query {
                val manager = app.getSystemService(DevicePolicyManager::class.java) ?: return@query null
                manager.activeAdmins.orEmpty().map { it.packageName }.toSet()
            },
            keyboard = query {
                if (Build.VERSION.SDK_INT >= 34) {
                    app.getSystemService(InputMethodManager::class.java)?.currentInputMethodInfo?.packageName
                } else {
                    Settings.Secure.getString(app.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                        ?.let { ComponentName.unflattenFromString(it) }?.packageName
                }
            },
            connection = query { connection(app, session, hosts) },
        )
    }

    private fun exitRecords(context: Context): List<Pair<Long, Boolean>>? {
        if (Build.VERSION.SDK_INT < 30) return null
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        return manager.getHistoricalProcessExitReasons(context.packageName, 0, 20)
            .filter { it.packageUid == Process.myUid() && it.realUid == Process.myUid() }
            .map { record ->
                record.timestamp to when (record.reason) {
                    ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_CRASH,
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> true
                    else -> false
                }
            }
    }

    internal fun hostCheck(hosts: Map<String, String>, lookup: (String) -> Boolean?): VGuardFinding {
        val matches = hosts.mapValues { read { lookup(it.value) } }
        val hits = matches.filterValues { it == true }.keys
        val missing = matches.values.count { it == null }
        val status = when {
            hits.isNotEmpty() -> VGuardStatus.REVIEW
            hosts.isEmpty() || missing > 0 -> VGuardStatus.UNKNOWN
            else -> VGuardStatus.INFO
        }
        val text = when {
            hits.isNotEmpty() -> "Possible historical indicator match · ${hits.joinToString(", ")}. " +
                "Confirm the provider. Domains can change owners." + if (missing > 0) " Some checks were unavailable." else ""
            hosts.isEmpty() -> "No named Private DNS or proxy host available for comparison."
            missing > 0 -> "The local list could not check every reported host. Check for updated reference data."
            else -> "No match for the reported settings · ${hosts.keys.joinToString(", ")}."
        }
        return VGuardFinding("networkIndicators", "Network settings and indicators", status,
            "$text No traffic or browsing history was inspected.", Settings.ACTION_WIRELESS_SETTINGS)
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
    private fun packages(context: Context, permissions: VGuardPermissions, active: () -> Unit): Set<String>? {
        active()
        val manager = context.packageManager
        val packages = if (Build.VERSION.SDK_INT >= 33) {
            manager.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        } else {
            manager.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        }
        val ids = mutableSetOf<String>()
        var complete = true
        for (pkg in packages) {
            active()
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
                else -> {
                    val builtIn = app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    permissions.inspect(id, pkg.requestedPermissions, pkg.requestedPermissionsFlags,
                        builtIn, app.enabled, pkg.firstInstallTime, pkg.lastUpdateTime)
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

    private fun connection(context: Context, session: VGuardSession, hosts: MutableMap<String, String>?): VGuardConnection? {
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
        var dnsName: String? = null
        val dns = if (Build.VERSION.SDK_INT >= 28) read {
            val linkProperties = manager.getLinkProperties(active) ?: return@read null
            dnsName = linkProperties.privateDnsServerName?.takeIf { it.isNotBlank() }
            when {
                dnsName != null -> VGuardDns.NAMED
                !linkProperties.isPrivateDnsActive -> VGuardDns.INACTIVE
                else -> VGuardDns.AUTOMATIC
            }
        } else null
        var proxyHost: String? = null
        var proxyTag: VGuardTag? = null
        val proxy = read {
            val settings = manager.defaultProxy ?: return@read false
            // Hash the configuration in memory. Never fetch, parse or execute a PAC file.
            val pac = settings.pacFileUrl?.toString().orEmpty()
            if (pac.isEmpty()) proxyHost = settings.host?.takeIf { it.isNotBlank() }
            proxyTag = session.tag("proxy", proxyHost.orEmpty(), settings.port.toString(), pac,
                *settings.exclusionList.orEmpty().sorted().toTypedArray())
            true
        }
        // Discard mixed observations if Android switched default networks mid-read.
        if (manager.activeNetwork != active) return null
        if (dns != null) dnsName?.let { hosts?.put("Private DNS", it) }
        if (proxy == true) proxyHost?.let { hosts?.put("HTTP proxy", it) }
        return VGuardConnection(vpn, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), link, wifi, dns, proxy,
            session.tag("route", active.networkHandle.toString()), dnsName?.let { session.tag("dns", it) }, proxyTag)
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
