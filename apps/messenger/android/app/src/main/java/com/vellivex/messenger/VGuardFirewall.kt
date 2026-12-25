// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

/**
 * The proposal never touches an active VPN. It is an editable list of full Android identities
 * at a point in time. No guessed identity, implicit block of a later install or background scan.
 */
internal class GuardAppIdentity(
    val uid: Int, val label: String, val packages: Set<String>, val internet: Boolean,
    val downloaded: Boolean, val manualOnly: Boolean, val installed: Long,
) {
    fun proposed() = packages.isNotEmpty() && downloaded && internet && !manualOnly
    fun isNew(since: Long, now: Long) = internet && since > 0 && since < installed && installed <= now
    fun matches(text: String) = label.contains(text, ignoreCase = true) ||
        packages.any { it.contains(text, ignoreCase = true) }
}

internal enum class GuardFilter(val title: String) {
    All("All"), Internet("Internet"), Recent("New"), Selected("Selected"),
}

internal object VGuardFirewall {
    const val WEEK = 7L * 86_400_000L

    fun visible(app: GuardAppIdentity, filter: GuardFilter, selected: Set<String>, since: Long, now: Long) =
        when (filter) {
            GuardFilter.All -> true
            GuardFilter.Internet -> app.internet
            GuardFilter.Recent -> app.isNew(since, now)
            GuardFilter.Selected -> selected.containsAll(app.packages)
        }

    fun proposal(apps: List<GuardAppIdentity>): Set<String> =
        apps.filter { it.proposed() }.flatMapTo(mutableSetOf()) { it.packages }

    // Ignore missing apps and incomplete shared UIDs. Never expand a stale selection silently.
    fun complete(apps: List<GuardAppIdentity>, packages: Set<String>): Set<String> =
        apps.filter { packages.containsAll(it.packages) }.flatMapTo(mutableSetOf()) { it.packages }

    fun interrupted(expected: Boolean, phase: String) =
        expected && phase != "ACTIVE"

    fun alertText(phase: String, expected: Boolean, count: Int, packets: Long, bytes: Long): String = when {
        phase == "STARTING" && expected -> "App firewall starting. Blocking is unconfirmed."
        interrupted(expected, phase) ->
            "App firewall interrupted. Selected apps may be online. Review and restart blocking."
        phase == "ACTIVE" && expected && count > 0 ->
            "App firewall on · $count selected · $packets packets dropped · $bytes bytes"
        else -> "App firewall off. Scanning alone does not block connections."
    }

    fun reviewSince(lastReview: Long, now: Long) =
        if (lastReview in 1L..now) lastReview else (now - WEEK).coerceAtLeast(1L)

    fun label(value: String) = value.take(80).filterNot { it.isISOControl() ||
        Character.getType(it) == Character.FORMAT.toInt() }.trim()

    fun genericAlert(reason: String) = when (reason) {
        "new" -> "An app was installed. Review network access in Messenger."
        else -> "App blocking stopped. Open Messenger to review."
    }
}

/** Only counters already exposed by Android. A reset or unavailable counter is never zero traffic. */
internal data class GuardTraffic(val total: Long, val messenger: Long) {
    fun since(start: GuardTraffic): Pair<Long?, Long?> = difference(start.total, total) to
        difference(start.messenger, messenger)

    private fun difference(start: Long, end: Long): Long? =
        if (start < 0 || end < start) null else end - start
}
