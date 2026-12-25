// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.Manifest.permission
import android.content.pm.PackageInfo
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VGuardWatchTest {
    private val session = VGuardSession()
    private val wifi = VGuardConnection(false, false, true, VGuardLink.WIFI, VGuardWifi.SAE,
        VGuardDns.NAMED, true, session.tag("network", "test-wifi"),
        session.tag("dns", "resolver.invalid"), session.tag("proxy", "one.invalid"))
    private val basic = VGuardObservations(true, "2026-12-01", emptyList(), emptySet(), emptySet(), "test.keyboard", wifi)
    private val now = 1_800_000_000_000L
    private val grant = PackageInfo.REQUESTED_PERMISSION_GRANTED

    private fun permissions(vararg names: String, updated: Long = 20L, enabled: Boolean = true) =
        VGuardPermissions().apply {
            inspect("test.one", names.toList().toTypedArray(), IntArray(names.size) { grant }, false,
                enabled, installed = 10L, updated = updated)
        }

    private fun first() = VGuardWatch.compare(session, basic, permissions(), null).state
    private fun VGuardProbe.change(id: String) = changes.single { it.id == id }

    @Test fun comparisonTagsAreSessionBoundWithNoHostInOutput() {
        val tag = session.tag("proxy", "secret.invalid", "101")
        assertEquals(tag, session.tag("proxy", "secret.invalid", "101"))
        assertNotEquals(tag, session.tag("proxy", "secret.invalid1", "01"))
        assertNotEquals(tag, session.tag("dns", "secret.invalid", "101"))
        assertNotEquals(tag, VGuardSession().tag("proxy", "secret.invalid", "101"))
        assertFalse("secret" in tag.toString())
        assertFalse("test." in first().toString())
        assertFalse("invalid" in wifi.toString())
    }

    @Test fun firstReadingAndUnchangedDataProduceNoAlert() {
        assertTrue(VGuardWatch.compare(session, basic, permissions(), null).changes.isEmpty())
        assertTrue(VGuardWatch.compare(session, basic, permissions(), first()).changes.isEmpty())
    }

    @Test fun separateSessionsNeverCompare() {
        val other = VGuardSession()
        val probe = VGuardWatch.compare(other, basic.copy(listeners = setOf("test.watch")),
            permissions(permission.READ_SMS), first())
        assertTrue(probe.changes.isEmpty())
    }

    @Test fun lossOfScreenLockWarnsOnceAndRestoringItDoesNotEraseTheWarning() {
        val insecure = basic.copy(secure = false)
        val lost = VGuardWatch.compare(session, insecure, null, first())
        assertEquals(VGuardStatus.REVIEW, lost.change("lockChange").status)
        assertTrue(VGuardWatch.compare(session, insecure, null, lost.state).changes.isEmpty())
        val secured = VGuardWatch.compare(session, basic, null, lost.state)
        assertEquals(VGuardStatus.INFO, secured.change("lockChange").status)
        val history = VGuardHistory().append("10:00", lost.changes).append("10:01", secured.changes)
        assertEquals(VGuardStatus.REVIEW, history.events.last().finding.status)
        assertTrue(VGuardWatch.compare(VGuardSession(), insecure, null, secured.state).changes.isEmpty())
    }

    @Test fun unreadableScreenLockIsAGapAndFirstReadableInsecureStateNeedsReview() {
        val missing = basic.copy(secure = null)
        val gap = VGuardWatch.compare(session, missing, null, first())
        assertEquals(VGuardStatus.UNKNOWN, gap.changes.single().status)
        assertTrue("screen lock" in gap.change("watchGap").detail)
        assertTrue(VGuardWatch.compare(session, missing, null, gap.state).changes.isEmpty())
        assertTrue(VGuardWatch.compare(session, basic, null, gap.state).changes.isEmpty())
        val unsafe = VGuardWatch.compare(session, basic.copy(secure = false), null, gap.state)
        assertEquals(VGuardStatus.REVIEW, unsafe.change("lockChange").status)
        assertFalse("screen lock" in unsafe.state.gaps)
    }

    @Test fun recoveredRoleDataShowsCurrentSensitiveAccessWithoutClaimingANewGrant() {
        val missing = basic.copy(services = null, listeners = null, admins = null, keyboard = null)
        val gap = VGuardWatch.compare(session, missing, null, first())
        val current = basic.copy(services = listOf(VGuardAccessService("test.reader", setOf("gestures"))),
            listeners = setOf("test.reader"), admins = setOf("test.admin"))
        val recovered = VGuardWatch.compare(session, current, null, gap.state)
        val finding = recovered.changes.single()
        assertEquals("accessAfterGap", finding.id)
        assertEquals(VGuardStatus.REVIEW, finding.status)
        assertTrue("test.admin" in finding.detail && "screen access" in finding.detail && "notifications" in finding.detail)
        assertFalse("keyboard" in finding.detail)
        assertTrue(VGuardWatch.compare(session, current, null, recovered.state).changes.isEmpty())
        assertTrue(VGuardWatch.compare(session, basic, null, gap.state).changes.isEmpty())
    }

    @Test fun updatingOrReinstallingAPrivilegedAppWarnsEvenWithUnchangedPermissions() {
        val facts = basic.copy(keyboard = "test.one", listeners = setOf("test.one"))
        val original = VGuardWatch.compare(session, facts, permissions(), null)
        val compact = VGuardWatch.compare(session, facts, null, original.state)
        val updated = VGuardWatch.compare(session, facts, permissions(updated = now), compact.state)
        val alert = updated.change("privilegedUpdate")
        assertEquals(VGuardStatus.REVIEW, alert.status)
        assertTrue("test.one" in alert.detail && "keyboard" in alert.detail && "notifications" in alert.detail)
        assertFalse("test.one" in alert.toString())
        assertTrue(VGuardWatch.compare(session, facts, permissions(updated = now), updated.state).changes.isEmpty())
        val reinstalled = VGuardPermissions().apply {
            inspect("test.one", null, null, false, installed = now, updated = now)
        }
        val next = VGuardWatch.compare(session, facts, reinstalled, updated.state)
        assertEquals(VGuardStatus.REVIEW, next.change("privilegedUpdate").status)
    }

    @Test fun privilegedUpdateNeedsAnEnabledDownloadedAppAndComparableDatesAndRole() {
        val facts = basic.copy(keyboard = "test.one")
        val start = VGuardWatch.compare(session, facts, permissions(), null).state
        fun shouldSkip(next: VGuardPermissions, observed: VGuardObservations = facts) {
            val sample = VGuardWatch.compare(session, observed, next, start)
            assertTrue(sample.changes.none { it.id == "privilegedUpdate" })
        }
        shouldSkip(permissions(updated = 0))
        shouldSkip(permissions(updated = now), basic)
        shouldSkip(permissions(updated = now), facts.copy(keyboard = null))
        shouldSkip(permissions(updated = now).apply { incomplete() })
        shouldSkip(VGuardPermissions().apply { inspect("test.one", null, null, true, updated = now) })
        shouldSkip(permissions(updated = now, enabled = false).apply { inspect("test.second", null, null, false) })
    }

    @Test fun newGrantsRemainDetectableAcrossLightReads() {
        val light = VGuardWatch.compare(session, basic, null, first())
        assertTrue(light.changes.isEmpty())
        val full = VGuardWatch.compare(session, basic, permissions(permission.RECORD_AUDIO), light.state)
        assertTrue("microphone" in full.change("grantChange").detail)
        assertEquals(VGuardStatus.REVIEW, full.change("grantChange").status)
        val same = VGuardWatch.compare(session, basic, permissions(permission.RECORD_AUDIO), full.state)
        assertTrue(same.changes.isEmpty())
        val revoked = VGuardWatch.compare(session, basic, permissions(), same.state)
        assertEquals(VGuardStatus.INFO, revoked.change("packageChange").status)
    }

    @Test fun appChangesDistinguishEnableDisableUpdateAndLossOfVisibility() {
        val full = VGuardWatch.compare(session, basic, permissions(enabled = false).also {
            it.inspect("test.two", null, null, false)
        }, first())
        assertTrue("disabled" in full.change("packageChange").detail)
        assertTrue("newly visible" in full.change("packageChange").detail)
        val enabled = VGuardWatch.compare(session, basic, permissions(), full.state)
        assertTrue("enabled" in enabled.change("packageChange").detail)
        assertTrue("No longer visible" in enabled.change("packageChange").detail)
        val updated = VGuardWatch.compare(session, basic, permissions(updated = now), enabled.state)
        assertTrue("updated" in updated.change("packageChange").detail)
    }

    @Test fun incompleteGrantsWarnOnceAndCannotInventChanges() {
        val partial = permissions().apply { incomplete() }
        val missing = VGuardWatch.compare(session, basic, partial, first())
        assertEquals(VGuardStatus.UNKNOWN, missing.change("watchGap").status)
        assertTrue("app permissions" in missing.state.gaps)
        val light = VGuardWatch.compare(session, basic, null, missing.state)
        assertTrue("app permissions" in light.state.gaps)
        assertTrue(VGuardWatch.compare(session, basic, partial, light.state).changes.isEmpty())
        assertTrue(VGuardWatch.compare(session, basic, permissions(permission.CAMERA), light.state).changes.isEmpty())
    }

    @Test fun newlyEnabledPrivilegedServicesAreNamedAndSubsequentChangesFlagged() {
        val changed = basic.copy(services = listOf(VGuardAccessService("test.reader", setOf("gestures"))),
            listeners = setOf("test.watch"), admins = setOf("test.control"), keyboard = "test.keyboard2")
        val extra = VGuardWatch.compare(session, changed, null, first())
        val finding = extra.change("privilegeChange")
        assertTrue("test.reader" in finding.detail && "test.watch" in finding.detail)
        assertTrue("1 more" in finding.detail)
        val reverted = VGuardWatch.compare(session, basic, null, extra.state)
        assertTrue("test.keyboard" in reverted.change("privilegeChange").detail)
        val temporary = VGuardWatch.compare(session, basic.copy(listeners = setOf("test.watch")), null, first())
        val removal = VGuardWatch.compare(session, basic, null, temporary.state)
        assertEquals(VGuardStatus.INFO, removal.change("privilegeRemoval").status)
    }

    @Test fun serviceGainingAdditionalSensitiveAccessIsFlagged() {
        val limited = basic.copy(services = listOf(VGuardAccessService("test.reader", emptySet())))
        val old = VGuardWatch.compare(session, limited, null, null)
        val more = limited.copy(services = listOf(VGuardAccessService("test.reader", setOf("gestures"))))
        val next = VGuardWatch.compare(session, more, null, old.state)
        assertTrue("screen access" in next.change("privilegeChange").detail)
    }

    @Test fun existingReaderCanGainScreenshotAccessWithoutChangingItsRole() {
        val reader = VGuardAccessService("test.reader", setOf("screen content"))
        val other = VGuardAccessService("test.reader", setOf("key filtering"))
        val old = VGuardWatch.compare(session, basic.copy(services = listOf(reader, other)), null, null)
        val repeat = VGuardWatch.compare(session, basic.copy(services = listOf(other, reader)), null, old.state)
        assertTrue(repeat.changes.isEmpty())
        val changed = reader.copy(abilities = reader.abilities + "screenshots")
        val read = basic.copy(services = listOf(other, changed, reader))
        val next = VGuardWatch.compare(session, read, null, repeat.state)
        val alert = next.changes.single()
        assertEquals("privilegeChange", alert.id)
        assertEquals(VGuardStatus.REVIEW, alert.status)
        assertTrue("screenshots" in alert.detail && "screen content" !in alert.detail)
        assertTrue(VGuardWatch.compare(session, read, null, next.state).changes.isEmpty())
    }

    @Test fun firstAvailableReadingAfterAGapWarnsAboutWeakWifiAndAPortal() {
        val lost = VGuardWatch.compare(session, basic.copy(connection = null), null, first())
        val weak = basic.copy(connection = wifi.copy(portal = true, wifi = VGuardWifi.OPEN))
        val recovered = VGuardWatch.compare(session, weak, null, lost.state)
        assertEquals(VGuardStatus.REVIEW, recovered.change("wifiChange").status)
        assertEquals(VGuardStatus.REVIEW, recovered.change("portalChange").status)
        assertTrue(recovered.changes.none { it.id == "proxyChange" || it.id == "vpnChange" })
        assertTrue(VGuardWatch.compare(session, weak, null, recovered.state).changes.isEmpty())
    }

    @Test fun aClosedScreenAbortsWorkersBeforeAnyReadOrFollowingStage() = runBlocking {
        var open = false
        var reads = 0
        val before = runCatching { vGuardRead({ open }) { reads++ } }
        assertTrue(before.exceptionOrNull() is CancellationException)
        assertEquals(0, reads)
        open = true
        val interrupted = runCatching {
            vGuardRead({ open }) { active ->
                reads++
                open = false
                active()
                reads++
            }
        }
        assertTrue(interrupted.exceptionOrNull() is CancellationException)
        assertEquals(1, reads)
    }

    @Test fun cancellationDuringAppComparisonOrDomainLookupDoesNotProduceFindings() {
        val catalogue = permissions()
        repeat(20) { catalogue.inspect("test.more$it", null, null, false) }
        var checks = 0
        val interrupted = runCatching {
            VGuardWatch.compare(session, basic, catalogue, null) {
                if (++checks == 7) throw CancellationException()
            }
        }
        assertTrue(interrupted.exceptionOrNull() is CancellationException)
        assertEquals(7, checks)
        val lookup = runCatching {
            VGuardScanner.hostCheck(mapOf("HTTP proxy" to "example.invalid")) { throw CancellationException() }
        }
        assertTrue(lookup.exceptionOrNull() is CancellationException)
    }

    @Test fun unavailableServiceAndNetworkCannotTriggerInventedGrantOrProxyRemoval() {
        val lost = VGuardWatch.compare(session, basic.copy(services = null, connection = null), null, first())
        assertEquals(VGuardStatus.UNKNOWN, lost.changes.single().status)
        assertTrue("network" in lost.change("watchGap").detail)
        assertTrue(VGuardWatch.compare(session, basic, null, lost.state).changes.isEmpty())
    }

    @Test fun sameModeNamedDnsAndProxyReplacementDoNotExposeHostNames() {
        val next = wifi.copy(dnsTag = session.tag("dns", "new.invalid"), proxyTag = session.tag("proxy", "two.invalid"))
        val probe = VGuardWatch.compare(session, basic.copy(connection = next), null, first())
        assertEquals(VGuardStatus.REVIEW, probe.change("dnsChange").status)
        assertEquals(VGuardStatus.REVIEW, probe.change("proxyChange").status)
        assertTrue(probe.changes.none { "invalid" in it.detail })
    }

    @Test fun switchingNetworksWithoutChangingTransportStillProducesNotice() {
        val next = wifi.copy(routeTag = session.tag("network", "test-wifi-2"))
        val probe = VGuardWatch.compare(session, basic.copy(connection = next), null, first())
        assertEquals(VGuardStatus.INFO, probe.change("routeChange").status)
    }

    @Test fun vpnProxyRemovalCaptivePortalAndWeakWifiAreScoped() {
        val vpn = wifi.copy(vpn = true, proxy = false, proxyTag = null, wifi = VGuardWifi.OPEN)
        val probe = VGuardWatch.compare(session, basic.copy(connection = vpn), null, first())
        assertEquals(VGuardStatus.REVIEW, probe.change("vpnChange").status)
        assertTrue("no longer" in probe.change("proxyChange").detail)
        assertTrue(probe.changes.none { it.id == "wifiChange" })
        val open = wifi.copy(wifi = VGuardWifi.WEP, portal = true)
        val portal = VGuardWatch.compare(session, basic.copy(connection = open), null, first())
        assertEquals(VGuardStatus.REVIEW, portal.change("wifiChange").status)
        assertEquals(VGuardStatus.REVIEW, portal.change("portalChange").status)
    }

    @Test fun unknownProxyAndDnsStateAreGapsRatherThanDowngradeOrRecovery() {
        val restricted = basic.copy(connection = wifi.copy(dns = null, proxy = null))
        val gap = VGuardWatch.compare(session, restricted, null, first())
        assertEquals(VGuardStatus.UNKNOWN, gap.changes.single().status)
        assertTrue("proxy" in gap.changes.single().detail)
        assertTrue(VGuardWatch.compare(session, basic, null, gap.state).changes.isEmpty())
    }

    @Test fun localLookupsUseOnlyTheProvidedSettingsAndDoNotLeakTheHost() {
        val hosts = mapOf("Private DNS" to "example.invalid", "HTTP proxy" to "proxy.invalid")
        val checked = mutableListOf<String>()
        val found = VGuardScanner.hostCheck(hosts) { checked += it; if (it.startsWith("proxy")) true else null }
        assertEquals(hosts.values.toList(), checked)
        assertEquals(VGuardStatus.REVIEW, found.status)
        assertTrue("HTTP proxy" in found.detail && "unavailable" in found.detail)
        assertFalse("invalid" in found.detail)
        assertEquals(VGuardStatus.INFO, VGuardScanner.hostCheck(hosts) { false }.status)
        assertEquals(VGuardStatus.UNKNOWN, VGuardScanner.hostCheck(hosts) { error("unavailable") }.status)
        assertEquals(VGuardStatus.UNKNOWN, VGuardScanner.hostCheck(emptyMap()) { true }.status)
    }

    @Test fun privilegeCombinationNeedsRelatedAppAndDoesNotClaimUse() {
        val combo = basic.copy(admins = setOf("test.one"), listeners = setOf("test.one", "test.other"))
        val alerts = VGuardWatch.overlaps(combo, permissions(updated = now), now)
        assertTrue("test.one" in alerts.single { it.id == "rolesAndGrants" }.detail)
        assertTrue("cannot tell" in alerts.single { it.id == "recentAccess" }.detail)
        assertTrue(VGuardWatch.overlaps(combo, permissions(enabled = false), now).isEmpty())
        val stock = VGuardPermissions().apply { inspect("test.one", null, null, true, installed = now) }
        assertTrue(VGuardWatch.overlaps(combo, stock, now).isEmpty())
        assertTrue(VGuardWatch.overlaps(basic.copy(admins = setOf("test.other")), permissions(permission.CAMERA), now).isEmpty())
    }

    @Test fun recencyIgnoresInvalidFutureAndOldDates() {
        val recent = permissions(permission.CAMERA, permission.RECORD_AUDIO, updated = now - 1)
        assertEquals(VGuardStatus.INFO, VGuardWatch.overlaps(basic, recent, now).single().status)
        val future = permissions(permission.CAMERA, permission.RECORD_AUDIO, updated = now + 1)
        assertTrue(VGuardWatch.overlaps(basic, future, now).isEmpty())
        assertTrue(VGuardWatch.overlaps(basic, permissions(permission.CAMERA, permission.RECORD_AUDIO), now).isEmpty())
    }

    @Test fun boundedExitHistoryDoesNotProveMalware() {
        val incidents = listOf(now to true, (now - 1L) to true, (now - 2L) to true, now + 1L to true, 1L to true)
        val finding = VGuardWatch.exits(incidents, now)
        assertEquals(VGuardStatus.REVIEW, finding.status)
        assertTrue("3 of 3" in finding.detail && "cannot identify spyware" in finding.detail)
        assertEquals(VGuardStatus.INFO, VGuardWatch.exits(listOf(now to false), now).status)
        assertEquals(VGuardStatus.UNKNOWN, VGuardWatch.exits(emptyList(), now).status)
        assertEquals(VGuardStatus.UNKNOWN, VGuardWatch.exits(null, now).status)
    }

    @Test fun historyPreservesAlertsAfterReversionAndBoundsRepeatedEvents() {
        val on = VGuardWatch.compare(session, basic.copy(connection = wifi.copy(vpn = true)), null, first())
        val off = VGuardWatch.compare(session, basic, null, on.state)
        var history = VGuardHistory().append("12:00", on.changes).append("12:01", off.changes)
        assertEquals(2, history.events.size)
        repeat(20) {
            history = history.append("12:02", listOf(VGuardFinding("routine", "Notice", VGuardStatus.INFO, "Example")))
        }
        assertEquals(12, history.events.size)
        assertEquals(10, history.omitted)
        assertEquals(2, history.events.count { it.finding.status == VGuardStatus.REVIEW })
    }
}
