// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.keyboard

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.*
import org.junit.Test
import java.security.SecureRandom

class SecureKeyLayoutTest {
    @Test fun everyLayoutPreservesTheCompleteKeySetAndSingleTouch() {
        for (language in KeyLanguage.entries) {
            val options = KeyOptions(language = language)
            for (page in KeyPage.entries) {
                val pin = page == KeyPage.Pin
                val fixed = SecureKeyLayout(options, false, pin)
                fixed.show(page)
                val standard = fixed.rows()
                assertFalse(fixed.shuffle())
                val keys = SecureKeyLayout(options, true, pin)
                keys.show(page)
                repeat(30) {
                    val before = keys.rows()
                    assertNotEquals(standard, before)
                    assertEquals(standard.flatten().sorted(), before.flatten().sorted())
                    assertEquals(standard.map { it.size }, before.map { it.size })
                    repeat(5) { assertEquals(before, keys.rows()) }
                    assertTrue(keys.shuffle())
                    assertNotEquals(before, keys.rows())
                }
            }
        }
    }

    @Test fun setupAndEntryPasswordFieldsAlwaysStaySecure() {
        val keys = SecureKeyLayout(KeyOptions(), false, pin = true, password = true)
        assertTrue(keys.secure)
        assertFalse(keys.toggleSecure())
        keys.show(KeyPage.Letters)
        assertEquals(KeyPage.Pin, keys.page)
        assertEquals("0123456789", keys.rows().flatten().sorted().joinToString(""))
        for (variation in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) {
            val field = KeyField.resolve(InputType.TYPE_CLASS_TEXT or variation, 0)
            assertTrue(field.password)
            assertFalse(field.numeric)
        }
        val number = KeyField.resolve(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, 0)
        assertTrue(number.password && number.numeric)
        assertFalse(KeyField.resolve(InputType.TYPE_CLASS_TEXT, 0).password)
    }

    @Test fun everyTriggerHasADistinctLifecycle() {
        fun keys(trigger: ShuffleTrigger) = SecureKeyLayout(KeyOptions(trigger = trigger, interval = 3), true)
        val manual = keys(ShuffleTrigger.Manual)
        assertFalse(manual.opened())
        assertFalse(manual.sent())
        assertFalse(manual.committed())
        assertTrue(manual.shuffle())
        val interval = keys(ShuffleTrigger.Interval)
        repeat(3) {
            assertFalse(interval.committed())
            assertFalse(interval.committed())
            assertTrue(interval.committed())
        }
        assertFalse(interval.committed())
        interval.clear()
        assertFalse(interval.committed())
        assertFalse(interval.committed())
        assertTrue(interval.committed())
        val perKey = keys(ShuffleTrigger.Each)
        repeat(5) { assertTrue(perKey.committed()) }
        val open = keys(ShuffleTrigger.Open)
        assertTrue(open.opened())
        assertFalse(open.sent())
        val send = keys(ShuffleTrigger.Send)
        assertFalse(send.opened())
        assertTrue(send.sent())
        assertTrue(send.opened(sendAvailable = false))
        assertFalse(send.committed())
        val hiddenSend = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        assertEquals(EditorInfo.IME_ACTION_NONE, KeyField.resolve(InputType.TYPE_CLASS_TEXT, hiddenSend).action)
    }

    @Test fun appearanceAndCountersHaveBounds() {
        for (bad in listOf(0, 1, 101)) assertTrue(runCatching { KeyOptions(interval = bad) }.isFailure)
        assertTrue(runCatching { KeyOptions(height = 0) }.isFailure)
        assertTrue(runCatching { KeyOptions(opacity = 0) }.isFailure)
        assertFalse(KeyOptions().previews || KeyOptions().sound || KeyOptions().vibrate || KeyOptions().animate)
    }

    @Test fun appPreferenceContainsNoPackageOrFieldText() {
        assertEquals(appPreference("one"), appPreference("one"))
        assertNotEquals(appPreference("one"), appPreference("two"))
        assertFalse(appPreference("com.example.notes").contains("example"))
    }

    @Test fun repeatedRandomResultKeepsPinComplete() {
        val identity = object : SecureRandom() {
            override fun nextInt(bound: Int) = bound - 1
        }
        val keys = SecureKeyLayout(KeyOptions(), true, pin = true, random = identity)
        repeat(5) {
            val before = keys.rows()
            keys.shuffle()
            assertNotEquals(before, keys.rows())
            assertEquals("0123456789", keys.rows().flatten().sorted().joinToString(""))
        }
    }
}
