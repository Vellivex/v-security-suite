// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.Manifest.permission
import android.content.pm.PackageInfo
import java.time.LocalDate
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VGuardReviewTest {
    @Test fun keystoreCheckDistinguishesHardwareSoftwareAndUnknown() {
        for (level in SessionKeyProtection.entries) {
            val row = VGuardReview.sessionProtection(level)
            val expected = when (level) {
                SessionKeyProtection.StrongBox, SessionKeyProtection.TrustedEnvironment, SessionKeyProtection.Hardware -> VGuardStatus.OK
                SessionKeyProtection.Software -> VGuardStatus.REVIEW
                SessionKeyProtection.Unknown -> VGuardStatus.UNKNOWN
            }
            assertEquals(expected, row.status)
            assertEquals("sessionKey", row.id)
            assertEquals(level == SessionKeyProtection.StrongBox, "StrongBox" in row.detail)
            assertTrue("only" in row.detail)
        }
    }

    private val today = LocalDate.of(2026, 12, 25)
    private val wifi = VGuardConnection(false, false, true, VGuardLink.WIFI, VGuardWifi.SAE, VGuardDns.NAMED, false)
    private val grant = PackageInfo.REQUESTED_PERMISSION_GRANTED
    private val basic = VGuardObservations(
        secure = true, patch = today.toString(), services = emptyList(), listeners = emptySet(),
        admins = emptySet(), keyboard = "test.keyboard", connection = wifi,
    )

    private fun review(facts: VGuardObservations = basic, previous: VGuardReport? = null) =
        VGuardReview.evaluate(facts, today, previous)

    private fun VGuardReport.find(id: String) = findings.single { it.id == id }
    private fun VGuardReport.status(id: String) = find(id).status

    @Test fun unavailableInputsNeverShowSuccess() {
        val report = review(VGuardObservations())
        assertEquals(13, report.findings.size)
        assertEquals(report.findings.size, report.findings.distinctBy { it.id }.size)
        report.findings.forEach {
            assertEquals(it.id, VGuardStatus.UNKNOWN, it.status)
            assertTrue(it.detail.isNotBlank())
        }
    }

    @Test fun ordinaryConfigurationStillNeedsManualChecks() {
        val report = review()
        assertTrue(report.findings.none { it.status == VGuardStatus.REVIEW })
        assertEquals(VGuardStatus.UNKNOWN, report.status("integrity"))
        assertEquals(VGuardStatus.UNKNOWN, report.status("overlays"))
        assertNotNull(report.find("overlays").settingsAction)
        assertTrue(report.find("integrity").detail.contains("GrapheneOS"))
        assertTrue(report.findings.none { "safe" in it.detail || "spyware free" in it.detail })
    }

    @Test fun disablingDeviceLockIsActionable() {
        assertEquals(VGuardStatus.OK, review().status("lock"))
        val finding = review(basic.copy(secure = false)).find("lock")
        assertEquals(VGuardStatus.REVIEW, finding.status)
        assertNotNull(finding.settingsAction)
    }

    @Test fun patchThresholdUsesPhoneDateAndDoesNotClaimLatest() {
        val boundary = review(basic.copy(patch = today.minusDays(90).toString())).find("patch")
        assertEquals(VGuardStatus.INFO, boundary.status)
        assertTrue(boundary.detail.contains("not checked"))
        assertEquals(VGuardStatus.REVIEW, review(basic.copy(patch = today.minusDays(91).toString())).status("patch"))
    }

    @Test fun invalidOrFuturePatchLevelDoesNotPass() {
        listOf(null, "", "unavailable", "2010-01-01", "2026-02-29", "2026-12-26").forEach {
            assertEquals(VGuardStatus.UNKNOWN, review(basic.copy(patch = it)).status("patch"))
        }
    }

    @Test fun enabledAssistiveToolsAreNotLabeledMalware() {
        val service = VGuardAccessService("test.reader", setOf("gestures", "screen content"))
        val item = review(basic.copy(services = listOf(service))).find("accessibility")
        assertEquals(VGuardStatus.REVIEW, item.status)
        assertTrue("test.reader" in item.detail && "gestures" in item.detail)
        assertTrue("legitimate" in item.detail)
        val limited = service.copy(abilities = emptySet())
        assertEquals(VGuardStatus.INFO, review(basic.copy(services = listOf(limited))).status("accessibility"))
    }

    @Test fun listenersAndAdminsHaveActionableAccessReviews() {
        val report = review(basic.copy(admins = setOf("test.management"), listeners = setOf("test.watch")))
        assertEquals(VGuardStatus.REVIEW, report.status("admins"))
        assertEquals(VGuardStatus.REVIEW, report.status("notifications"))
        assertTrue("test.management" in report.find("admins").detail)
        assertTrue("test.watch" in report.find("notifications").detail)
        assertEquals(VGuardStatus.INFO, report.status("keyboard"))
    }

    @Test fun rejectUntrustedFormattingBoundExamplesAndRedactDebugStrings() {
        val report = review(basic.copy(keyboard = "test.bad\n\u202Efake"))
        assertFalse(report.find("keyboard").detail.contains("fake"))
        assertFalse(report.find("keyboard").detail.contains('\n'))
        assertTrue(vGuardAppId("a".repeat(450)).length <= 96)
        assertTrue(vGuardExamples((1..10).map { "app.$it" }).contains("7 more"))
        assertFalse("test.keyboard" in review().toString())
        assertFalse("test.keyboard" in review().find("keyboard").toString())
    }

    @Test fun disabledConnectivityValidationIsNotAThreatVerdict() {
        val result = review(basic.copy(connection = wifi.copy(validated = false)))
        assertEquals(VGuardStatus.UNKNOWN, result.status("network"))
        assertEquals(VGuardStatus.INFO, result.status("wifi"))
        val portal = review(basic.copy(connection = wifi.copy(portal = true, validated = false)))
        assertEquals(VGuardStatus.REVIEW, portal.status("network"))
    }

    @Test fun openAndLegacyWifiRequireReview() {
        VGuardWifi.entries.forEach { kind ->
            val result = review(basic.copy(connection = wifi.copy(wifi = kind)))
            val expected = if (kind == VGuardWifi.OPEN || kind == VGuardWifi.WEP) VGuardStatus.REVIEW else VGuardStatus.INFO
            assertEquals(kind.name, expected, result.status("wifi"))
        }
        assertEquals(VGuardStatus.UNKNOWN, review(basic.copy(connection = wifi.copy(wifi = null))).status("wifi"))
    }

    @Test fun cellularDoesNotReportWifiProtection() {
        val report = review(basic.copy(connection = wifi.copy(link = VGuardLink.MOBILE)))
        assertTrue("Wi-Fi was not checked" in report.find("wifi").detail)
        assertTrue("different routes" in report.find("vpn").detail)
    }

    @Test fun vpnIsScopedToMessengerAndDoesNotCertifyUnderlyingWifi() {
        val report = review(basic.copy(connection = wifi.copy(vpn = true)))
        assertEquals(VGuardStatus.INFO, report.status("vpn"))
        assertTrue("without hiding" in report.find("vpn").detail)
        assertEquals(VGuardStatus.UNKNOWN, report.status("wifi"))
    }

    @Test fun newProxyAndChangedPrivateDnsAndVpnAreHighlightedOnlyWhenComparable() {
        val before = review()
        val changed = basic.copy(connection = wifi.copy(vpn = true, dns = VGuardDns.INACTIVE, proxy = true))
        val now = review(changed, before)
        for (id in listOf("dns", "vpn", "proxy")) {
            assertEquals(VGuardStatus.REVIEW, now.status(id))
            assertTrue(now.find(id).detail.startsWith("Changed"))
        }
        assertEquals(VGuardStatus.REVIEW, review(changed).status("proxy"))
        val same = review(changed, now)
        assertEquals(VGuardStatus.INFO, same.status("dns"))
        assertEquals(VGuardStatus.INFO, same.status("vpn"))
        assertTrue(same.findings.none { it.detail.startsWith("Changed") })
    }

    @Test fun missingNetworkFieldsAreNeverGuessedOrReused() {
        val previous = review()
        val restricted = review(basic.copy(connection = wifi.copy(proxy = null, dns = null)), previous)
        listOf("proxy", "dns").forEach { assertEquals(VGuardStatus.UNKNOWN, restricted.status(it)) }
        val lost = review(basic.copy(connection = null), previous)
        assertTrue(lost.findings.none { it.detail.startsWith("Changed") })
        listOf("network", "wifi", "vpn", "proxy", "dns").forEach { assertEquals(VGuardStatus.UNKNOWN, lost.status(it)) }
    }

    @Test fun legacyLocationCountsFineAndCoarseOnlyOnce() {
        val grants = VGuardPermissions(legacyLocation = true)
        grants.inspect("test.one", arrayOf(permission.CAMERA, permission.ACCESS_COARSE_LOCATION, permission.ACCESS_FINE_LOCATION),
            intArrayOf(grant, grant, grant), false)
        val rows = grants.findings()
        assertTrue("location (no separate background grant) 1" in rows.first().detail)
        assertEquals(VGuardStatus.REVIEW, rows.last().status)
    }

    @Test fun modernLocationDoesNotEquateForegroundAccessWithBackgroundAccess() {
        val grants = VGuardPermissions(legacyLocation = false)
        grants.inspect("test.foreground", arrayOf(permission.CAMERA, permission.ACCESS_FINE_LOCATION),
            intArrayOf(grant, grant), false)
        assertTrue("background location 0" in grants.findings().single().detail)
        grants.inspect("test.background", arrayOf(permission.RECORD_AUDIO, "android.permission.ACCESS_BACKGROUND_LOCATION"),
            intArrayOf(grant, grant), false)
        val rows = grants.findings()
        assertTrue("background location 1" in rows.first().detail)
        assertTrue("test.background" in rows.last().detail)
        assertFalse("test.foreground" in rows.last().detail)
    }

    @Test fun declaredPermissionsAreNotCountedAsGrants() {
        val grants = VGuardPermissions()
        grants.inspect("test.one", arrayOf(permission.CAMERA, permission.READ_SMS), intArrayOf(0, grant), false)
        val summary = grants.findings().single()
        assertTrue("camera 0" in summary.detail && "SMS 1" in summary.detail)
        assertFalse("test.one" in summary.detail)
        assertEquals(VGuardStatus.INFO, summary.status)
    }

    @Test fun permissionsUseGrantBitAndUniquePackagesPerCapability() {
        val grants = VGuardPermissions()
        grants.inspect("test.one", arrayOf(permission.CAMERA, permission.CAMERA, permission.READ_CALL_LOG),
            intArrayOf(grant, grant, grant or 8), false)
        val items = grants.findings()
        assertTrue("camera 1" in items.first().detail)
        assertTrue("call history 1" in items.first().detail)
        assertTrue("test.one" in items.last().detail)
        assertEquals(VGuardStatus.REVIEW, items.last().status)
    }

    @Test fun screenOnlyRelevantCombinationsWithBoundedOutput() {
        val grants = VGuardPermissions()
        grants.inspect("test.system", arrayOf(permission.READ_CALL_LOG, permission.READ_SMS), intArrayOf(grant, grant), true)
        grants.inspect("test.video", arrayOf(permission.CAMERA, permission.RECORD_AUDIO), intArrayOf(grant, grant), false)
        assertEquals(1, grants.findings().size)
        (1..6).forEach {
            grants.inspect("test.app$it", arrayOf(permission.RECORD_AUDIO, permission.ACCESS_BACKGROUND_LOCATION),
                intArrayOf(grant, grant), false)
        }
        val summary = grants.findings().first()
        assertTrue("camera 1" in summary.detail && "call history 1" in summary.detail)
        val combinations = grants.findings().last()
        assertTrue("test.app1" in combinations.detail && "3 more" in combinations.detail)
        assertFalse("test.app4" in combinations.detail || "test.system" in combinations.detail)
    }

    @Test fun absentAndPartialPermissionsCannotPass() {
        val grants = VGuardPermissions()
        assertEquals(VGuardStatus.UNKNOWN, grants.findings().single().status)
        grants.inspect("test.none", null, null, false)
        grants.inspect("test.partial", arrayOf(permission.CAMERA, permission.RECORD_AUDIO), intArrayOf(grant), false)
        grants.inspect("test.missing", arrayOf(permission.CAMERA), null, false)
        val summary = grants.findings().single()
        assertEquals(VGuardStatus.UNKNOWN, summary.status)
        assertTrue("Missing permission data · 2" in summary.detail && "camera 0" in summary.detail)
    }

    @Test fun failedOrMissingIndicatorCheckExplicitlyUnknown() {
        val failed = VGuardScanner.indicatorChecks(setOf("test.app")) { throw SecurityException("private error") }
        assertEquals(VGuardStatus.UNKNOWN, failed.single().status)
        assertFalse("private error" in failed.single().detail)
        assertEquals(VGuardStatus.UNKNOWN, VGuardScanner.indicatorChecks(null, null).single().status)
        assertEquals(VGuardStatus.UNKNOWN, VGuardScanner.indicatorChecks(emptySet()) { emptyList() }.single().status)
    }

    @Test fun indicatorCallbacksReceiveNullForUnavailableCatalogueAndKeepExistingResults() {
        val known = VGuardFinding("fixture", "Fictional", VGuardStatus.REVIEW, "Synthetic")
        var called = false
        val output = VGuardScanner.indicatorChecks(null) { ids ->
            called = true
            assertEquals(null, ids)
            listOf(known)
        }
        assertTrue(called)
        assertEquals(listOf(known), output)
        assertEquals(known, VGuardReview.evaluate(basic, today, additional = output).find("fixture"))
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNeverTurnedIntoAnUnknownResult() {
        VGuardScanner.indicatorChecks(null) { throw CancellationException() }
    }
}
