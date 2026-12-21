package com.vellivex.messenger

import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

/** Exercises a synthetic sign-in in its own namespace. No tree grants, accounts or worker are needed. */
@RunWith(AndroidJUnit4::class)
class MessengerHistoryScheduleTest {
    @get:Rule val compose = createComposeRule()

    @Test fun includingARestoredArchiveIsExplicitAndCannotOutliveTheSelection() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MessengerApplication
        val request = HistorySelection("@archive:chat.example", HistoryAction.Schedule,
            Uri.parse("content://documents.test/tree/fixture"), store = UUID.randomUUID().toString())
        var available by mutableStateOf(false)
        compose.setContent {
            MaterialTheme { HistoryScheduleSetup(app.repository, request, available) {} }
        }
        val option = compose.onNodeWithText("Include this phone’s restored archive")
        val field = compose.onNode(hasSetTextAction() and hasText("Existing archive code"))
        val warning = compose.onNodeWithText("Use the 64-character code from the existing archive.", substring = true)
        option.assertDoesNotExist()
        compose.runOnIdle { available = true }
        option.performScrollTo().assertIsOff()
        field.assertDoesNotExist()
        option.performClick().assertIsOn()
        field.performScrollTo().performTextReplacement("x".repeat(64))
        warning.assertExists()
        option.performScrollTo().performClick().assertIsOff()
        field.assertDoesNotExist()
        option.performClick().assertIsOn()
        warning.assertDoesNotExist()
        field.performScrollTo().performTextReplacement(newHistoryCode())
        compose.runOnIdle { available = false }
        option.assertDoesNotExist()
        field.assertDoesNotExist()
        compose.runOnIdle { available = true }
        option.assertIsOff()
        compose.onNodeWithText("I saved the code").performScrollTo().performClick()
        compose.onNodeWithText("Enable daily backups").assertIsNotEnabled()
    }

    @Test fun scheduleIsEncryptedWithTheCurrentSignInAndCannotBeReplayedAfterSignOut() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "history-" + UUID.randomUUID()
        val owner = "@archive:chat.example"
        val sessions = MessengerSessionStore(context, namespace)
        val record = sessions.newSession(Session(accessToken = "synthetic", refreshToken = null,
            userId = owner, deviceId = "fixture", homeserverUrl = "https://chat.example",
            oauthData = null, slidingSyncVersion = SlidingSyncVersion.NATIVE))
        val oldPlan = HistoryPlan(UUID.randomUUID(), owner, "content://documents.test/tree/hidden", newHistoryCode())
        val source = ScheduledArchive(newHistoryCode(), ByteArray(32) { it.toByte() })
        val plan = HistoryPlan(UUID.randomUUID(), owner, oldPlan.folder, newHistoryCode(), archive = source)
        try {
            sessions.write(record)
            val directory = sessions.sdkDirectory(record)
            val store = HistoryPlanStore(context, record.storeId, namespace)
            assertNull(store.load())
            store.save(oldPlan)
            assertNull(checkNotNull(store.load()).archive)
            store.save(plan)
            val file = directory.resolve("history-plan.gcm")
            val blob = file.readBytes()
            val disk = blob.decodeToString()
            assertFalse(disk.contains(plan.folder))
            assertFalse(disk.contains(plan.owner))
            assertFalse(disk.contains(plan.code))
            assertFalse(disk.contains(source.code))
            val loaded = checkNotNull(HistoryPlanStore(context, record.storeId, namespace).load())
            assertTrue(loaded.matches(plan.job, owner))
            assertFalse(loaded.matches(oldPlan.job, owner))
            val restored = checkNotNull(loaded.archive)
            assertTrue(confirmedHistoryCode(source.code, restored.code))
            assertTrue(restored.matches(source.digest))
            assertTrue(confirmedHistoryCode(plan.code, loaded.code))
            store.save(plan)
            assertFalse(file.readBytes().contentEquals(blob))
            val other = UUID.randomUUID().toString()
            val otherDir = directory.parentFile!!.resolve(other)
            assertTrue(otherDir.mkdirs())
            otherDir.resolve(file.name).writeBytes(blob)
            assertTrue(runCatching { HistoryPlanStore(context, other, namespace).load() }.isFailure)
            file.writeBytes(blob.clone().also { it[15] = (it[15].toInt() xor 1).toByte() })
            assertTrue(runCatching { store.load() }.isFailure)
            store.clear()
            assertNull(store.load())
            store.save(plan)
            sessions.clear()
            assertFalse(file.exists())
            assertNull(store.load())
            // Even if a stale copy were put back under the old path, the retired key is gone.
            sessions.write(record)
            sessions.sdkDirectory(record)
            file.writeBytes(blob)
            assertTrue(runCatching { store.load() }.isFailure)
        } finally {
            record.storeKey.fill(0)
            sessions.clear()
        }
    }
}
