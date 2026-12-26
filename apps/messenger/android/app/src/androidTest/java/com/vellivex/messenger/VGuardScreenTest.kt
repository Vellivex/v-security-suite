// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Use synthetic accounts and findings. Never log the real scanner's report. */
@RunWith(AndroidJUnit4::class)
class VGuardScreenTest {
    @get:Rule val compose = createComposeRule()
    private val owner = "@vguard-one:example.test"
    private val other = "@vguard-two:example.test"
    private val future = System.currentTimeMillis() / 1000L + 3600L

    private fun report(title: String) = VGuardReport(listOf(
        VGuardFinding("sample", title, VGuardStatus.REVIEW, "Review the sample setting."),
        VGuardFinding("unsupported", "Manual check", VGuardStatus.UNKNOWN, "Check this on the phone."),
    ), VGuardConnection(vpn = true, portal = false, validated = true, link = VGuardLink.WIFI))

    private fun awaitText(label: String) {
        compose.waitUntil(15_000L) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun scan(label: String = "Scan this phone") {
        // A scan may finish before its scroll settles. Observe the enabled
        // control without scrolling repeatedly or swallowing layout errors.
        val action = hasText(label) and hasClickAction() and isEnabled()
        compose.waitUntil(15_000L) {
            compose.onAllNodes(action).fetchSemanticsNodes().size == 1
        }
        val button = compose.onNodeWithText(label).performScrollTo().assertIsEnabled()
        if (android.os.Build.VERSION.SDK_INT == 26) {
            // Recreating the secure Dialog on Android 8 can leave the outer
            // window's global rect stale. Check the clipped Compose bounds in
            // the new root. The real tap must still trigger exactly one scan.
            val bounds = button.fetchSemanticsNode().boundsInRoot
            assertTrue("Empty scan button bounds", bounds.width > 0f && bounds.height > 0f)
        } else {
            button.assertIsDisplayed()
        }
        button.performClick()
    }

    private fun assertLocked() {
        awaitText("Hardened access required")
        for (label in listOf("Scan this phone", "Scan again", "App firewall", "Set up Maximum Protection", "Review Maximum Protection")) {
            compose.onNodeWithText(label).assertDoesNotExist()
        }
    }

    @Test fun realGateRejectsUnknownAccountAndBackWorks() {
        val closed = AtomicBoolean()
        val calls = AtomicInteger()
        compose.setContent { VxTheme {
            VGuardScreen(userId = owner, onBack = { closed.set(true) }, collect = {
                calls.incrementAndGet()
                report("Unexpected scan")
            })
        } }
        assertLocked()
        compose.onNodeWithText("Back").performClick()
        compose.runOnIdle {
            assertTrue(closed.get())
            assertEquals(0, calls.get())
        }
    }

    @Test fun maximumSetupClosesWhenAccessEnds() {
        val entitled = AtomicBoolean(true)
        compose.setContent { VxTheme {
            VGuardScreen(owner, {}, accessUntil = { if (entitled.get()) future else null })
        } }
        scan("Set up Maximum Protection")
        awaitText("Close")
        entitled.set(false)
        assertLocked()
        compose.onNodeWithText("Close").assertDoesNotExist()
    }

    @Test fun expiredGrantCannotStartEitherTool() {
        val calls = AtomicInteger()
        compose.setContent { VxTheme {
            VGuardScreen(owner, {}, accessUntil = { System.currentTimeMillis() / 1000L - 1L }, collect = {
                calls.incrementAndGet()
                report("Unexpected scan")
            })
        } }
        assertLocked()
        assertEquals(0, calls.get())
    }

    @Test fun scanRequiresATapAndOnlyTheSameAccountCanReuseItsLastResult() {
        var account by mutableStateOf(owner)
        val calls = AtomicInteger()
        val previous = AtomicReference<Boolean?>()
        compose.setContent { VxTheme {
            VGuardScreen(account, {}, accessUntil = { future }, collect = { prior ->
                previous.set(prior?.connection?.vpn)
                report("Example finding " + calls.incrementAndGet())
            })
        } }
        awaitText("Scan this phone")
        compose.onNodeWithText("App firewall").assertExists()
        assertEquals(0, calls.get())
        scan()
        awaitText("Example finding 1")
        assertNull(previous.get())
        scan("Scan again")
        awaitText("Example finding 2")
        assertTrue(previous.get() == true)
        compose.runOnIdle { account = other }
        awaitText("Scan this phone")
        compose.onNodeWithText("Example finding 2").assertDoesNotExist()
        assertEquals(2, calls.get())
        scan()
        awaitText("Example finding 3")
        assertEquals(3, calls.get())
        assertNull(previous.get())
    }

    @Test fun interruptedRescanClearsTheEarlierResultAndDoesNotDisplayTechnicalDetails() {
        val calls = AtomicInteger()
        compose.setContent { VxTheme {
            VGuardScreen(owner, {}, accessUntil = { future }, collect = {
                when (calls.incrementAndGet()) {
                    1 -> report("Earlier result")
                    2 -> throw SecurityException("Synthetic private diagnostic")
                    else -> report("Recovered result")
                }
            })
        } }
        scan()
        awaitText("Earlier result")
        scan("Scan again")
        awaitText("Scan interrupted")
        compose.onNodeWithText("Earlier result").assertDoesNotExist()
        compose.onNodeWithText("Synthetic private diagnostic", substring = true).assertDoesNotExist()
        scan()
        awaitText("Recovered result")
        compose.onNodeWithText("Scan interrupted").assertDoesNotExist()
    }

    @Test fun filterPreservesUncheckedRowsAndUnresolvedSettingsHaveAManualAlternative() {
        val fixture = VGuardReport(listOf(
            VGuardFinding("ordinary", "Ordinary setting", VGuardStatus.OK, "Synthetic result."),
            VGuardFinding("unavailable", "Unavailable setting", VGuardStatus.UNKNOWN, "Check manually.",
                settingsAction = "com.vellivex.test.NO_SUCH_SYSTEM_SETTING"),
            VGuardFinding("warn", "Unexpected setting", VGuardStatus.REVIEW, "Review this setting."),
        ))
        compose.setContent { VxTheme {
            VGuardScreen(owner, {}, accessUntil = { future }, collect = { fixture })
        } }
        scan()
        awaitText("1 item to review")
        compose.onNodeWithText("Ordinary setting").assertExists()
        compose.onNodeWithText("Show warnings and gaps only").performScrollTo().performClick()
        compose.onNodeWithText("Ordinary setting").assertDoesNotExist()
        compose.onNodeWithText("Unexpected setting").assertExists()
        compose.onNodeWithText("Unavailable setting").assertExists()
        compose.onNodeWithText("Review in Android").performScrollTo().performClick()
        awaitText("Open Android settings and search for Unavailable setting.")
        compose.onNodeWithText("Show all results").performScrollTo().performClick()
        compose.onNodeWithText("Ordinary setting").assertExists()
    }

    @Test fun revocationDuringCollectionDiscardsFindings() {
        val eligible = AtomicBoolean(true)
        compose.setContent { VxTheme {
            VGuardScreen(owner, {}, accessUntil = { future.takeIf { eligible.get() } }, collect = {
                eligible.set(false)
                report("Late finding")
            })
        } }
        scan()
        assertLocked()
        compose.onNodeWithText("Late finding").assertDoesNotExist()
    }

    @Test fun revocationRemovesAnAlreadyVisibleResultAndBothActions() {
        val eligible = AtomicBoolean(true)
        compose.setContent { VxTheme {
            VGuardScreen(owner, {}, accessUntil = { future.takeIf { eligible.get() } },
                collect = { report("Visible finding") })
        } }
        scan()
        awaitText("Visible finding")
        eligible.set(false)
        assertLocked()
        compose.onNodeWithText("Visible finding").assertDoesNotExist()
    }

    @Test fun leavingDuringAReadNeverReplaysTheReportOnReopening() {
        var open by mutableStateOf(true)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val returned = CountDownLatch(1)
        compose.setContent { VxTheme {
            if (open) VGuardScreen(owner, onBack = { open = false }, accessUntil = { future }, collect = {
                started.countDown()
                try {
                    finish.await(20L, TimeUnit.SECONDS)
                    report("Abandoned finding")
                } finally {
                    returned.countDown()
                }
            })
        } }
        try {
            scan()
            compose.waitUntil(10_000L) { started.count == 0L }
            compose.onNodeWithText("Back").performClick()
            compose.waitForIdle()
            compose.runOnIdle { assertTrue(!open) }
        } finally {
            finish.countDown()
        }
        assertTrue(returned.await(10L, TimeUnit.SECONDS))
        compose.runOnIdle { open = true }
        awaitText("Scan this phone")
        compose.onNodeWithText("Abandoned finding").assertDoesNotExist()
    }

    @Test fun watchStartsOnlyAfterConsentAndStopsWithoutLosingWarnings() {
        var account by mutableStateOf(owner)
        val calls = AtomicInteger()
        val fixture = report("Session fixture").copy(snapshot = VGuardSnapshot(VGuardSession()))
        compose.setContent { VxTheme {
            VGuardScreen(account, {}, accessUntil = { future }, collect = { fixture }, observe = { state, full ->
                val pass = calls.incrementAndGet()
                if (pass == 1) assertTrue(full)
                val message = if (pass == 1) "First synthetic event" else "Second synthetic event"
                VGuardProbe(state, listOf(VGuardFinding("change", "Setting changed", VGuardStatus.REVIEW, message)))
            })
        } }
        awaitText("Scan this phone")
        compose.onNodeWithText("Watch for changes").assertDoesNotExist()
        scan()
        awaitText("Watch for changes")
        assertEquals(0, calls.get())
        scan("Watch for changes")
        awaitText("First synthetic event")
        scan("Stop watching")
        awaitText("Watch for changes")
        compose.onNodeWithText("First synthetic event").assertExists()
        scan("Watch for changes")
        awaitText("Second synthetic event")
        scan("Stop watching")
        compose.onNodeWithText("First synthetic event").assertExists()
        compose.runOnIdle { account = other }
        awaitText("Scan this phone")
        compose.onNodeWithText("First synthetic event").assertDoesNotExist()
        compose.onNodeWithText("Stop watching").assertDoesNotExist()
    }

    @Test fun revokedWatchCannotDisplayANewReading() {
        val eligible = AtomicBoolean(true)
        val calls = AtomicInteger()
        val fixture = report("Before watch").copy(snapshot = VGuardSnapshot(VGuardSession()))
        compose.setContent { VxTheme {
            VGuardScreen(owner, {}, accessUntil = { future.takeIf { eligible.get() } }, collect = { fixture },
                observe = { state, _ ->
                    calls.incrementAndGet()
                    eligible.set(false)
                    VGuardProbe(state, listOf(VGuardFinding("late", "Late reading", VGuardStatus.REVIEW, "Private event")))
                })
        } }
        scan()
        scan("Watch for changes")
        assertLocked()
        assertEquals(1, calls.get())
        compose.onNodeWithText("Private event").assertDoesNotExist()
        compose.onNodeWithText("Before watch").assertDoesNotExist()
        compose.onNodeWithText("Watch for changes").assertDoesNotExist()
    }

    @Test fun failedWatchStopsWithAUserFacingErrorAndNoPrivateMessage() {
        val fixture = report("Full scan fixture").copy(snapshot = VGuardSnapshot(VGuardSession()))
        compose.setContent { VxTheme {
            VGuardScreen(owner, {}, accessUntil = { future }, collect = { fixture },
                observe = { _, _ -> throw SecurityException("Sensitive provider detail") })
        } }
        scan()
        scan("Watch for changes")
        awaitText("Watch interrupted. Check your settings and try again.")
        compose.onNodeWithText("Sensitive provider detail", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Watch for changes").assertExists()
        compose.onNodeWithText("Full scan fixture").assertExists()
    }

    @Test fun packagedIndicatorListIsVerifiedAndFlagsASyntheticMatchWithoutInstallingApps() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val data = context.assets.open(VGuardIndicators.FILE).use { it.readBytes() }
        val rules = VGuardIndicators.load(data)
        assertEquals(615, rules.packages.size)
        assertEquals(473, rules.fingerprints.size)
        assertTrue(rules.fingerprints.all { it.matches(Regex("[A-F0-9]{40}")) })
        val sample = rules.packages.first()
        val hit = VGuardIndicators.check(context, setOf(sample)).single { it.id == "indicators" }
        assertEquals(VGuardStatus.REVIEW, hit.status)
        assertTrue(hit.detail.contains(sample))
        assertEquals(VGuardStatus.UNKNOWN, VGuardIndicators.check(context, null).single().status)
        data[0] = (data[0].toInt() xor 1).toByte()
        assertTrue(runCatching { VGuardIndicators.load(data) }.isFailure)
    }

    @Test fun verifiedBootOffersManualStepsWithoutClaimingASuccessfulAttestation() {
        compose.setContent { VxTheme {
            VGuardScreen(owner, {}, accessUntil = { future }, collect = {
                VGuardReport(listOf(VGuardFinding("integrity", "System integrity", VGuardStatus.UNKNOWN,
                    "Use an independent phone.")))
            })
        } }
        scan()
        val action = "Check verified boot with Auditor"
        awaitText(action)
        compose.onNodeWithText(action).performScrollTo().performClick()
        compose.onNodeWithText("Open built-in Auditor").assertExists()
        compose.onNodeWithText("Not checked").assertExists()
        compose.onNodeWithText("Hide steps").performScrollTo().performClick()
        compose.onNodeWithText("Open built-in Auditor").assertDoesNotExist()
    }

    @Test fun deviceChecksReportTheirLimitsWithAndWithoutPreviousReadings() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = VGuardScanner.scan(context, null)
        assertEquals(VGuardStatus.UNKNOWN, first.findings.single { it.id == "indicatorUnavailable" }.status)
        val second = VGuardScanner.scan(context, first) { visible ->
            VGuardIndicators.check(context, visible)
        }
        assertTrue(second.findings.any { it.id == "indicators" })
        val baseline = requireNotNull(second.snapshot)
        val quick = VGuardScanner.followUp(context, baseline, false)
        val appRead = VGuardScanner.followUp(context, quick.state, true)
        assertTrue(appRead.state.session === baseline.session)
        assertTrue((quick.changes + appRead.changes).none { it.id == "keystore" || it.id == "sessionKey" || it.id == "indicators" })
        for (report in listOf(first, second)) {
            val rows = report.findings.associateBy { it.id }
            assertEquals(report.findings.size, rows.size)
            for (id in listOf("permissions", "lock", "patch", "accessibility", "notifications", "keyboard", "admins",
                "overlays", "integrity", "sessionKey", "network", "wifi", "vpn", "proxy", "dns", "localExits", "networkIndicators", "keystore")) {
                val row = requireNotNull(rows[id]) { "Missing check: $id" }
                assertTrue(id, row.title.isNotBlank() && row.detail.isNotBlank())
            }
            assertEquals(VGuardStatus.UNKNOWN, rows["overlays"]?.status)
            assertEquals(VGuardStatus.UNKNOWN, rows["integrity"]?.status)
        }
    }
}
