// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// Two real system activity trips on a disposable emulator. The host uses a synthetic
// entitlement and locked flag. Separate tests cover the signed receipt and real PIN.
@RunWith(AndroidJUnit4::class)
class VGuardSettingsReturnTest {
    @get:Rule val compose = createComposeRule()

    @Test fun twoRealSettingsTripsThenOneReturnGate() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("maximumFixture") == "isolated")
        check(BuildConfig.DEBUG && Build.HARDWARE in setOf("ranchu","goldfish"))
        val screen = InstrumentationRegistry.getInstrumentation()
        val ui = screen.uiAutomation
        var left = CountDownLatch(1)
        var returned = CountDownLatch(1)
        var locked by mutableStateOf(false)
        lateinit var review: VGuardSettingsReview
        val pages = listOf(Settings.ACTION_ACCESSIBILITY_SETTINGS, Settings.ACTION_WIFI_SETTINGS)
        val start = checkNotNull(VGuardSettingsSteps.start(pages.map {
            VGuardFinding("fixture", "hidden test", VGuardStatus.REVIEW, "redacted", it)
        }, pages.first()))
        compose.setContent { VxTheme {
            val activity = LocalActivity.current as ComponentActivity
            review = remember(activity) {
                VGuardSettingsReview(activity) { VGuardVisitGrant(it, "local", Long.MAX_VALUE) }
            }
            var active by remember { mutableStateOf(false) }
            DisposableEffect(activity) {
                val observer = object : DefaultLifecycleObserver {
                    override fun onResume(owner: LifecycleOwner) {
                        review.resume()
                        active = true
                        if (locked) returned.countDown()
                    }
                    override fun onPause(owner: LifecycleOwner) {
                        active = false
                        locked = true
                        review.paused()
                        left.countDown()
                    }
                }
                activity.lifecycle.addObserver(observer)
                onDispose { activity.lifecycle.removeObserver(observer) }
            }
            val trip = review.visit
            if (trip != null && (!locked || trip.visibleBeforeUnlock())) review.Render(trip,active,locked)
            else Text(if (locked) "Regular PIN gate" else "Starting test")
        } }
        fun backFromSettings(label: String, action: String) {
            assertTrue("Settings did not open", left.await(15,TimeUnit.SECONDS))
            // When no accessibility root is available, check the foreground window
            // directly on this fresh emulator as a second signal. Never log window contents.
            val target = requireNotNull(vGuardSystemSetting(screen.targetContext,action)?.component).packageName
            assertNotEquals(screen.targetContext.packageName,target)
            assertTrue(target.contains("settings"))
            fun settingsHasFocus(): Boolean {
                val window = ui.executeShellCommand("dumpsys window windows")
                return android.os.ParcelFileDescriptor.AutoCloseInputStream(window).bufferedReader().useLines { lines ->
                    lines.any { it.contains("mCurrentFocus=Window{") && it.contains(" " + target + "/") }
                }
            }
            val end = android.os.SystemClock.elapsedRealtime() + 45000L
            var shown = false
            var lastRoot = "none"
            var checks = 0
            while (android.os.SystemClock.elapsedRealtime() < end) {
                assertEquals("Early return from system Settings",1L,returned.count)
                val name = ui.rootInActiveWindow?.packageName?.toString()
                lastRoot = when (name) {
                    null -> "none"
                    screen.targetContext.packageName -> "test"
                    "android" -> "system"
                    "com.android.systemui" -> "systemui"
                    "com.android.launcher3" -> "home"
                    else -> "other"
                }
                if (name == target || (checks++ % 5 == 0 && settingsHasFocus())) {
                    shown = true
                    break
                }
                android.os.SystemClock.sleep(180)
            }
            assertTrue("No focused system Settings page. Root=" + lastRoot + ", resumed=" + (returned.count == 0L),shown)
            ui.waitForIdle(300L, 6000L)
            assertTrue(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            assertTrue("Settings did not return to the test activity", returned.await(20, TimeUnit.SECONDS))
            compose.waitUntil(20000L) {
                compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Regular PIN gate").assertDoesNotExist()
            compose.onNodeWithText("hidden test").assertDoesNotExist()
        }
        compose.runOnIdle { assertTrue(review.start("owner",start)) }
        backFromSettings("1 of 2 opened",pages.first())
        compose.runOnIdle {
            left = CountDownLatch(1)
            returned = CountDownLatch(1)
        }
        compose.onNodeWithText("Open Wi-Fi").performScrollTo().performClick()
        backFromSettings("2 of 2 opened",pages.last())
        compose.onNodeWithText("Unlock & return to VGuard").performScrollTo().performClick()
        compose.onNodeWithText("Regular PIN gate").assertExists()
        compose.runOnIdle {
            assertTrue(locked)
            assertEquals(VGuardVisitPage.Return, review.visit?.page)
        }
    }
}
