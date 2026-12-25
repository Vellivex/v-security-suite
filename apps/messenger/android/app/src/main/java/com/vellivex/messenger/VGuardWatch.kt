// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.provider.Settings
import java.security.MessageDigest
import java.security.SecureRandom

/** Single-screen equality tags. The session key, app inventory and network details never go to disk. */
internal class VGuardTag(private val bytes: ByteArray) {
    override fun equals(other: Any?) = other is VGuardTag && bytes.contentEquals(other.bytes)
    override fun hashCode() = bytes.contentHashCode()
    override fun toString() = "VGuardTag"
}

internal class VGuardSession {
    private val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }

    fun tag(domain: String, vararg fields: String): VGuardTag {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        digest.update(domain.toByteArray())
        for (field in fields) {
            val bytes = field.toByteArray()
            for (bits in 24 downTo 0 step 8) digest.update((bytes.size ushr bits).toByte())
            digest.update(bytes)
        }
        return VGuardTag(digest.digest())
    }
}

internal data class VGuardAppState(
    val grants: Set<String>,
    val builtIn: Boolean,
    val enabled: Boolean,
    val installed: Long,
    val updated: Long,
) {
    override fun toString() = "VGuardAppState"
}

internal data class VGuardSnapshot(
    val session: VGuardSession,
    val connection: VGuardConnection? = null,
    val roles: Map<String, Set<VGuardTag>> = emptyMap(),
    val apps: Map<VGuardTag, VGuardAppState>? = null,
    val gaps: Set<String> = emptySet(),
    val capabilities: Map<VGuardTag, Set<String>>? = null,
    val secure: Boolean? = null,
) {
    override fun toString() = "VGuardSnapshot"
}

internal data class VGuardProbe(val state: VGuardSnapshot, val changes: List<VGuardFinding>)

/** Local alert history. A later reversal or routine event must not silently clear an earlier warning. */
internal data class VGuardEvent(val time: String, val finding: VGuardFinding)

internal data class VGuardHistory(val events: List<VGuardEvent> = emptyList(), val omitted: Int = 0) {
    fun append(time: String, changes: List<VGuardFinding>): VGuardHistory {
        if (changes.isEmpty()) return this
        val next = events.toMutableList()
        var dropped = omitted
        for (change in changes) {
            next.add(0, VGuardEvent(time, change))
            if (next.size > 12) {
                val info = next.indexOfLast { it.finding.status == VGuardStatus.INFO }
                val gap = next.indexOfLast { it.finding.status == VGuardStatus.UNKNOWN }
                next.removeAt(when {
                    info >= 0 -> info
                    gap >= 0 -> gap
                    else -> next.lastIndex
                })
                dropped++
            }
        }
        return VGuardHistory(next, dropped)
    }
}

/** Compare only data that Android returned on comparable reads. No app, file or traffic inspection. */
internal object VGuardWatch {
    const val INTERVAL = 5_000L
    private const val WEEK = 7L * 24 * 60 * 60 * 1_000

    private fun roles(facts: VGuardObservations): Map<String, Set<String>?> = linkedMapOf(
        "accessibility" to facts.services?.mapTo(mutableSetOf()) { it.appId },
        "screen access" to facts.services?.filter { it.abilities.isNotEmpty() }?.mapTo(mutableSetOf()) { it.appId },
        "notifications" to facts.listeners,
        "device administration" to facts.admins,
        "keyboard" to facts.keyboard?.takeIf { it.isNotBlank() }?.let { setOf(it) },
    )

    private fun examples(items: List<String>) = items.take(3).joinToString("\n") +
        if (items.size > 3) "\nAnd ${items.size - 3} more." else ""

