// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import java.security.MessageDigest

/** Local reference data, updated in signed releases. No app label, file contents or remote lookup. */
internal object VGuardIndicators {
    const val FILE = "vguard-indicators.txt"
    const val DIGEST = "d4819081660abcdb482dbf97b11a6128bcaf03b180877c1e80459d50995b6821"
    private const val ORIGIN = "Echap list · 20 Oct 2026"
    private val hex = "0123456789ABCDEF"
    private fun ByteArray.hexString() = buildString(size * 2) {
        for (b in this@hexString) {
            append(hex[(b.toInt() ushr 4) and 15])
            append(hex[b.toInt() and 15])
        }
    }

    internal class Rules(val packages: Set<String>, val fingerprints: Set<String>)

    internal fun load(data: ByteArray): Rules {
        require(data.size in 1..131072)
        require(MessageDigest.getInstance("SHA-256").digest(data).hexString().equals(DIGEST, ignoreCase = true))
        val rows = data.toString(Charsets.UTF_8).lineSequence().filterNot { it.startsWith('#') || it.isBlank() }
        val ids = mutableSetOf<String>()
        val certs = mutableSetOf<String>()
        for (row in rows) when {
            row.startsWith("P ") -> require(ids.add(row.drop(2)))
            row.startsWith("C ") -> require(certs.add(row.drop(2)))
            else -> error("Unknown rule type")
        }
        require(ids.size == 615 && certs.size == 473)
        return Rules(ids, certs)
    }

    // SHA-1 is the external list's legacy identifier format. Never used to establish trust.
    @Suppress("DEPRECATION")
    private fun fingerprints(pkg: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            val info = pkg.signingInfo ?: return emptySet()
            if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        } else pkg.signatures
        return signatures.orEmpty().mapTo(mutableSetOf()) {
            MessageDigest.getInstance("SHA-1").digest(it.toByteArray()).hexString()
        }
    }

    @Suppress("DEPRECATION")
    fun check(context: Context, visible: Set<String>?, active: () -> Unit = {}): List<VGuardFinding> {
        active()
        val list = try { VGuardFeed.local(context) }
            catch (e: java.util.concurrent.CancellationException) { throw e }
            catch (_: Exception) { return unavailable() }
        if (visible.isNullOrEmpty()) return unavailable()
        val rules = list.rules
        val matchedCerts = mutableSetOf<String>()
        val checked = mutableSetOf<String>()
        try {
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                else PackageManager.GET_SIGNATURES
            active()
            for (pkg in context.packageManager.getInstalledPackages(flags)) {
                active()
                val id = pkg.packageName ?: continue
                if (id !in visible) continue
                val prints = try { fingerprints(pkg) }
                    catch (e: java.util.concurrent.CancellationException) { throw e }
                    catch (_: Exception) { continue }
                if (prints.isEmpty()) continue
                checked.add(id)
                if (prints.any { it in rules.fingerprints }) matchedCerts.add(id)
            }
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // Keep package matches even when the OS refuses access to the signing information.
        }
        active()
        val rows = results(visible, rules.packages, matchedCerts, checked.size, list.label)
        return if (list.current(VGuardFeed.today())) rows else rows + VGuardFinding(
            "historical", "Reference freshness", VGuardStatus.UNKNOWN,
            "Only a historical list was available. Check the phone date and update the list.")
    }

    private fun unavailable() = listOf(VGuardFinding("indicators", "Stalkerware indicators",
        VGuardStatus.UNKNOWN, "The app list or the bundled reference data was unavailable. Try again after updating Messenger."))

    internal fun results(visible: Set<String>, ids: Set<String>, certificateHits: Set<String>, checked: Int, origin: String = ORIGIN): List<VGuardFinding> {
        if (visible.isEmpty()) return unavailable()
        val names = visible.intersect(ids)
        val certificates = visible.intersect(certificateHits)
        val hits = (names + certificates).sorted()
        return buildList {
            add(VGuardFinding("indicators", "Stalkerware indicators", when {
                hits.isNotEmpty() -> VGuardStatus.REVIEW
                checked != visible.size -> VGuardStatus.UNKNOWN
                else -> VGuardStatus.OK
            }, buildString {
                append("$origin\n")
                append("Visible app IDs checked · ${visible.size}\nSigning records checked · $checked of ${visible.size}\n")
                if (hits.isEmpty()) {
                    append("No match in the data checked. New, hidden or modified spyware can be missed.")
                } else {
                    append("Possible matches · ${hits.size}. An identifier can be reused. This does not confirm monitoring.\n")
                    for (id in hits.take(12)) {
                        val what = when {
                            id in names && id in certificates -> "ID and signing record"
                            id in names -> "app ID"
                            else -> "signing record"
                        }
                        append("\n${vGuardAppId(id)} · $what")
                    }
                    if (hits.size > 12) append("\nAnd ${hits.size - 12} more.")
                    append("\n\nIf changing access could alert someone, use another trusted device to get help before making changes.")
                }
            }, Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS))
            if (hits.isNotEmpty() && checked != visible.size) add(VGuardFinding(
                "signing-coverage", "Missing signing records", VGuardStatus.UNKNOWN,
                "Android did not return all signing records. The list of matches may be incomplete."))
        }
    }
}
