package com.vellivex.messenger

import android.net.ConnectivityManager
import com.vellivex.messenger.AlertDestination.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessengerAlertReadinessTest {
    private val ready = AlertReadiness(
        sdk = 34, permission = true, allowed = true, messages = true, calls = true,
        dataSaver = ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED,
        restricted = false, batteryExempt = false, fullScreen = true,
    )

    private fun AlertReadiness.status(target: AlertDestination?): String? =
        checks(requested = true, running = true).singleOrNull { it.settings == target }?.status

    @Test fun backgroundPreferenceAndLiveServiceAreSeparateFromAndroidPermission() {
        assertEquals("Running", ready.status(null))
        assertEquals("Paused", ready.checks(requested = true, running = false).first().status)
        assertEquals("Off in Messenger", ready.checks(requested = false, running = true).first().status)
    }

    @Test fun blockedAppHasOneActionInsteadOfMisleadingChannelWarnings() {
        val blocked = ready.copy(permission = false, allowed = false, messages = false, calls = false)
        assertEquals("Permission denied", blocked.status(Notifications))
        assertEquals(listOf(null, Notifications, Data, Battery), blocked.checks(true, false).map { it.settings })
        assertEquals("Off", blocked.copy(permission = true).status(Notifications))
        assertEquals("Unknown", ready.copy(permission = null).status(Notifications))
        assertEquals("Unknown", ready.copy(allowed = null).status(Notifications))
        assertEquals("Allowed", ready.copy(sdk = 32, permission = null).status(Notifications))
    }

    @Test fun showOnlyChannelExceptionsAndRouteThemIndependently() {
        assertNull(ready.status(Messages))
        assertNull(ready.status(Calls))
        assertEquals("Off", ready.copy(messages = false).status(Messages))
        assertEquals("Unknown", ready.copy(calls = null).status(Calls))
        val blocked = ready.copy(calls = false, messages = false)
        assertEquals("Off", blocked.status(Calls))
        assertEquals("Off", blocked.status(Messages))
        assertNull(blocked.status(FullScreen))
    }

    @Test fun fullScreenAccessAffectsPresentationOnlyOnSupportedPhones() {
        assertNull(ready.copy(sdk = 33).status(FullScreen))
        assertEquals("Allowed", ready.status(FullScreen))
        assertEquals("Notification only", ready.copy(fullScreen = false).status(FullScreen))
        assertEquals("Unknown", ready.copy(fullScreen = null).status(FullScreen))
    }

    @Test fun dataSaverExceptionIsDistinctFromRestrictionOrMissingReading() {
        assertEquals("Data Saver off", ready.status(Data))
        assertEquals("Limited by Data Saver", ready.copy(dataSaver = ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED).status(Data))
        assertEquals("Data Saver exception", ready.copy(dataSaver = ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED).status(Data))
        assertEquals("Unknown", ready.copy(dataSaver = null).status(Data))
    }

    @Test fun backgroundRestrictionTakesPriorityOverBatteryOptimisation() {
        assertEquals("Background restricted", ready.copy(restricted = true, batteryExempt = true).status(Battery))
        assertEquals("Optimisation off", ready.copy(batteryExempt = true).status(Battery))
        assertEquals("Optimised", ready.copy(sdk = 27, restricted = null).status(Battery))
        assertEquals("Unknown", ready.copy(sdk = 28, restricted = null).status(Battery))
        assertEquals("Unknown", ready.copy(batteryExempt = null).status(Battery))
    }
}
