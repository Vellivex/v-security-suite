// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.provider.Settings
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VGuardSettingsStepsUiTest {
    @get:Rule val compose = createComposeRule()

    private val security = Settings.ACTION_SECURITY_SETTINGS
    private val wifi = Settings.ACTION_WIFI_SETTINGS
    private val privacy = Settings.ACTION_PRIVACY_SETTINGS
    private val initial = requireNotNull(VGuardSettingsSteps.start(
        listOf(privacy, security, wifi, wifi, "example.private.ACTION").map {
            VGuardFinding("hidden-id", "Hidden finding", VGuardStatus.UNKNOWN, "hidden.package @private:example.test", it)
        }, security))

    private fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()

    @Test fun lockedChecklistOnlyShowsFixedLabelsAndProgress() {
        compose.setContent { VxTheme {
            VGuardSettingsChecklist(initial, true, { error("Unexpected launch") }, {}, {})
        } }
        compose.onNodeWithText("Messenger stays locked. No scan details are shown.").assertExists()
        compose.onNodeWithText("1 of 3 opened").assertExists()
        compose.onNodeWithText("Wi-Fi").assertExists()
        compose.onNodeWithText("Reopen Security").assertExists()
        for (privateText in listOf("hidden-id", "Hidden finding", "hidden.package", "@private:example.test",
            "UNKNOWN", "Not checked", "example.private.ACTION", security, "Scan this phone", "Use biometrics")) {
            compose.onNodeWithText(privateText, substring = true).assertDoesNotExist()
        }
    }

    @Test fun nextPendingPageAdvancesAndReopeningDoesNotCountTwice() {
        var steps by mutableStateOf(initial)
        val launches = mutableListOf<String>()
        compose.setContent { VxTheme {
            VGuardSettingsChecklist(steps, true, { action ->
                launches.add(action)
                steps = requireNotNull(steps.opened(action))
                true
            }, {}, {})
        } }
        tap("Open Wi-Fi")
        compose.onNodeWithText("2 of 3 opened").assertExists()
        compose.onNodeWithText("Privacy").assertExists()
        tap("Reopen Security")
        compose.onNodeWithText("2 of 3 opened").assertExists()
        compose.onNodeWithText("Privacy").assertExists()
        tap("Open Privacy")
        compose.onNodeWithText("All pages opened").assertExists()
        compose.onNodeWithText("3 of 3 opened").assertExists()
        compose.runOnIdle { assertEquals(listOf(wifi, security, privacy), launches) }
    }

    @Test fun unavailablePageLeavesProgressUnchangedAndOtherPagesUsable() {
        var steps by mutableStateOf(initial)
        compose.setContent { VxTheme {
            VGuardSettingsChecklist(steps, true, { action ->
                if (action == wifi) false else {
                    steps = requireNotNull(steps.opened(action))
                    true
                }
            }, {}, {})
        } }
        tap("Open Wi-Fi")
        compose.onNodeWithText("Search Android settings for “Wi-Fi”", substring = true).assertExists()
        compose.onNodeWithText("1 of 3 opened").assertExists()
        tap("Open Privacy")
        compose.onNodeWithText("2 of 3 opened").assertExists()
        compose.onNodeWithText("Wi-Fi").assertExists()
        compose.onNodeWithText("Couldn’t open", substring = true).assertDoesNotExist()
    }

    @Test fun lockedFinishRequestsUnlockAndCancelAndBackOnlyCancel() {
        var finished = 0
        var cancelled = 0
        lateinit var back: OnBackPressedDispatcher
        compose.setContent { VxTheme {
            back = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            VGuardSettingsChecklist(initial, true, { error("Unexpected launch") }, { finished++ }, { cancelled++ })
        } }
        tap("Cancel")
        compose.runOnIdle {
            back.onBackPressed()
            assertEquals(2, cancelled)
            assertEquals(0, finished)
        }
        tap("Unlock & return to VGuard")
        compose.runOnIdle { assertEquals(1, finished) }
    }

    @Test fun unlockedReturnAndMalformedStepsNeverImplyAnUnlock() {
        var steps by mutableStateOf(initial)
        var finished = 0
        compose.setContent { VxTheme {
            VGuardSettingsChecklist(steps, false, { error("Unexpected launch") }, { finished++ }, {})
        } }
        compose.onNodeWithText("Messenger stays locked", substring = true).assertDoesNotExist()
        tap("Return to VGuard")
        compose.runOnIdle {
            assertEquals(1, finished)
            steps = initial.copy(actions = initial.actions + "private.invalid")
        }
        compose.onNodeWithText("This checklist is unavailable", substring = true).assertExists()
        compose.onNodeWithText("private.invalid", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Open Wi-Fi").assertDoesNotExist()
        compose.onNodeWithText("Return to VGuard").assertDoesNotExist()
    }
}
