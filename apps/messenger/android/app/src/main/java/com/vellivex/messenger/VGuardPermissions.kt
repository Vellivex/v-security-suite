// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.Manifest.permission
import android.content.pm.PackageInfo
import android.provider.Settings

/**
 * The Android permission grant bit is distinct from a declaration, actual use or a successful
 * read. App ops, GrapheneOS scopes and enterprise policy can impose further restrictions.
 * The raw map belongs only to one scan. Comparisons use session tags and never persist.
 */
internal class VGuardPermissions(private val legacyLocation: Boolean = false) {
    // Before Android 10, location access had no separate background permission.
    // Newer permission names are compared as data only on platforms that declare them.
    private val location = if (legacyLocation) permission.ACCESS_COARSE_LOCATION else "android.permission.ACCESS_BACKGROUND_LOCATION"
    private val grants = linkedMapOf(
        permission.CAMERA to "camera",
        permission.RECORD_AUDIO to "microphone",
        location to if (legacyLocation) "location (no separate background grant)" else "background location",
        permission.READ_SMS to "SMS",
        permission.READ_CALL_LOG to "call history",
        permission.READ_CONTACTS to "contacts",
    )
    private val counts = grants.keys.associateWith { 0 }.toMutableMap()
    private var checked = 0
    private var missing = 0
    private var combinations = 0
    private val examples = mutableListOf<String>()
    private val observed = mutableMapOf<String, VGuardAppState>()
    internal val apps: Map<String, VGuardAppState> get() = observed
    internal val complete: Boolean get() = missing == 0 && checked > 0

    fun incomplete() {
        missing++
    }

    fun inspect(
        appId: String, requested: Array<String>?, flags: IntArray?, preinstalled: Boolean,
        enabled: Boolean = true, installed: Long = 0L, updated: Long = 0L,
    ) {
        if (!enabled) {
            observed[appId] = VGuardAppState(emptySet(), preinstalled, enabled, installed, updated)
            return
        }
        if ((requested?.size ?: 0) != (flags?.size ?: 0)) {
            incomplete()
            return
        }
        checked++
        val granted = mutableSetOf<String>()
        requested?.forEachIndexed { index, name ->
            val capability = if (legacyLocation && name == permission.ACCESS_FINE_LOCATION) location else name
            if (capability in counts && flags != null && flags[index] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0) {
                granted.add(capability)
            }
        }
        val labels = granted.mapTo(mutableSetOf()) { grants.getValue(it) }
        observed[appId] = VGuardAppState(labels, preinstalled, enabled, installed, updated)
        for (name in granted) counts[name] = counts.getValue(name) + 1

        // Include platform packages in the totals. Do not flag the stock dialler and core
        // services as suspicious simply because they handle calls and messages.
        if (preinstalled) return
        val canRecord = permission.RECORD_AUDIO in granted || permission.CAMERA in granted
        val backgroundLocation = location in granted
        val phoneHistory = permission.READ_CALL_LOG in granted
        val messages = permission.READ_SMS in granted
        if (!(canRecord && (backgroundLocation || phoneHistory || messages) || phoneHistory && messages)) return
        combinations++
        if (examples.size < 3) {
            val capabilities = grants.filterKeys { it in granted }.values.joinToString(", ")
            examples += "${vGuardAppId(appId)} · $capabilities"
        }
    }

    fun findings(): List<VGuardFinding> {
        val action = Settings.ACTION_PRIVACY_SETTINGS
        val status = if (checked == 0 || missing > 0) VGuardStatus.UNKNOWN else VGuardStatus.INFO
        val summary = if (checked == 0) "Android did not return usable permission data. Check Permission manager."
        else buildString {
            append("Visible enabled packages checked · $checked. ")
            if (missing > 0) append("Missing permission data · $missing. ")
            append("Grants reported, including system apps. Access can be restricted further. This does not show use.\n")
            append(grants.entries.joinToString(" · ") { (name, label) -> "$label ${counts.getValue(name)}" })
        }
        val results = mutableListOf(VGuardFinding("permissions", "Sensitive permissions", status, summary, action))
        if (combinations > 0) {
            val detail = "Downloaded apps with overlapping permissions · $combinations. " +
                "Legitimate apps can need these. Review unexpected grants in Permission manager.\n" +
                examples.joinToString("\n") + if (combinations > examples.size) "\nAnd ${combinations - examples.size} more." else ""
            results += VGuardFinding("combinations", "Permissions to review", VGuardStatus.REVIEW, detail, action)
        }
        return results
    }
}