    /** Granted capabilities describe access, not whether a sensor, notification or message was used. */
    fun overlaps(
        facts: VGuardObservations, permissions: VGuardPermissions, now: Long, active: () -> Unit = {},
    ): List<VGuardFinding> {
        val access = roles(facts).filterKeys { it != "accessibility" }
        val matches = mutableListOf<String>()
        val recent = mutableListOf<String>()
        for ((id, app) in permissions.apps) {
            active()
            if (!app.enabled || app.builtIn) continue
            val special = access.filterValues { it?.contains(id) == true }.keys
            val high = app.grants.any { it != "contacts" }
            val overlap = special.size > 1 || (special.isNotEmpty() && high)
            val stamp = maxOf(app.installed, app.updated)
            val recentChange = stamp > 0 && stamp in (now - WEEK)..now
            val summary = (special + app.grants).joinToString(", ")
            if (overlap) matches += "${vGuardAppId(id)} · $summary"
            if (recentChange && (special.isNotEmpty() || app.grants.size >= 2 && high)) {
                val reason = if (app.updated > app.installed) "updated" else "installed"
                recent += "${vGuardAppId(id)} · $reason · $summary"
            }
        }
        return buildList {
            if (matches.isNotEmpty()) add(VGuardFinding("rolesAndGrants", "Combined control and access",
                VGuardStatus.REVIEW, "Downloaded apps with several kinds of access. Review anything unexpected, including legitimate tools.\n" +
                    examples(matches), Settings.ACTION_APPLICATION_SETTINGS))
            if (recent.isNotEmpty()) add(VGuardFinding("recentAccess", "Recent app changes",
                VGuardStatus.INFO, "Installed or updated within seven days with special access or multiple grants. " +
                    "These dates cannot tell when access was given or used.\n" + examples(recent), Settings.ACTION_APPLICATION_SETTINGS))
        }
    }

    /** Messenger's own Android exit records only. No traces, descriptions, identifiers or logs are read. */
    fun exits(records: List<Pair<Long, Boolean>>?, now: Long): VGuardFinding {
        val recent = records?.filter { it.first > 0 && it.first in (now - WEEK)..now }
        val count = recent?.count { it.second } ?: 0
        return when {
            recent.isNullOrEmpty() -> VGuardFinding("localExits", "Messenger stability", VGuardStatus.UNKNOWN,
                "No recent Messenger process history available. Android 11 or later can supply a limited history.")
            else -> VGuardFinding("localExits", "Messenger stability",
                if (count >= 3) VGuardStatus.REVIEW else VGuardStatus.INFO,
                "Crashes or frozen processes · $count of ${recent.size} recent exits. " +
                    "Checks up to 20 Messenger records from seven days. Crashes have many causes and cannot identify spyware." +
                    if (count >= 3) " Check for app and system updates." else "")
        }
    }

