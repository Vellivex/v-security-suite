package com.vellivex.messenger

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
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

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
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
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertLocked()
            scenario.onActivity { activity ->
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

            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertLocked()
            unlockToOnboarding()

            scenario.recreate()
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

        val prefs = (context.applicationContext as MessengerApplication).alertPreferences
        prefs.setEnabled(true)
        try {
            assertTrue(prefs.setCallAlerts(true))
            val ticket = requireNotNull(prefs.issueCallTicket("@alice:example.test", "!test:example.test",
                System.currentTimeMillis() + CALL_INVITE_LIFETIME))
            val callIntent = Intent(context, MainActivity::class.java)
                .setAction(MessengerBackgroundSyncService.ACTION_OPEN_CALL)
                .putExtra(MessengerBackgroundSyncService.EXTRA_CALL_TICKET, ticket)
            ActivityScenario.launch<MainActivity>(callIntent).use {
                assertLocked()
                compose.onNodeWithText("Answer").assertDoesNotExist()
            }
        } finally {
            prefs.setEnabled(false)
            prefs.setCallAlerts(false)
        }

        // The generic incoming-message notification opens MainActivity using these flags.
        val messageIntent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        ActivityScenario.launch<MainActivity>(messageIntent).use {
            assertLocked()
            unlockToOnboarding()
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
        waitForText("Email address")
        compose.onNodeWithText("Messenger is locked").assertDoesNotExist()
    }

    private fun waitForText(value: String) {
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(value)).fetchSemanticsNodes().isNotEmpty() }
    }

    private companion object {
        const val TEST_PIN = "536824"
    }
}
