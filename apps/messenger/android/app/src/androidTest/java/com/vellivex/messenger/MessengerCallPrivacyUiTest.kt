// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** No microphone, camera, network or device preference changes. */
class MessengerCallPrivacyUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun selectingRelayBlocksDialUntilCheckedAndRetryNeverChoosesDirect() {
        val choice = DirectCallPrivacy(false)
        val available = mutableStateOf<Boolean?>(null)
        var accepted: DirectCallRoute? = null
        ui.setContent {
            VxTheme {
                Column {
                    val route = choice.route(discover = true, alwaysRelay = false)
                    CallPrivacyControl(choice, alwaysRelay = false)
                    if (route.relayOnly) CallRelayAvailability(available.value) { available.value = null }
                    Button(enabled = route.canStart(available.value), onClick = { accepted = route }) {
                        Text("Call")
                    }
                }
            }
        }
        ui.onNodeWithText("A direct call can show your IP address", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Call").assertIsEnabled()
        ui.onNodeWithTag("direct_call_privacy").assertIsOff().performClick()
        ui.onNodeWithText("No direct fallback.", substring = true).assertIsDisplayed()
        ui.onNodeWithTag("direct_call_privacy").assertIsOn()
        ui.onNodeWithText("Call").assertIsNotEnabled()
        ui.runOnIdle { available.value = false }
        ui.onNodeWithText("Call").assertIsNotEnabled()
        ui.onNodeWithText("Check relay again").performClick()
        ui.onNodeWithText("Call").assertIsNotEnabled()
        ui.runOnIdle {
            assertNull(accepted)
            available.value = true
        }
        ui.onNodeWithText("Call").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(DirectCallRoute.RelayOnly, accepted) }
    }

    @Test fun ringingScreenCanProtectTheCallAndKeepsThatChoiceAfterUnlock() {
        val choice = DirectCallPrivacy(false)
        val locked = mutableStateOf(true)
        ui.setContent { VxTheme { CallPrivacyControl(choice, alwaysRelay = false, locked = locked.value) } }
        ui.onNodeWithTag("direct_call_privacy").assertIsEnabled().performClick()
        ui.onNodeWithTag("direct_call_privacy").assertIsOn().assertIsNotEnabled()
        ui.runOnIdle { locked.value = false }
        ui.onNodeWithTag("direct_call_privacy").assertIsOn().assertIsEnabled().performClick()
        ui.onNodeWithTag("direct_call_privacy").assertIsOff()
    }

    @Test fun savedRelayCannotBeOverriddenAndARefreshNeverSilentlyDowngrades() {
        val choice = DirectCallPrivacy(false)
        val saved = mutableStateOf(false)
        ui.setContent { VxTheme { CallPrivacyControl(choice, alwaysRelay = saved.value) } }
        ui.onNodeWithTag("direct_call_privacy").assertIsOff()
        ui.runOnIdle { saved.value = true }
        ui.onNodeWithTag("direct_call_privacy").assertIsOn().assertIsNotEnabled()
        ui.runOnIdle { saved.value = false }
        ui.onNodeWithTag("direct_call_privacy").assertIsOn()
    }
}
