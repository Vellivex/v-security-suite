package com.vellivex.messenger

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runAndroidComposeUiTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*

/** Exercises the shipping listener, Android notification, PIN and global group call screen with a remote Matrix account. */
@OptIn(ExperimentalTestApi::class)
internal suspend fun exerciseGroupCallAdmission(context: Context, caller: MatrixRepository, namespace: String,
    groupId: String, otherRoom: String) {
    val app = context.applicationContext as MessengerApplication
    val recipient = app.repository
    val self = requireNotNull(recipient.state.value.userId)
    val sender = requireNotNull(caller.state.value.userId)
    val relay = MessengerGroupCallTransport(context, sender, namespace)
    val ownRelay = MessengerGroupCallTransport(context, self)
    val room = requireNotNull(caller.checkedGroupCallRoom(groupId))
    val manager = context.getSystemService(NotificationManager::class.java)
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val lock = app.emergency.lock
    val pin = "653247"

    suspend fun ring(video: Boolean): MessengerGroupCall {
        val id = MessengerGroupCall.newId()
        val roster = withContext(Dispatchers.IO) { relay.create(groupId, room.members.map { it.userId }, id) }
        val call = MessengerGroupCall.new(id, roster, sender, video)
        assertTrue(caller.sendGroupCallEvent(MessengerGroupCallEvent(call, sender)))
        return call
    }
    suspend fun status(call: MessengerGroupCall) = withContext(Dispatchers.IO) {
        try { ownRelay.lease(call); 200 } catch (error: MessengerCallRelay.RelayError) { error.status }
    }
    automation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
    automation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
    automation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    assertTrue(recipient.openRoom(otherRoom))
    try {
        // Group invitations arrive from IO. Apply dialog changes on the UI test clock.
        runAndroidComposeUiTest<MainActivity>(effectContext = StandardTestDispatcher()) {
            fun awaitText(label: String) = waitUntil("Waiting for $label", 20_000) {
                onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
            }
            fun messengerAt(stage: Stage) = runOnUiThread {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage).any { it is MainActivity }
            }
            runBlocking {
                val voice = ring(false)
                try {
                    awaitText("Incoming group voice call")
                    assertEquals(otherRoom, recipient.state.value.selectedRoomId)
                    assertEquals("Receiving an invitation took a media seat", 403, status(voice))
                    onNodeWithText("Decline").performClick()
                    withTimeout(10_000) {
                        while (status(voice) != 404) {
                            mainClock.advanceTimeBy(250)
                            delay(250)
                        }
                    }
                    assertEquals(otherRoom, recipient.state.value.selectedRoomId)
                } finally { withContext(Dispatchers.IO) { runCatching { relay.end(voice.id) } } }

                val cancelled = ring(false)
                withTimeout(15_000) { recipient.incomingGroupCall.first { it?.call?.id == cancelled.id } }
                awaitText("Incoming group voice call")
                withContext(Dispatchers.IO) { relay.end(cancelled.id) }
                waitUntil(timeoutMillis = 15_000) { onAllNodesWithText("Incoming group voice call").fetchSemanticsNodes().isEmpty() }
                assertEquals(otherRoom, recipient.state.value.selectedRoomId)
                recipient.closeRoom()
                awaitText("Messages")
                assertTrue(lock.enroll(pin))
                assertTrue(MessengerBackgroundSyncService.start(context))
                waitUntil("Group background service started", 10_000) { MessengerBackgroundSyncService.running.value }
                assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                // Background alerts can start at onPause. The PIN gate engages at onStop.
                waitUntil("Messenger stopped after Home", 12_000) { messengerAt(Stage.STOPPED) }
                val video = ring(true)
                try {
                    val notice = withTimeout(20_000) {
                        var found: Notification? = null
                        while (found == null) {
                            found = manager.activeNotifications.firstOrNull { it.id == MessengerGroupCallNotifications.ID }?.notification
                            if (found == null) delay(150)
                        }
                        requireNotNull(found)
                    }
                    assertEquals(Notification.CATEGORY_CALL, notice.category)
                    assertTrue(notice.flags and Notification.FLAG_INSISTENT != 0)
                    assertTrue(notice.actions.size >= 2)
                    val text = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT).joinToString { notice.extras.getCharSequence(it).toString() }
                    assertTrue((room.members.map { it.userId } + listOf(groupId, room.title, video.id, video.epoch)).none(text::contains))
                    assertEquals(403, status(video))
                    val options = ActivityOptions.makeBasic()
                    if (Build.VERSION.SDK_INT >= 34) options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                    automation.adoptShellPermissionIdentity("android.permission.START_ACTIVITIES_FROM_BACKGROUND")
                    try { notice.contentIntent.send(context, 0, null, null, null, null, options.toBundle()) }
                    finally { automation.dropShellPermissionIdentity() }
                    awaitText("Incoming group video call")
                    awaitText("Answer")
                    assertEquals("Lock-screen call card took a media seat", 403, status(video))
                    onNodeWithText("Answer").performClick()
                    waitUntil("Group call notification reopened Messenger", 15_000) { messengerAt(Stage.RESUMED) }
                    awaitText("Messenger is locked")
                    onNodeWithText("Join").assertDoesNotExist()
                    assertNull(recipient.state.value.selectedRoomId)
                    onNodeWithTag("app_lock_pin").performTextReplacement(pin)
                    onNodeWithTag("app_lock_submit").performClick()
                    awaitText("Incoming group video call")
                    assertEquals("Unlocking took a media seat", 403, status(video))
                    assertNull(recipient.state.value.selectedRoomId)
                    onNodeWithText("Join").performClick()
                    awaitText("End call")
                    withTimeout(20_000) {
                        while (status(video) != 200) {
                            mainClock.advanceTimeBy(150)
                            delay(150)
                        }
                    }
                    assertEquals(groupId, recipient.state.value.selectedRoomId)
                    assertEquals(setOf(self), withContext(Dispatchers.IO) { ownRelay.lease(video).devices.keys })
                    onNodeWithText("End call").performClick()
                    waitUntil(timeoutMillis = 12_000) { onAllNodesWithText("End call").fetchSemanticsNodes().isEmpty() }
                    withTimeout(12_000) {
                        while (status(video) != 404) {
                            mainClock.advanceTimeBy(150)
                            delay(150)
                        }
                    }
                } finally { withContext(Dispatchers.IO) { runCatching { relay.end(video.id) } } }
            }
        }
    } finally {
        MessengerBackgroundSyncService.stop(context)
        if (lock.enabled) assertTrue(lock.disable(pin))
        assertTrue(recipient.openRoom(groupId))
    }
}
