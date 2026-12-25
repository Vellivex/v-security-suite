// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.media.AudioAttributes
import android.media.AudioManager
import android.view.WindowManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.filters.SdkSuppress
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@SdkSuppress(minSdkVersion = 35)
class MessengerScreenGuardUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun realActivityRemovesInputAndRequiresExplicitReturnAfterSimulatedRecording() {
        val app = compose.activity.application as MessengerApplication
        val watch = app.screenGuard.watch
        compose.waitUntil(15_000) {
            compose.activity.hasWindowFocus() && watch.status == RecordingVisibility.NotVisible
        }
        compose.onNodeWithText("Continue with email").assertExists()
        val test = compose.runOnIdle {
            val window = compose.activity.window
            assertTrue(window.decorView.filterTouchesWhenObscured)
            assertTrue((window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
            val audio = requireNotNull(app.getSystemService(AudioManager::class.java))
            assertEquals(AudioAttributes.ALLOW_CAPTURE_BY_NONE, audio.allowedCapturePolicy)
            watch.subscribe {}
        }
        try {
            compose.runOnIdle { test.update(RecordingVisibility.Visible) }
            compose.onNodeWithTag("screen_recording_cover").assertIsDisplayed()
            compose.onNodeWithText("Continue with email").assertDoesNotExist()
            compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
            compose.onNodeWithTag("recording_return").assertIsNotEnabled()
            compose.runOnIdle { test.update(RecordingVisibility.Unknown) }
            compose.onNodeWithTag("recording_return").assertIsNotEnabled()
            compose.runOnIdle { test.update(RecordingVisibility.NotVisible) }
            compose.onNodeWithText("Continue with email").assertDoesNotExist()
            compose.onNodeWithTag("recording_return").performScrollTo().assertIsEnabled().performClick()
            compose.onNodeWithTag("screen_recording_cover").assertDoesNotExist()
            compose.onNodeWithText("Continue with email").assertExists()
        } finally {
            compose.runOnIdle { test.detach() }
        }
    }
}
