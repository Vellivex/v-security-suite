// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerSecureKeyboardTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs get() = app.getSharedPreferences("message_alert_settings", Context.MODE_PRIVATE)

    private fun optedIn(key: String, check: () -> Unit) {
        val before = prefs.all[key] as? Boolean
        try {
            assertTrue(prefs.edit().putBoolean(key, true).commit())
            check()
        } finally {
            val edit = prefs.edit()
            if (before == null) edit.remove(key) else edit.putBoolean(key, before)
            assertTrue(edit.commit())
        }
    }

    @Test fun optedInPinsAndCodesNeverExposeAnEditableOrAutoSubmit() {
        optedIn(SCRAMBLE_PIN) {
            var submitted = false
            compose.setContent {
                MaterialTheme {
                    var code by remember { mutableStateOf("") }
                    PinField("Fixture PIN", code, { code = it }, true, onDone = { submitted = true })
                }
            }
            compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
            compose.onNodeWithText("Fixture PIN · Secure entry").performClick()
            compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
            compose.onNodeWithText("Cancel").performClick()
            compose.runOnIdle { assertFalse(submitted) }
        }
    }

    @Test fun passwordInputRemainsMaskedWithoutASystemKeyboard() {
        optedIn(SECURE_PASSWORD) {
            compose.setContent {
                MaterialTheme {
                    if (!secureSecretField("Recovery key", "dummy-value", {}, true, 96))
                        OutlinedTextField("dummy-value", {})
                }
            }
            compose.onNodeWithText("Recovery key", substring = true).performClick()
            compose.onNodeWithText("dummy-value", substring = true).assertDoesNotExist()
            compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
            compose.onNodeWithText("Cancel").performClick()
        }
    }

    @Test fun secureComposerRequiresConfirmationAndClearsBeforeSwitchingToAndroid() {
        val settings = MessengerKeyboardSettings(app)
        val owner = "@fixture:example.test"
        val room = "!fixture:example.test"
        val key = settings.chat(owner, room)
        assertNotEquals(key, settings.chat(owner, "!other:example.test"))
        assertNotEquals(key, settings.chat("@other:example.test", room))
        assertFalse(key.contains(room))
        optedIn(key) {
            val keyboard = ChatKeyboard(settings, owner, room)
            assertTrue(keyboard.automatic)
            var draft by mutableStateOf("fixture message")
            compose.setContent {
                MaterialTheme {
                    Row {
                        SecureComposer(keyboard, draft, { draft = it }, Modifier.weight(1f)) {
                            OutlinedTextField(draft, { draft = it })
                        }
                    }
                }
            }
            compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
            compose.onNodeWithContentDescription("Secure keyboard on").performClick()
            compose.onNodeWithText("Use Android keyboard…").performScrollTo().performClick()
            compose.onNodeWithText("Stay secure").performClick()
            compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
            compose.runOnIdle { assertEquals("fixture message", draft) }
            compose.onNodeWithText("Use Android keyboard…").performScrollTo().performClick()
            compose.onNodeWithText("Clear and switch").performClick()
            compose.runOnIdle { assertEquals("", draft); assertFalse(keyboard.active) }
            compose.onAllNodes(hasSetTextAction()).assertCountEquals(1)
        }
    }
}