    fun compare(
        session: VGuardSession,
        facts: VGuardObservations,
        permissions: VGuardPermissions?,
        previous: VGuardSnapshot?,
        active: () -> Unit = {},
    ): VGuardProbe {
        active()
        val old = previous?.takeIf { it.session === session }
        val alerts = mutableListOf<VGuardFinding>()
        val gaps = mutableSetOf<String>()
        // This is the device credential setting, independent of whether the screen is currently locked.
        if (facts.secure == null) gaps += "screen lock"
        else if (old != null && facts.secure != old.secure) {
            if (!facts.secure) {
                alerts += VGuardFinding("lockChange", "Check your screen lock", VGuardStatus.REVIEW,
                    "Android reports no PIN, password or pattern. Set a strong screen lock before using sensitive chats.",
                    Settings.ACTION_SECURITY_SETTINGS)
            } else if (old.secure == false) {
                alerts += VGuardFinding("lockChange", "Screen lock set", VGuardStatus.INFO,
                    "Android now reports a PIN, password or pattern.", Settings.ACTION_SECURITY_SETTINGS)
            }
        }
        val roles = roles(facts)
        val storedRoles = mutableMapOf<String, Set<VGuardTag>>()
        val gained = mutableMapOf<String, MutableSet<String>>()
        val visibleAgain = mutableMapOf<String, MutableSet<String>>()
        var removed = 0
        for ((role, ids) in roles) {
            if (ids == null) {
                gaps += role
                continue
            }
            val before = old?.roles?.get(role)
            val tags = mutableSetOf<VGuardTag>()
            for (id in ids) {
                active()
                val tag = session.tag("app", id)
                tags += tag
                if (before != null && tag !in before) gained.getOrPut(id) { mutableSetOf() } += role
                // A gap breaks the comparison. Report current high-impact access without claiming a new grant.
                if (old != null && role in old.gaps && role != "keyboard" && role != "accessibility") {
                    visibleAgain.getOrPut(id) { mutableSetOf() } += role
                }
            }
            storedRoles[role] = tags
            if (before != null) removed += (before - tags).size
        }
        // A single app may expose several enabled services. Compare the union per app so
        // service reordering cannot create alerts. The first gain is already in the role prompt.
        val capabilities = facts.services?.groupBy { it.appId }?.map { (id, services) ->
            active()
            val tag = session.tag("app", id)
            val abilities = services.flatMapTo(mutableSetOf()) { it.abilities }
            val before = old?.capabilities?.get(tag)
            if (!before.isNullOrEmpty() && abilities.isNotEmpty()) {
                val extra = abilities - before
                if (extra.isNotEmpty()) gained.getOrPut(id) { mutableSetOf() }.addAll(extra)
                if ((before - abilities).isNotEmpty()) removed++
            }
            tag to abilities
        }?.toMap()
        if (gained.isNotEmpty()) {
            val lines = gained.map { (id, access) -> "${vGuardAppId(id)} · ${access.joinToString(", ")}" }
            alerts += VGuardFinding("privilegeChange", "New special access", VGuardStatus.REVIEW,
                "Confirm these changes in Android settings.\n" + examples(lines), Settings.ACTION_SETTINGS)
        } else if (removed > 0) {
            alerts += VGuardFinding("privilegeRemoval", "Special access changed", VGuardStatus.INFO,
                "At least one previously reported role is no longer active or visible.", Settings.ACTION_SETTINGS)
        }
        if (visibleAgain.isNotEmpty()) {
            val lines = visibleAgain.map { (id, access) -> "${vGuardAppId(id)} · ${access.joinToString(", ")}" }
            alerts += VGuardFinding("accessAfterGap", "Check access after a gap", VGuardStatus.REVIEW,
                "Android reports this access again. It may have been active before the gap.\n" + examples(lines),
                Settings.ACTION_SETTINGS)
        }

        // Lightweight reads skip the installed-app pass and keep the last comparison point.
        val apps = when {
            permissions == null -> {
                if (old?.gaps?.contains("app permissions") == true) gaps += "app permissions"
                old?.apps
            }
            !permissions.complete -> {
                gaps += "app permissions"
                null
            }
            else -> compareApps(session, permissions.apps, old?.apps, storedRoles, alerts, active)
        }
        active()
        val current = facts.connection
        if (current == null) gaps += "network"
        else {
            if (current.proxy == null) gaps += "proxy"
            if (current.dns == null) gaps += "Private DNS"
            if (old != null) alerts += connectionChanges(old.connection, current)
        }
        if (old != null && (gaps - old.gaps).isNotEmpty()) {
            alerts += VGuardFinding("watchGap", "Some readings became unavailable", VGuardStatus.UNKNOWN,
                "Could not compare " + (gaps - old.gaps).joinToString(", ") + ". Scan again when available.")
        }
        return VGuardProbe(VGuardSnapshot(session, current, storedRoles, apps, gaps, capabilities, facts.secure), alerts)
    }

