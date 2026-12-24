// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.keyboard

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeyboardPrivacyTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext

    @Test fun manifestIsOfflineAndServiceRequiresAndroidBinding() {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        assertTrue(info.requestedPermissions.isNullOrEmpty())
        val service = app.packageManager.getServiceInfo(ComponentName(app, VellivexInputMethod::class.java), 0)
        assertEquals(Manifest.permission.BIND_INPUT_METHOD, service.permission)
        assertTrue(service.exported)
    }

    @Test fun passwordPanelRejectsEditableViewsAndCannotSaveTypedInput() {
        val prefs = app.getSharedPreferences(KEYBOARD_PREFS, Context.MODE_PRIVATE)
        val old = prefs.all.toMap()
        instrumentation.runOnMainSync {
            val keys = SecureKeyLayout(KeyOptions(previews = true, trigger = ShuffleTrigger.Each),
                secure = false, pin = true, password = true)
            var result = ""
            val panel = SecureKeyPanel(app, keys, secret = true, insert = { result += it; true },
                backspace = { result = result.dropLast(1) }, actionLabel = "Done", action = {})
            fun children(view: View): List<View> = listOf(view) +
                if (view is ViewGroup) (0 until view.childCount).flatMap { children(view.getChildAt(it)) } else emptyList()
            fun press(description: String) = children(panel).single { it.contentDescription == description }.performClick()
            assertFalse(panel.isSaveEnabled)
            assertFalse(children(panel).any { it.onCheckIsTextEditor() })
            assertTrue(children(panel).filterIsInstance<TextView>().none { it.isSaveEnabled })
            val before = keys.rows()
            press("7")
            assertEquals("7", result)
            assertNotEquals(before, keys.rows())
            press("3")
            assertEquals("73", result)
            press("Backspace")
            assertEquals("7", result)
            press("Hide keys")
            assertFalse(children(panel).any { it.contentDescription == "7" })
            press("Show keys")
            assertTrue(children(panel).any { it.contentDescription == "7" })
        }
        assertEquals(old, prefs.all)
    }
}
