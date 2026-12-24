package com.vellivex.messenger

import android.accessibilityservice.AccessibilityService
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.ImeAction
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class MessengerAppLockFlowTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private lateinit var store: MessengerAppLockStore
    private var enrolledForTest = false

    @Before
    fun enableFixturePin() {
        store = MessengerAppLockStore(context)
        assumeFalse("The app already has an App Lock PIN", store.enabled)
        assumeFalse("This flow needs the empty onboarding screen", MessengerSessionStore(context, "default").exists())
        enrolledForTest = store.enroll(TEST_PIN)
        assertTrue("Could not enable the fixture PIN", enrolledForTest)
    }

    @After
    fun removeFixturePin() {
        if (enrolledForTest) assertTrue("Could not remove the fixture PIN", store.disable(TEST_PIN))
    }

    @Test
    fun launcherRequiresCorrectPinAndRelocksAfterBackgroundAndRecreation() {
        val launcher = Intent.makeMainActivity(ComponentName(context, MainActivity::class.java))
        ActivityScenario.launch<MainActivity>(launcher).use { scenario ->
            assertLocked()
            compose.onNodeWithTag("app_lock_logo").assertIsDisplayed()
            scenario.onActivity { activity ->
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    assertEquals(android.view.View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS,
                        activity.window.decorView.importantForContentCapture)
                }
                val flags = activity.window.attributes.flags
                assertTrue("The task preview must be protected", flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
            enterPin("000001")
            waitForText("Incorrect PIN. Try again.")
            assertLocked()
            unlockToOnboarding()

            // An in-app window can take focus without sending the user out of Messenger.
            lateinit var dialog: AlertDialog
            scenario.onActivity { activity ->
                dialog = AlertDialog.Builder(activity).setMessage("Fixture confirmation")
                    .setPositiveButton(android.R.string.ok, null).create()
                dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                dialog.show()
            }
            try {
                compose.waitUntil(10_000) {
                    var dialogHasFocus = false
                    scenario.onActivity { dialogHasFocus = dialog.window?.decorView?.hasWindowFocus() == true }
                    dialogHasFocus
                }
            } finally {
                scenario.onActivity { dialog.dismiss() }
            }
            waitForText("Email address")
            compose.onNodeWithText("Messenger is locked").assertDoesNotExist()

            assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            compose.waitUntil(10_000) { scenario.state == Lifecycle.State.CREATED }
            context.startActivity(Intent(launcher).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            assertLocked()
            unlockToOnboarding()

            scenario.recreate()
            assertLocked()
        }
    }

    @Test
    fun userLeaveHintAndPartialPauseKeepUnlockedContent() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertLocked()
            unlockToOnboarding()

            scenario.onActivity(instrumentation::callActivityOnUserLeaving)
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            compose.waitForIdle()
            assertFalse("A leave hint locked the visible Messenger activity",
                compose.onAllNodes(hasText("Messenger is locked")).fetchSemanticsNodes().isNotEmpty())
            assertOnboardingVisible()

            scenario.onActivity(instrumentation::callActivityOnUserLeaving)
            scenario.moveToState(Lifecycle.State.STARTED)
            assertEquals(Lifecycle.State.STARTED, scenario.state)
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertOnboardingVisible()
        }
    }

    @Test
    fun turningScreenOffRequiresPinAfterWake() {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        assumeFalse("This test must be able to dismiss the device lock after waking", keyguard.isDeviceSecure)
        val power = context.getSystemService(PowerManager::class.java)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertLocked()
            unlockToOnboarding()
            try {
                runShell("input keyevent KEYCODE_SLEEP")
                compose.waitUntil(10_000) { !power.isInteractive }
            } finally {
                runShell("input keyevent KEYCODE_WAKEUP")
                runShell("wm dismiss-keyguard")
            }
            compose.waitUntil(10_000) { power.isInteractive && !keyguard.isKeyguardLocked }
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertLocked()
        }
    }

    @Test
    fun invitationAndMessageNotificationEntryStayBehindPin() {
        val invitation = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://www.vellivex.com/invite#/@fixture:messenger.vellivex.com"),
            context,
            MainActivity::class.java,
        )
        ActivityScenario.launch<MainActivity>(invitation).use {
            assertLocked()
            compose.onNodeWithText("Start a conversation").assertDoesNotExist()
        }

        // The generic incoming-message notification opens MainActivity using these flags.
        val messageIntent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        ActivityScenario.launch<MainActivity>(messageIntent).use {
            assertLocked()
            unlockToOnboarding()
        }
    }

    @Test
    fun keyboardDoneRequiresACompleteCorrectPinAndDoesNotUnlockOnEntry() {
        ActivityScenario.launch(MainActivity::class.java).use {
            assertLocked()
            val field = compose.onNodeWithTag("app_lock_pin").performClick()
            val submit = compose.onNodeWithTag("app_lock_submit")
            assertEquals(ImeAction.Done, field.fetchSemanticsNode().config[SemanticsProperties.ImeAction])
            field.performTextReplacement(TEST_PIN.dropLast(1))
            field.performImeAction()
            submit.assertIsNotEnabled()
            // An incomplete entry must stay editable without counting as a failed attempt.
            assertEquals(TEST_PIN.length - 1, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].length)
            compose.onNodeWithText("Incorrect PIN. Try again.").assertDoesNotExist()
            assertLocked()

            field.performTextReplacement("000001")
            field.performImeAction()
            waitForText("Incorrect PIN. Try again.")
            assertLocked()
            submit.assertIsNotEnabled()
            field.performTextReplacement(TEST_PIN)
            submit.assertIsEnabled()
            assertLocked()
            field.performImeAction()
            assertOnboardingVisible()
        }
    }

    @Test fun coverOpensOnlyLocalNotesAndRelocksOnPauseAndRecreation() {
        assertTrue(store.setCoverPin(TEST_PIN, "830956", "830956"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertLocked()
            enterPin("830956")
            waitForText("Saved notes")
            compose.onNodeWithText("Email address").assertDoesNotExist()
            compose.onNodeWithText("Shopping").performClick()
            waitForText("Bread, milk and coffee")
            assertTrue(store.quietUntilPin)
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertLocked()
            enterPin("830956")
            waitForText("Saved notes")
            scenario.recreate()
            assertLocked()
            unlockToOnboarding()
            assertFalse(store.quietUntilPin)
        }
    }

    @Test fun strictPauseRelocksWhereNormalModeWouldOnlyCover() {
        assertTrue(store.setLockOnPause(TEST_PIN, true))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertLocked()
            unlockToOnboarding()
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertLocked()
        }
    }

    private fun enterPin(digits: String) {
        compose.onNodeWithTag("app_lock_pin").performTextReplacement(digits)
        compose.onNodeWithTag("app_lock_submit").performClick()
    }

    private fun assertLocked() {
        waitForText("Messenger is locked")
        compose.onNodeWithText("Messenger is locked").assertIsDisplayed()
        compose.onNodeWithText("Email address").assertDoesNotExist()
        compose.onNodeWithText("Messages").assertDoesNotExist()
    }

    private fun unlockToOnboarding() {
        enterPin(TEST_PIN)
        assertOnboardingVisible()
    }

    private fun assertOnboardingVisible() {
        waitForText("Email address")
        compose.onNodeWithText("Email address").assertIsDisplayed()
        compose.onNodeWithText("Messenger is locked").assertDoesNotExist()
    }

    private fun runShell(command: String) {
        val output = instrumentation.uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
    }

    private fun waitForText(value: String) {
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(value)).fetchSemanticsNodes().isNotEmpty() }
    }

    private companion object {
        const val TEST_PIN = "536824"
    }
}