    private fun compareApps(
        session: VGuardSession,
        apps: Map<String, VGuardAppState>,
        old: Map<VGuardTag, VGuardAppState>?,
        roles: Map<String, Set<VGuardTag>>,
        alerts: MutableList<VGuardFinding>,
        active: () -> Unit,
    ): Map<VGuardTag, VGuardAppState> {
        val stored = mutableMapOf<VGuardTag, VGuardAppState>()
        val gains = mutableListOf<String>()
        val activeChanges = mutableListOf<String>()
        val privilegedUpdates = mutableListOf<String>()
        var lost = 0
        for ((id, app) in apps) {
            active()
            val tag = session.tag("app", id)
            stored[tag] = app
            if (old == null) continue
            val before = old[tag]
            val extra = app.grants - before?.grants.orEmpty()
            if (extra.isNotEmpty() && app.enabled) {
                gains += "${vGuardAppId(id)} · ${extra.sorted().joinToString(", ")}"
            }
            if (before != null && (before.grants - app.grants).isNotEmpty()) lost++
            val installedAgain = before != null && before.installed > 0 && app.installed > before.installed
            val updated = before != null && before.updated > 0 && app.updated > before.updated
            if (!app.builtIn && app.enabled && (installedAgain || updated)) {
                val special = roles.filterValues { tag in it }.keys
                if (special.isNotEmpty()) {
                    privilegedUpdates += "${vGuardAppId(id)} · ${special.joinToString(", ")}"
                }
            }
            val change = when {
                before == null -> "newly visible"
                before.enabled != app.enabled -> if (app.enabled) "enabled" else "disabled"
                installedAgain -> "installation changed"
                updated -> "updated"
                else -> null
            }
            if (change != null) activeChanges += "${vGuardAppId(id)} · $change"
        }
        if (old == null) return stored
        if (privilegedUpdates.isNotEmpty()) alerts += VGuardFinding("privilegedUpdate", "Apps with special access changed",
            VGuardStatus.REVIEW, "Android reports an update or installation change. Check that you still trust these downloaded apps.\n" +
                examples(privilegedUpdates), Settings.ACTION_APPLICATION_SETTINGS)
        if (gains.isNotEmpty()) alerts += VGuardFinding("grantChange", "Newly reported permissions",
            VGuardStatus.REVIEW, "Check these grants. New visibility or enabling an app can also explain this change.\n" +
                examples(gains), Settings.ACTION_PRIVACY_SETTINGS)
        val missing = old.keys.count { it !in stored }
        if (activeChanges.isNotEmpty() || missing > 0 || lost > 0) {
            alerts += VGuardFinding("packageChange", "App list or permissions changed", VGuardStatus.INFO,
                buildString {
                    if (missing > 0) append("No longer visible · $missing. ")
                    if (lost > 0) append("Apps with fewer grants · $lost. ")
                    if (activeChanges.isNotEmpty()) append("Run a full scan to check new and changed apps.\n${examples(activeChanges)}")
                }.trim(), Settings.ACTION_APPLICATION_SETTINGS)
        }
        return stored
    }

    private fun connectionChanges(old: VGuardConnection?, current: VGuardConnection): List<VGuardFinding> = buildList {
        fun changed(a: VGuardTag?, b: VGuardTag?) = a != null && b != null && a != b
        if (old != null && (old.link != current.link || changed(old.routeTag, current.routeTag))) {
            add(VGuardFinding("routeChange", "Network route changed", VGuardStatus.INFO,
                "Android switched Messenger’s default route. Moving between networks or reconnecting can cause this.",
                Settings.ACTION_WIRELESS_SETTINGS))
        }
        if (old != null && old.vpn != current.vpn) {
            val text = if (current.vpn) "Android now reports a VPN." else "Android no longer reports a VPN."
            add(VGuardFinding("vpnChange", "VPN route changed", VGuardStatus.REVIEW,
                "$text Check whether you expected this for Messenger.", Settings.ACTION_VPN_SETTINGS))
        }
        if (old?.proxy != null && current.proxy != null &&
            (old.proxy != current.proxy || changed(old.proxyTag, current.proxyTag))) {
            add(VGuardFinding("proxyChange", "Proxy changed", VGuardStatus.REVIEW,
                if (current.proxy) "A proxy appeared or its settings changed. Check whether it belongs to your network."
                else "The previous HTTP proxy is no longer reported. Check whether your network changed.",
                Settings.ACTION_WIRELESS_SETTINGS))
        }
        if (old?.dns != null && current.dns != null &&
            (old.dns != current.dns || changed(old.dnsTag, current.dnsTag))) {
            add(VGuardFinding("dnsChange", "Private DNS changed", VGuardStatus.REVIEW,
                "The Private DNS mode or named provider changed. Confirm your network settings.", Settings.ACTION_WIRELESS_SETTINGS))
        }
        // A gap cannot establish a change, but a currently weak link or portal still matters.
        if (!current.vpn && current.link == VGuardLink.WIFI && old?.wifi != current.wifi &&
            (current.wifi == VGuardWifi.OPEN || current.wifi == VGuardWifi.WEP)) {
            add(VGuardFinding("wifiChange", "Weak Wi-Fi protection", VGuardStatus.REVIEW,
                "The current Wi-Fi link is open or uses WEP. Prefer a trusted WPA2 or WPA3 network.", Settings.ACTION_WIFI_SETTINGS))
        }
        if (old?.portal != true && current.portal) {
            add(VGuardFinding("portalChange", "Network sign-in detected", VGuardStatus.REVIEW,
                "Check the network before entering details on a sign-in page.", Settings.ACTION_WIRELESS_SETTINGS))
        }
    }
}
