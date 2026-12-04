package com.vellivex.messenger

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies only the UI, with synthetic credentials and no live account or network calls. */
@RunWith(AndroidJUnit4::class)
class MessengerEmergencyUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun resumedSetupNeedsEmailCodeDistinctConfirmedPinAndExplicitConsent() {
        val store = MessengerAppLockStore(InstrumentationRegistry.getInstrumentation().targetContext, "ui-${UUID.randomUUID()}")
        var armed = false
        var saved = false
        val actions = MessengerEmergencySettingsActions(
            phase = ErasurePhase.Preparing, challenge = "fictional-challenge", disabling = false, canEnroll = true,
            requestCode = { _, _, _ -> error("Resume should keep the existing challenge") },
            arm = { challenge, code, current, emergency, confirmation ->
                assertEquals("fictional-challenge", challenge)
                assertEquals("80321457", code)
                assertEquals("736215", current)
                assertEquals("519632", emergency)
                assertEquals(emergency, confirmation)
                armed = true
            }, disarm = { _, _, _ -> error("Unexpected disarm") }, refresh = {}, cancelSetup = {},
        )
        compose.setContent { MaterialTheme { MessengerEmergencySettingsDialog(actions, store, close = {}, changed = { saved = true }) } }
        compose.onNodeWithText("Continue setup").performScrollTo().performClick()
        val enable = compose.onNodeWithText("Enable emergency deletion")
        val current = compose.onNodeWithTag("emergency_ordinary_pin")
        val emergency = compose.onNodeWithTag("emergency_new_pin")
        val confirmation = compose.onNodeWithTag("emergency_confirm_pin")
        val code = compose.onNodeWithTag("emergency_email_code")
        current.performScrollTo().performTextReplacement("736215")
        emergency.performScrollTo().performTextReplacement("736215")
        confirmation.performScrollTo().performTextReplacement("736215")
        code.performScrollTo().performTextReplacement("80321457")
        val consent = compose.onNodeWithTag("emergency_consent")
        consent.performScrollTo().performClick()
        enable.assertIsNotEnabled()
        emergency.performScrollTo().performTextReplacement("519632")
        enable.assertIsNotEnabled()
        confirmation.performScrollTo().performTextReplacement("519632")
        consent.performScrollTo().performClick()
        enable.assertIsNotEnabled()
        consent.performClick()
        code.performScrollTo().performTextReplacement("8")
        enable.assertIsNotEnabled()
        code.performTextReplacement("80321457")
        enable.assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(armed && saved) }
    }

    @Test
    fun expiredSetupIsInactiveAndCanBeRemoved() {
        val store = MessengerAppLockStore(InstrumentationRegistry.getInstrumentation().targetContext, "ui-${UUID.randomUUID()}")
        val actions = MessengerEmergencySettingsActions(ErasurePhase.Armed, null, false, canEnroll = false,
            requestCode = { _, _, _ -> error("No network calls") }, arm = { _, _, _, _, _ -> error("Unexpected setup") },
            disarm = { _, _, _ -> }, refresh = {}, cancelSetup = {})
        compose.setContent { MaterialTheme { MessengerEmergencySettingsDialog(actions, store, close = {}, changed = {}) } }
        compose.onNodeWithText("The emergency PIN is inactive.", substring = true).assertExists()
        compose.onNodeWithText("Emergency deletion is on.").assertDoesNotExist()
        compose.onNodeWithText("Set up emergency PIN").assertDoesNotExist()
        compose.onNodeWithText("Turn off emergency deletion").performScrollTo().assertIsEnabled()
    }

    @Test
    fun uninstallIsOfferedOnlyWhenTheServerHasConfirmedCompletion() {
        var phase by mutableStateOf(ErasurePhase.LocalPurgeRequired)
        var uninstallRequests = 0
        compose.setContent { MaterialTheme {
            MessengerEmergencyStatusScreen(phase, onRetry = {}, onUninstall = { uninstallRequests++ })
        } }
        listOf(ErasurePhase.LocalPurgeRequired, ErasurePhase.PendingServer, ErasurePhase.NeedsAttention,
            ErasurePhase.Unavailable).forEach { next ->
            compose.runOnIdle { phase = next }
            compose.onNodeWithText("Uninstall Messenger").assertDoesNotExist()
        }
        compose.runOnIdle { phase = ErasurePhase.Completed }
        compose.onNodeWithText("Account deletion confirmed").assertExists()
        compose.onNodeWithText("Uninstall Messenger").performClick()
        compose.runOnIdle { assertEquals(1, uninstallRequests) }
    }
}
