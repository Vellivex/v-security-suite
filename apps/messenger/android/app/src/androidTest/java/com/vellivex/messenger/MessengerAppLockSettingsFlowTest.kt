package com.vellivex.messenger

import android.util.AtomicFile
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.fragment.app.FragmentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class MessengerAppLockSettingsFlowTest {
    // Lock state arrives from the IO dispatcher and updates the dialog on the UI test clock.
    @get:Rule val compose = createAndroidComposeRule<FragmentActivity>(effectContext = StandardTestDispatcher())

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val namespace = "settings-${UUID.randomUUID()}"

    @After
    fun removeTestRecord() {
        AtomicFile(File(context.noBackupFilesDir, "messenger-app-lock-$namespace")).delete()
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry("com.vellivex.messenger.app-lock.$namespace")
        }
    }

    @Test
    fun enrollingChangingAndRemovingPinRequireMatchingCredentials() {
        val store = MessengerAppLockStore(context, namespace)
        assertFalse("The isolated fixture must start without an App Lock record", store.enabled)
        val biometric = compose.runOnUiThread { MessengerBiometricUnlock(compose.activity, namespace) }
        compose.setContent {
            MaterialTheme {
                MessengerAppLockSettings(store, biometric, canUseBiometrics = false,
                    onSettingsChanged = {}, onClose = {})
            }
        }
        waitFor("App Lock is off")
        choose("Set up PIN")
        setField("New PIN", FIRST)
        setField("Confirm new PIN", SECOND)
        submit("Save PIN")
        waitFor("The PINs didn’t match. Confirm your new PIN again.")
        assertFalse(store.enabled)
        setField("Confirm new PIN", FIRST)
        submit("Save PIN")
        waitFor("App Lock is on")

        choose("Change PIN")
        setField("Current PIN", WRONG)
        setField("New PIN", SECOND)
        setField("Confirm new PIN", SECOND)
        submit("Save PIN")
        waitFor(FAILED_CHANGE)
        assertTrue(store.verify(FIRST))
        setField("Current PIN", FIRST)
        submit("Save PIN")
        waitFor("App Lock is on")
        assertFalse(store.verify(FIRST))
        assertTrue(store.verify(SECOND))

        choose("Turn off App Lock")
        setField("Current PIN", FIRST)
        submit("Confirm")
        waitFor(FAILED_CHANGE)
        assertTrue(store.enabled)
        setField("Current PIN", SECOND)
        submit("Confirm")
        waitFor("App Lock is off")
        assertFalse(MessengerAppLockStore(context, namespace).enabled)
    }

    @Test
    fun callAnswerSwitchRequiresTheNormalPinInBothDirections() {
        val store = MessengerAppLockStore(context, namespace)
        assertTrue(store.enroll(FIRST))
        val biometric = compose.runOnUiThread { MessengerBiometricUnlock(compose.activity, namespace) }
        compose.setContent {
            MaterialTheme {
                MessengerAppLockSettings(store, biometric, canUseBiometrics = false,
                    onSettingsChanged = {}, onClose = {})
            }
        }
        val label = "Answer calls without app PIN"
        waitFor(label)
        compose.onNodeWithText(label).assertIsOff()
        choose(label)
        waitFor("Allow calls without app PIN?")
        setField("Current PIN", WRONG)
        submit("Confirm")
        waitFor(FAILED_CHANGE)
        assertFalse(store.allowCallAnswer)
        setField("Current PIN", FIRST)
        submit("Confirm")
        waitFor(label)
        compose.onNodeWithText(label).assertIsOn()
        assertTrue(MessengerAppLockStore(context, namespace).allowCallAnswer)
        choose(label)
        waitFor("Require App Lock for calls?")
        setField("Current PIN", FIRST)
        submit("Confirm")
        waitFor(label)
        compose.onNodeWithText(label).assertIsOff()
        assertFalse(store.allowCallAnswer)
        assertTrue(store.enabled)
    }

    private fun choose(label: String) {
        compose.onNodeWithText(label).performScrollTo().performClick()
    }

    private fun submit(label: String) {
        compose.onNodeWithText(label).performClick()
    }

    private fun setField(label: String, digits: String) {
        compose.onNode(hasSetTextAction() and hasText(label)).performScrollTo().performTextReplacement(digits)
    }

    private fun waitFor(label: String) {
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() }
    }

    private companion object {
        const val FIRST = "328519"
        const val SECOND = "914683"
        const val WRONG = "000001"
        const val FAILED_CHANGE = "Couldn’t confirm the PIN or save this change. Try again."
    }
}
