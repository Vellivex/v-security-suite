// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.provider.Settings
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

internal enum class VGuardStatus { REVIEW, UNKNOWN, INFO, OK }

internal data class VGuardFinding(
    val id: String,
    val title: String,
    val status: VGuardStatus,
    val detail: String,
    val settingsAction: String? = null,
) {
    // Details may contain local app IDs. Never include them in a debug string.
    override fun toString() = "VGuardFinding($id, $status)"
}

/** Session-local comparison data is discarded on leaving the unlocked screen. */
internal data class VGuardReport(
    val findings: List<VGuardFinding>,
    internal val connection: VGuardConnection? = null,
    internal val snapshot: VGuardSnapshot? = null,
) {
    override fun toString() = "VGuardReport(${findings.size} checks)"
}

internal enum class VGuardWifi { OPEN, WEP, ENHANCED_OPEN, PSK, SAE, ENTERPRISE }
internal enum class VGuardDns { NAMED, AUTOMATIC, INACTIVE }
internal enum class VGuardLink { WIFI, MOBILE, ETHERNET, OTHER }

internal data class VGuardConnection(
    val vpn: Boolean,
    val portal: Boolean,
    val validated: Boolean,
    val link: VGuardLink,
    val wifi: VGuardWifi? = null,
    val dns: VGuardDns? = null,
    val proxy: Boolean? = null,
    val routeTag: VGuardTag? = null,
    val dnsTag: VGuardTag? = null,
    val proxyTag: VGuardTag? = null,
) {
    override fun toString() = "VGuardConnection"
}

internal data class VGuardAccessService(val appId: String, val abilities: Set<String>)

internal data class VGuardObservations(
    val secure: Boolean? = null,
    val patch: String? = null,
    val services: List<VGuardAccessService>? = null,
    val listeners: Set<String>? = null,
    val admins: Set<String>? = null,
    val keyboard: String? = null,
    val connection: VGuardConnection? = null,
)

// Do not render app-supplied labels, line breaks or bidi overrides as part of a finding.
internal fun vGuardAppId(raw: String): String =
    if (raw.isNotBlank() && raw.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._" }) {
        if (raw.length > 96) raw.take(95) + "…" else raw
    } else "ID unavailable"

internal fun vGuardExamples(ids: Collection<String>): String {
    val visible = ids.sorted().take(3).joinToString(", ") { vGuardAppId(it) }
    return if (ids.size > 3) "$visible and ${ids.size - 3} more" else visible
}

