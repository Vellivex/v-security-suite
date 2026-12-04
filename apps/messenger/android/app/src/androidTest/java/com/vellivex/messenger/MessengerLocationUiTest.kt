package com.vellivex.messenger

import android.Manifest
import android.os.SystemClock
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerLocationUiTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val permission: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)

    @Test fun previewRequiresSeparateSendAndKeepsCoordinatesInMessenger() {
        val point = MessengerLocation(12.5, -2.2, 12)
        var sent: MessengerLocation? = null
        var reads = 0
        compose.setContent {
            MaterialTheme { ShareMessengerLocationDialog("Example", close = {},
                readFix = { reads++; MessengerLocationFix(point, SystemClock.elapsedRealtime()) }) { fix, done ->
                sent = fix.point
                done(true)
            } }
        }
        compose.runOnIdle { assertEquals(0, reads) }
        compose.onNodeWithText("Find my location").performClick()
        compose.onNodeWithText(point.coordinates).assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, reads); assertNull(sent) }
        compose.onNodeWithText("Send location").performClick()
        compose.runOnIdle { assertEquals(point, sent) }
    }

    @Test fun decliningPermissionNeverLooksUpOrSendsALocation() {
        var requests = 0
        compose.setContent {
            MaterialTheme { ShareMessengerLocationDialog("Example", close = {},
                readFix = { error("Unexpected location lookup") }, hasPermission = { false },
                requestPermission = { declined -> requests++; declined() }) { _, _ -> error("Unexpected send") } }
        }
        compose.onNodeWithText("Allow location").performClick()
        compose.onNodeWithText("Location permission is off. You can allow it in Android app settings.").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test fun cancelStopsAnOutstandingLookupWithoutSharing() {
        var open by mutableStateOf(true)
        var cancelled = false
        var sends = 0
        compose.setContent {
            if (open) MaterialTheme { ShareMessengerLocationDialog("Example", close = { open = false }, readFix = {
                try { awaitCancellation() } finally { cancelled = true }
            }) { _, _ -> sends++ } }
        }
        compose.onNodeWithText("Find my location").performClick()
        compose.onNodeWithText("Finding your location…").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5_000) { cancelled }
        compose.runOnIdle { assertEquals(0, sends) }
    }
}
