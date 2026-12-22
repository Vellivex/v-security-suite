package com.vellivex.messenger

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerOpeningTextUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun onlyShorterWindowsAreOfferedAndOffIsExplicit() {
        val cap = requireNotNull(ChatExpiry.fromMillis(60_000L))
        var window by mutableStateOf(ChatExpiry.fromMillis(5_000L))
        var saving by mutableStateOf(false)
        compose.setContent { VxTheme {
            OpeningTimerDialog(cap, window, saving, null, choose = { window = it.duration }, close = {})
        } }
        compose.onNodeWithText("Opening sends no read receipt.", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1 minute").assertDoesNotExist()
        compose.onNodeWithText("5 minutes").assertDoesNotExist()
        compose.onNodeWithText("✓ 5 seconds").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("30 seconds").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(30_000L, window?.millis); saving = true }
        compose.onNodeWithText("Off").assertIsNotEnabled()
        compose.runOnIdle { saving = false }
        compose.onNodeWithText("Off").performScrollTo().performClick()
        compose.runOnIdle { assertNull(window) }
    }

    @Test fun automaticReadingIsAvailableWithoutAFixedLimitAndCanBeDisabledSeparately() {
        var window by mutableStateOf<ChatExpiry?>(null)
        var saving by mutableStateOf(false)
        compose.setContent { VxTheme {
            ReadingTimerDialog(null, window, saving, null, choose = { window = it.duration }, close = {})
        } }
        compose.onNodeWithText("Unread texts wait", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("5 seconds").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(5_000L, window?.millis); saving = true }
        compose.onNodeWithText("Off").assertIsNotEnabled()
        compose.runOnIdle { saving = false }
        compose.onNodeWithText("Off").performScrollTo().performClick()
        compose.runOnIdle { assertNull(window) }
    }
}