/** Rules have no access to the OS, account or network. Null is always distinct from a negative finding. */
internal object VGuardReview {
    fun evaluate(
        facts: VGuardObservations,
        today: LocalDate,
        previous: VGuardReport? = null,
        additional: List<VGuardFinding> = emptyList(),
    ): VGuardReport {
        val findings = buildList {
            addAll(additional)
            add(lock(facts.secure))
            add(patch(facts.patch, today))
            add(accessibility(facts.services))
            add(listeners(facts.listeners))
            add(keyboard(facts.keyboard))
            add(administrators(facts.admins))
            addAll(network(facts.connection, previous?.connection))
            add(VGuardFinding("overlays", "Display over other apps", VGuardStatus.UNKNOWN,
                "Android does not show VGuard every overlay grant. Check which apps can draw over other screens.",
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            add(VGuardFinding("integrity", "System integrity", VGuardStatus.UNKNOWN, VGuardIntegrity.auditorGuide))
        }
        return VGuardReport(findings, facts.connection)
    }

    internal fun sessionProtection(level: SessionKeyProtection): VGuardFinding {
        val title = "Messenger session key"
        val status = when (level) {
            SessionKeyProtection.Software -> VGuardStatus.REVIEW
            SessionKeyProtection.Unknown -> VGuardStatus.UNKNOWN
            else -> VGuardStatus.OK
        }
        val detail = when (level) {
            SessionKeyProtection.StrongBox -> "Android reports StrongBox hardware protection."
            SessionKeyProtection.TrustedEnvironment -> "Android reports protection by the trusted execution environment."
            SessionKeyProtection.Hardware -> "Android reports hardware protection without an exact level."
            SessionKeyProtection.Software -> "Android reports software protection. Use an updated device with hardware key storage for sensitive work."
            SessionKeyProtection.Unknown -> "Android could not confirm the storage level of an existing session key."
        }
        return VGuardFinding("sessionKey", title, status,
            "$detail This checks the local session key only. It cannot rule out misuse while the app is running.")
    }

    private fun lock(secure: Boolean?): VGuardFinding {
        fun result(status: VGuardStatus, text: String) =
            VGuardFinding("lock", "Device lock", status, text, Settings.ACTION_SECURITY_SETTINGS)
        return when (secure) {
            true -> result(VGuardStatus.OK, "Android reports a PIN, pattern or password for this profile.")
            false -> result(VGuardStatus.REVIEW, "No secure device lock reported. Set a strong PIN or password.")
            null -> result(VGuardStatus.UNKNOWN, "Android could not confirm a secure device lock.")
        }
    }

    private fun patch(raw: String?, today: LocalDate): VGuardFinding {
        fun result(status: VGuardStatus, text: String) =
            VGuardFinding("patch", "Android security patch", status, text, Settings.ACTION_SECURITY_SETTINGS)
        val date = try {
            raw?.takeIf { it.length == 10 }?.let { LocalDate.parse(it) }
        } catch (_: DateTimeParseException) { null }
        if (date == null || date.year < 2015 || date > today) {
            return result(VGuardStatus.UNKNOWN, "Check the device date and Android security update in Settings.")
        }
        val age = ChronoUnit.DAYS.between(date, today)
        // A local reminder threshold, not a claim about the latest patch available for this model.
        return if (age > 90) {
            result(VGuardStatus.REVIEW, "Reported date $date is over 90 days old. Check for system updates.")
        } else {
            result(VGuardStatus.INFO, "Reported date $date is within 90 days. Update availability was not checked.")
        }
    }

    private fun accessibility(services: List<VGuardAccessService>?): VGuardFinding {
        fun result(status: VGuardStatus, text: String) =
            VGuardFinding("accessibility", "Accessibility services", status, text, Settings.ACTION_ACCESSIBILITY_SETTINGS)
        if (services == null) return result(VGuardStatus.UNKNOWN, "Android did not return enabled services.")
        if (services.isEmpty()) return result(VGuardStatus.OK, "No enabled services reported in this profile.")
        val powerful = services.filter { it.abilities.isNotEmpty() }
        if (powerful.isEmpty()) return result(VGuardStatus.INFO,
            "Enabled services · ${services.size}. Check that you recognise ${vGuardExamples(services.map { it.appId }.toSet())}.")
        val examples = powerful.take(3).joinToString("\n") {
            "${vGuardAppId(it.appId)} can request ${it.abilities.joinToString(", ")}."
        }
        return result(VGuardStatus.REVIEW, "Services with sensitive capabilities · ${powerful.size}. " +
            "These include legitimate assistive tools. Review unfamiliar services.\n$examples")
    }

    private fun listeners(ids: Set<String>?): VGuardFinding {
        fun result(status: VGuardStatus, text: String) =
            VGuardFinding("notifications", "Notification access", status, text, Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        return when {
            ids == null -> result(VGuardStatus.UNKNOWN, "Android did not return notification listeners.")
            ids.isEmpty() -> result(VGuardStatus.INFO, "No listeners reported. Confirm access in Android settings.")
            else -> result(VGuardStatus.REVIEW, "Apps that may read alerts · ${ids.size}. " +
                "Check you recognise ${vGuardExamples(ids)}. Watches often need this access.")
        }
    }

    private fun keyboard(id: String?): VGuardFinding = VGuardFinding("keyboard", "Selected keyboard",
        if (id.isNullOrBlank()) VGuardStatus.UNKNOWN else VGuardStatus.INFO,
        if (id.isNullOrBlank()) "Check which keyboard Android uses. It may see what you type."
        else "${vGuardAppId(id)} may see what you type. Check that you chose this keyboard.",
        Settings.ACTION_INPUT_METHOD_SETTINGS)

    private fun administrators(ids: Set<String>?): VGuardFinding {
        fun result(status: VGuardStatus, text: String) =
            VGuardFinding("admins", "Device administrators", status, text, Settings.ACTION_SECURITY_SETTINGS)
        return when {
            ids == null -> result(VGuardStatus.UNKNOWN, "Android did not return the administrator list.")
            ids.isEmpty() -> result(VGuardStatus.OK, "No active device administrators reported in this profile.")
            else -> result(VGuardStatus.REVIEW, "Apps with management powers · ${ids.size}. Verify " +
                "${vGuardExamples(ids)}. Work devices can require management.")
        }
    }

    private fun network(now: VGuardConnection?, old: VGuardConnection?): List<VGuardFinding> {
        val results = mutableListOf<VGuardFinding>()
        fun add(id: String, title: String, action: String, status: VGuardStatus, text: String, changed: Boolean = false) {
            val review = changed && status != VGuardStatus.UNKNOWN
            results += VGuardFinding(id, title, if (review) VGuardStatus.REVIEW else status,
                if (review) "Changed since the previous scan. $text" else text, action)
        }
        fun connection(status: VGuardStatus, detail: String) =
            add("network", "Internet connection", Settings.ACTION_WIRELESS_SETTINGS, status, detail)
        when {
            now == null -> connection(VGuardStatus.UNKNOWN,
                "No stable connection visible to Messenger. Check network access and scan again.")
            now.portal -> connection(VGuardStatus.REVIEW, "Android reports a sign-in page. Confirm the network before signing in.")
            !now.validated -> connection(VGuardStatus.UNKNOWN,
                "Android could not confirm internet access. This can happen offline or with connectivity checks disabled.")
            else -> connection(VGuardStatus.INFO,
                "Android reports internet access. This cannot establish whether a router or mobile network is trustworthy.")
        }

        fun wifi(status: VGuardStatus, text: String) =
            add("wifi", "Wi-Fi protection", Settings.ACTION_WIFI_SETTINGS, status, text)
        when {
            now == null -> wifi(VGuardStatus.UNKNOWN, "No stable Wi-Fi details available.")
            now.vpn -> wifi(VGuardStatus.UNKNOWN, "This route uses a VPN. Check the underlying Wi-Fi in Android settings.")
            now.link == VGuardLink.MOBILE || now.link == VGuardLink.ETHERNET ->
                wifi(VGuardStatus.INFO, "The active route uses ${if (now.link == VGuardLink.MOBILE) "mobile data" else "Ethernet"}. Wi-Fi was not checked.")
            else -> when (now.wifi) {
                VGuardWifi.OPEN -> wifi(VGuardStatus.REVIEW, "Open Wi-Fi has no link encryption. Prefer a network you trust.")
                VGuardWifi.WEP -> wifi(VGuardStatus.REVIEW, "WEP is obsolete. Prefer a trusted WPA2 or WPA3 network.")
                VGuardWifi.ENHANCED_OPEN -> wifi(VGuardStatus.INFO, "Enhanced Open encrypts this link without confirming the access point’s identity.")
                VGuardWifi.PSK -> wifi(VGuardStatus.INFO, "A shared key is in use. Check for WPA2 or WPA3 in Wi-Fi settings.")
                VGuardWifi.SAE -> wifi(VGuardStatus.INFO, "Android reports WPA3 Personal. The router itself was not inspected.")
                VGuardWifi.ENTERPRISE -> wifi(VGuardStatus.INFO, "Enterprise Wi-Fi reported. Confirm the profile with your network provider.")
                null -> wifi(VGuardStatus.UNKNOWN, "Android did not supply a recognised Wi-Fi security type. Check Wi-Fi settings.")
            }
        }

        add("vpn", "VPN route", Settings.ACTION_VPN_SETTINGS,
            if (now == null) VGuardStatus.UNKNOWN else VGuardStatus.INFO, when (now?.vpn) {
                true -> "Messenger’s active network uses a VPN. Check the provider. A local firewall can use a VPN slot without hiding your IP address."
                false -> "No VPN reported for Messenger’s active network. Other apps can use different routes."
                null -> "The VPN route for Messenger could not be checked."
            }, old != null && now != null && old.vpn != now.vpn)

        add("proxy", "HTTP proxy", Settings.ACTION_WIRELESS_SETTINGS,
            when (now?.proxy) { true -> VGuardStatus.REVIEW; false -> VGuardStatus.INFO; null -> VGuardStatus.UNKNOWN },
            when (now?.proxy) {
                true -> "Android reports a proxy for Messenger. Confirm you expect it. Work networks sometimes require one."
                false -> "Android reports no default HTTP proxy for Messenger."
                null -> "The default proxy could not be checked."
            }, old?.proxy != null && now?.proxy != null && old.proxy != now.proxy)

        add("dns", "Private DNS", Settings.ACTION_WIRELESS_SETTINGS,
            if (now?.dns == null) VGuardStatus.UNKNOWN else VGuardStatus.INFO,
            when (now?.dns) {
                VGuardDns.NAMED -> "Android reports a named Private DNS provider. Confirm it in Settings."
                VGuardDns.AUTOMATIC -> "Android reports automatic Private DNS active. Your provider can vary with the network."
                VGuardDns.INACTIVE -> "Android does not report Private DNS active on this route. A VPN or app can handle DNS separately."
                null -> "Android did not supply the Private DNS mode for this route."
            }, old?.dns != null && now?.dns != null && old.dns != now.dns)
        return results
    }
}
