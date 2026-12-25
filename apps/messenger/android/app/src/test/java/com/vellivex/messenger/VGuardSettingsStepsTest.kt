// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class VGuardSettingsStepsTest {
    private val security = Settings.ACTION_SECURITY_SETTINGS
    private val privacy = Settings.ACTION_PRIVACY_SETTINGS
    private val wifi = Settings.ACTION_WIFI_SETTINGS
    private fun row(action: String?) = VGuardFinding("private-id", "Private heading",
        VGuardStatus.UNKNOWN, "sensitive.example.package", action)

    @Test fun startsAtOpenedPageAndWrapsInScanOrderWithoutDuplicates() {
        val rows = listOf(security, privacy, wifi, security, null, wifi, "example.action").map(::row)
        val start = requireNotNull(VGuardSettingsSteps.start(rows, wifi))
        assertEquals(listOf(wifi, security, privacy), start.actions)
        assertEquals(setOf(wifi), start.visited)
        assertEquals(wifi, start.last)
    }

    @Test fun filtersAllButTheSettingsPagesUsedByVGuard() {
        val categories = listOf(security, privacy, wifi, Settings.ACTION_ACCESSIBILITY_SETTINGS,
            Settings.ACTION_INPUT_METHOD_SETTINGS, Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Settings.ACTION_APPLICATION_SETTINGS,
            Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS,
            Settings.ACTION_VPN_SETTINGS, Settings.ACTION_SETTINGS)
        val rows = (categories + listOf(Settings.ACTION_DATE_SETTINGS, "android.settings.UNKNOWN",
            "https://example.test", "private", null, security + " ")).map(::row)
        assertEquals(categories, VGuardSettingsSteps.start(rows, security)?.actions)
    }

    @Test fun rejectsAbsentOrUnrecognisedFirstPage() {
        val rows = listOf(row(null), row(wifi), row(Settings.ACTION_DATE_SETTINGS))
        assertNull(VGuardSettingsSteps.start(emptyList(), wifi))
        assertNull(VGuardSettingsSteps.start(rows, privacy))
        assertNull(VGuardSettingsSteps.start(rows, Settings.ACTION_DATE_SETTINGS))
        assertNull(VGuardSettingsSteps.start(rows, "private-id"))
        assertNull(VGuardSettingsSteps.start(rows, ""))
    }

    @Test fun openingAndReopeningOnlyChangesVisitedPagesAndLast() {
        val start = requireNotNull(VGuardSettingsSteps.start(listOf(security, privacy, wifi).map(::row), security))
        val second = requireNotNull(start.opened(wifi))
        val again = requireNotNull(second.opened(security))
        assertEquals(setOf(security), start.visited)
        assertEquals(wifi, second.last)
        assertEquals(security, again.last)
        assertEquals(setOf(wifi, security), again.visited)
        assertEquals(again, again.opened(security))
        assertEquals(start.actions, again.actions)
        assertEquals(start.actions.toSet(), again.opened(privacy)?.visited)
    }

    @Test fun cannotAddAnotherActionOrUseMalformedSteps() {
        val only = requireNotNull(VGuardSettingsSteps.start(listOf(row(wifi)), wifi))
        assertNull(only.opened(privacy))
        assertNull(only.opened("example.action"))
        assertNull(only.copy(last = security).opened(wifi))
        assertNull(only.copy(visited = setOf(wifi, privacy)).opened(wifi))
        assertNull(only.copy(actions = listOf(wifi, wifi)).opened(wifi))
        assertNull(only.copy(actions = listOf(wifi, "example.action")).opened(wifi))
    }

    @Test fun keepsOnlyCategoryKeysEvenIfFindingDetailsOrStatusesChange() {
        val original = row(wifi)
        val altered = original.copy(id = "different", title = "Other title", status = VGuardStatus.REVIEW,
            detail = "@other:example.test")
        val steps = requireNotNull(VGuardSettingsSteps.start(listOf(original), wifi))
        assertEquals(steps, VGuardSettingsSteps.start(listOf(altered), wifi))
        for (value in listOf(original.id, original.title, original.detail, original.status.name)) {
            assertFalse(steps.toString().contains(value))
        }
    }
}
