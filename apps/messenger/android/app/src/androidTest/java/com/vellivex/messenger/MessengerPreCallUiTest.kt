// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MessengerPreCallUiTest {
    @get:Rule val compose = createComposeRule()
    private val plain = CallMediaChoice(MessengerVoiceEffect.Original,false)
    private val owner = "@preview:example.test"

    @Test fun setupDoesNotDialAndOnlyApplyCommitsTheSelectedEffects() {
        val setup = PreCallReview(owner,true,plain).apply { hardened = true }
        compose.setContent { VxTheme { CallMediaSetup(setup,true) } }
        compose.onNodeWithText("Preview voice and blur").assertIsDisplayed()
        compose.onNodeWithTag("pre_call_setup").performClick()
        compose.onNodeWithText("Deep").performScrollTo().performClick()
        compose.onNodeWithText("Full blur").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(plain,setup.media) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(plain,setup.media) }
        compose.onNodeWithTag("pre_call_setup").performClick()
        compose.onNodeWithText("Lower").performScrollTo().performClick()
        compose.onNodeWithText("Full blur").performScrollTo().performClick()
        compose.onNodeWithTag("pre_call_apply").performClick()
        compose.onNodeWithTag("pre_call_editor").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(CallMediaChoice(MessengerVoiceEffect.Lower,true),setup.media)
            assertEquals(plain,setup.baseline)
            assertFalse(setup.previewBusy)
            assertEquals(plain,PreCallReview(owner,true,plain).media)
        }
    }

    @Test fun originalPreviewIsAvailableWithNoProtectedTogglesOrCameraInVoiceMode() {
        val setup = PreCallReview(owner,false,plain)
        compose.setContent { VxTheme { CallMediaSetup(setup,false) } }
        compose.onNodeWithText("Preview voice").assertIsDisplayed()
        compose.onNodeWithText("Preview voice effects").assertDoesNotExist()
        compose.onNodeWithTag("pre_call_setup").performClick()
        compose.onNodeWithTag("pre_call_record").assertIsEnabled()
        compose.onNodeWithTag("pre_call_camera").assertDoesNotExist()
        compose.onNodeWithText("Deep").assertDoesNotExist()
        compose.onNodeWithText("Full blur").assertDoesNotExist()
        compose.onNodeWithTag("pre_call_apply").performClick()
        compose.runOnIdle { assertEquals(plain,setup.media) }
    }

    @Test fun aProtectedConferenceCannotFallBackIfAccessExpiresDuringSetup() {
        val setup = PreCallReview(owner,true,plain).apply { hardened = true }
        compose.setContent { VxTheme { CallMediaSetup(setup,true,conference = true) } }
        compose.onNodeWithTag("pre_call_setup").performClick()
        compose.onNodeWithText("Higher").performScrollTo().performClick()
        compose.onNodeWithText("Full blur").performScrollTo().performClick()
        compose.onNodeWithTag("pre_call_apply").performClick()
        compose.runOnIdle {
            val reviewed = setup.conferenceChoice()
            assertEquals(plain,reviewed.baseline)
            assertTrue(reviewed.masked)
            assertEquals(MessengerVoiceEffect.Higher,reviewed.voice)
            setup.hardened = false
            assertFalse(setup.ready(true))
        }
        compose.onNodeWithTag("pre_call_setup").performClick()
        compose.onNodeWithTag("pre_call_apply").assertIsNotEnabled()
        compose.onNodeWithTag("pre_call_camera").assertIsNotEnabled()
        compose.onNodeWithTag("pre_call_record").assertIsNotEnabled()
    }
}
