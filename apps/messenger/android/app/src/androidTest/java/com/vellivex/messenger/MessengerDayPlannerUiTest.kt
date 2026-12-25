// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.util.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerDayPlannerUiTest {
    @get:Rule val ui = createComposeRule()

    private fun show(content: @Composable () -> Unit) {
        ui.setContent { VxTheme { Column(Modifier.verticalScroll(rememberScrollState())) { content() } } }
    }

    private fun choose(name: String) = ui.onNodeWithText(name).performScrollTo().performClick()

    @Test fun assignmentNeedsReviewAndNamesArePartOfTheVisibleMessage() {
        val draft = blankDay(DayKind.Chore).copy(title = "Weekend", rows = listOf(DayRow("Sweep")))
        var shared: DayItem? = null
        show { DayEditor(draft, "Home") { shared = it } }
        choose("Assign")
        ui.onNodeWithTag("Name for this item").performTextInput("Rowan")
        ui.onNodeWithText("Review in chat").assertIsNotEnabled()
        ui.runOnIdle { assertNull(shared) }
        choose("Use this name")
        ui.onNodeWithText("For Rowan").assertExists()
        choose("Review in chat")
        ui.runOnIdle {
            val body = requireNotNull(shared?.forChat("ab00112233445566")).text()
            assertTrue(body.contains("↳ For Rowan"))
            assertEquals("Rowan", dayPost(body)?.rows?.single()?.assignee)
            assertTrue(draft.rows.single().assignee.isEmpty())
        }
    }

    @Test fun noChatShortcutToPrivateHabitOrPhoto() {
        var created: DayKind? = null
        show {
            CompositionLocalProvider(LocalDayPicker provides { _, _ -> error("A chat opened a private picker") }) {
                DayChoices(true) { created = it }
            }
        }
        ui.onNodeWithTag("day_tools").performScrollTo().performClick()
        ui.onNodeWithTag("new_Habit").assertDoesNotExist()
        ui.onNodeWithTag("new_Memory").assertDoesNotExist()
        ui.onNodeWithTag("new_Holiday").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(DayKind.Holiday, created) }
    }

    @Test fun customCalendarRepeatsWorkWithoutNotificationPermission() {
        val appointment = blankDay(DayKind.Appointment).copy(title = "Lesson")
        var saved: DayItem? = null
        show { DayEditor(appointment, null) { saved = it } }
        choose("Custom")
        ui.onNodeWithTag("Every").performTextReplacement("0")
        ui.onNodeWithText("Save to My Day").assertIsNotEnabled()
        ui.onNodeWithTag("Every").performTextReplacement("3")
        choose("Months")
        choose("Save to My Day")
        ui.runOnIdle {
            val series = requireNotNull(saved)
            assertEquals(3, series.repeatMonths)
            assertNull(series.alarm)
            assertTrue(series.onDate(series.localDate().plusMonths(3)))
            assertFalse(series.onDate(series.localDate().plusMonths(2)))
        }
    }

    @Test fun calendarMovesBetweenWeekMonthAndSelectedDay() {
        val selected = mutableStateOf<LocalDate?>(LocalDate.of(2028, 2, 1))
        val leap = LocalDate.of(2028, 2, 29)
        val entry = blankDay(DayKind.Meal, leap).copy(title = "Dinner")
        show { DayCalendar(listOf(entry), selected.value) { selected.value = it } }
        choose("Month view")
        ui.onNodeWithTag("day_" + leap).performScrollTo().performClick()
        ui.runOnIdle { assertEquals(leap, selected.value) }
        ui.onNodeWithText("Tue 29 Feb · 1").assertExists()
        choose("Week view")
        ui.onNodeWithTag("day_2028-02-01").assertDoesNotExist()
        choose("All dates")
        ui.runOnIdle { assertNull(selected.value) }
    }

    @Test fun sharedCalendarFiltersLoadedDatesAndRestoresUndatedLists() {
        val today = LocalDate.now()
        val current = blankDay(DayKind.Meal, today).copy(title = "Pasta night")
        val past = blankDay(DayKind.Meal, today.minusDays(2)).copy(title = "Soup night")
        val tasks = DayItem(DayKind.Todo, title = "Kitchen jobs", rows = listOf(DayRow("Wash up")))
        val days = listOf(current, past, tasks).mapIndexed { index, entry ->
            val key = index.toString().padStart(16, '0')
            SharedDay("event-$index", requireNotNull(entry.forChat(key)), setOf("event-$index"))
        }
        val session = TogetherSession(null, "")
        show { SharedDayBoard(session, days, null, false) }
        ui.onNodeWithText("Kitchen jobs").assertExists()
        choose("Shared calendar")
        ui.onNodeWithTag("day_" + today).performScrollTo().performClick()
        ui.onNodeWithText("Pasta night").assertExists()
        ui.onNodeWithText("Soup night").assertDoesNotExist()
        ui.onNodeWithText("Kitchen jobs").assertDoesNotExist()
        choose("All dates")
        ui.onNodeWithText("Soup night").assertExists()
        choose("Kitchen jobs")
        ui.runOnIdle { assertEquals("event-2", session.dayRoot) }
    }

    @Test fun memoryPickerMakesBoundedOpaqueCopyAndRejectsInvalidImages() {
        val bitmap = Bitmap.createBitmap(1400, 700, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.TRANSPARENT)
        val output = ByteArrayOutputStream()
        try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
        finally { bitmap.recycle() }
        val input = output.toByteArray()
        val original = input.copyOf()
        val encoded = dayMemoryPreview(input)
        assertArrayEquals(original, input)
        val jpeg = Base64.getDecoder().decode(encoded)
        assertTrue(jpeg.size in 1..DAY_PHOTO_MAX)
        val preview = requireNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size))
        try {
            assertTrue(preview.width in 1..480)
            assertTrue(preview.height in 1..240)
            val pixel = preview.getPixel(4,4)
            assertTrue(Color.red(pixel) >= 250 && Color.blue(pixel) >= 250 && Color.green(pixel) >= 250)
            assertEquals(255, Color.alpha(pixel))
        } finally { preview.recycle() }
        val memory = blankDay(DayKind.Memory).copy(title = "Picture", photo = encoded)
        assertTrue(memory.valid())
        assertNull(memory.forChat("ab00112233445566"))
        assertTrue(runCatching { dayMemoryPreview("invalid".encodeToByteArray()) }.isFailure)
    }

    @Test fun photoUriIsConsumableOnceAndNeverLogged() {
        val target = DayPhotoTarget("owner", "store", null, 1234L, 50L)
        val uri = android.net.Uri.parse("content://example.invalid/photo/1")
        val pending = DayPhotoReturn(target, uri)
        assertTrue(pending.available)
        assertFalse(pending.toString().contains("example.invalid"))
        assertEquals(uri, pending.takeOnce())
        assertFalse(pending.available)
        assertNull(pending.takeOnce())
    }
}
