package com.vellivex.messenger

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MessengerQuietHoursUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun settingsAndMenusHaveReadableTextEvenIfTheHostUsesBlack() {
        compose.setContent {
            CompositionLocalProvider(LocalContentColor provides Color.Black) {
                VxTheme {
                    assertEquals(VxWhite, LocalContentColor.current)
                    for (surface in listOf(VxInk, VxPanel, VxRaised, MaterialTheme.colorScheme.surfaceContainerHigh)) {
                        for (foreground in listOf(VxWhite, VxMuted, VxDisabled)) {
                            assertTrue((foreground.luminance() + .05f) / (surface.luminance() + .05f) >= 4.5f)
                        }
                    }
                    Column {
                        for (active in listOf(true, false)) {
                            DropdownMenuItem(colors = vxMenuItemColors(), enabled = active, text = {
                                assertEquals(if (active) VxWhite else VxDisabled, LocalContentColor.current)
                                Text(if (active) "Notifications" else "Unavailable")
                            }, onClick = {})
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Notifications").assertIsDisplayed()
        compose.onNodeWithText("Unavailable").assertIsNotEnabled()
    }

    @Test fun chooseWeekdaysAndKeepCalls() {
        var selected: QuietHours? = null
        compose.setContent { VxTheme { QuietHoursEditor(null, close = {}, save = { selected = it }) } }
        compose.onNodeWithText("Weekdays").performScrollTo().performClick()
        compose.onNodeWithText("Let calls ring").performScrollTo().performClick()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(QuietHours(days = QuietHours.WEEKDAYS, allowCalls = true), selected) }
    }

    @Test fun savedScheduleAppliesOnReopenAndNeverUnmutesAChat() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "quiet-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences("message_alert_settings_$namespace", Context.MODE_PRIVATE)
        var now = LocalDateTime.of(2026, 12, 21, 22, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        fun fresh() = MessengerAlertPreferences(context, namespace) { now }
        try {
            assertTrue(fresh().messagesAllowedNow())
            assertTrue(fresh().setQuietHours(QuietHours()))
            assertFalse(fresh().messagesAllowedNow())
            assertFalse(fresh().callsAllowedNow())
            assertTrue(fresh().setMuted("owner", "room", true))
            assertTrue(fresh().setQuietHours(QuietHours(allowCalls = true)))
            assertTrue(fresh().callsAllowedNow())
            assertFalse(fresh().messagesAllowedNow())
            assertTrue(fresh().isMuted("owner", "room"))
            now += 9 * 3600_000L
            assertTrue(fresh().messagesAllowedNow())
            assertTrue(fresh().callsAllowedNow())
            assertTrue(prefs.edit().putString("quiet_hours", "bad").commit())
            assertFalse(fresh().callsAllowedNow())
            assertFalse(fresh().messagesAllowedNow())
            assertTrue(fresh().setQuietHours(null))
            assertTrue(fresh().messagesAllowedNow())
            assertTrue(fresh().isMuted("owner", "room"))
            assertTrue(fresh().setQuietHours(QuietHours()))
            assertTrue(fresh().clearForSignOut())
            assertNull(fresh().quietHours())
        } finally { fresh().clearForEmergency() }
    }
}
