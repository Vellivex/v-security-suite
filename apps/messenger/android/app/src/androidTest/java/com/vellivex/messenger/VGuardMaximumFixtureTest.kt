// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.IntSize
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

/** Isolated CI debug APK only. No test grant, key or endpoint is injected into the release. */
@RunWith(AndroidJUnit4::class)
class VGuardMaximumFixtureTest {
    @get:Rule val compose = createComposeRule()

    private fun awaitText(value: String) {
        compose.waitUntil(15_000L) { compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
    }

    // Keep a previously computed page available to the UI across the real switch. Maximum
    // must drop it immediately even though no message, account or archive changed.
    private fun startSearch(owner: String): (Boolean) -> Unit {
        val peer = "@peer:example.test"
        val room = MessengerRoom("!chat:example.test", "Weekend plans", peer, MessengerMembership.Joined,
            true, true, contactKeyRevision = ContactKeyRevision("key"))
        val policy = MessengerSafetyPolicy()
        val state = MessengerState(userId = owner, rooms = listOf(room), connection = MessengerConnection.Synced,
            recovery = MessengerRecovery.Ready)
        val copy = HistoryLine(room.id, "Old", "\$backup", peer, 1_620_000_000_000L, "Train from town")
        val live = MessengerMessage("\$live", peer, "Train at noon", 1_620_000_001_000L, false, MessengerDelivery.Received)
        val grant = requireNotNull(RestoredChatScope.verifiedChats(state, "store", policy, true))
        val copies = RestoredChatCopies(HistoryIndex(listOf(copy), HistoryCount(1, 0, 0), owner, "store"), grant)
        var page = InboxMessagePage()
        runBlocking {
            searchInboxPage(owner, state.rooms, policy, null, "train", ChatSearchFilter.All,
                InboxSearchDepth.Recent, null, copies, read = { _, _ ->
                    LocalInboxSnapshot(emptyList(), RestoredCopyGuard(owner, "store", room.id, true).snapshot())
                }, progress = { page = it })
        }
        val actions = MessengerChatActions(reply = { _, _, _ -> }, react = { _, _, _ -> },
            earlier = { error("Search should stay local") })
        val inbox = mutableStateOf(true)
        val timeline = chatTimeline(listOf(live), listOf(copy))
        val chat = state.copy(selectedRoomId = room.id, messages = listOf(live))
        compose.setContent {
            VxTheme {
                CompositionLocalProvider(LocalHoldToRead provides true) {
                    Column {
                        Text(if (maximumChosen()) "Maximum selected" else "Manual hold")
                        if (inbox.value) {
                            InboxSearchTabs(true) {}
                            InboxMessageResults(state, state.rooms, emptyMap(), policy, "train", ChatSearchFilter.All,
                                {}, false, {}, page, copies = copies, retry = {}, open = {})
                        } else {
                            ChatSearchBar(chat, actions, rememberLazyListState(), IntSize.Zero, timeline) {}
                        }
                    }
                }
            }
        }
        awaitText("1 matching message")
        compose.onNodeWithText(copy.body).assertDoesNotExist()
        compose.runOnIdle { inbox.value = false }
        compose.onNodeWithText("Text, sender or filename").performTextInput("train")
        awaitText("1 of 2")
        return { showInbox -> compose.runOnIdle { inbox.value = showInbox } }
    }

    @Test fun realGuardRetainsRestrictionsOnLostGrantAndAdditionalPhone() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("maximumFixture") == "isolated")
        check(BuildConfig.DEBUG && Build.HARDWARE in setOf("ranchu","goldfish"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MessengerApplication
        val ticket = app.assets.open("maximum-fixture.txt").bufferedReader().use { it.readText().trim() }
        val owner = "@maximum:example.test"
        val pin = "684921"
        val sessions = MessengerSessionStore(app, "default")
        val grant = MessengerHardenedAccess(app)
        val lock = MessengerAppLockStore(app)
        check(!sessions.exists() && !lock.enabled && !VGuardMaximum.selected(app))
        val worker = Executors.newSingleThreadExecutor()
        ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 12000
            val saved = sessions.newSession(Session(accessToken = "test-local-only", refreshToken = null,
                userId = owner, deviceId = "LOCAL", homeserverUrl = "http://127.0.0.1:" + server.localPort,
                oauthData = null, slidingSyncVersion = SlidingSyncVersion.NATIVE))
            fun checkPhones(rows: String): MaximumStatus {
                val result = worker.submit<Boolean> {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader()
                        val start = reader.readLine()
                        do { val line = reader.readLine() } while (!line.isNullOrBlank())
                        val body = "{\"devices\":[" + rows + "]}"
                        socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n" + body).encodeToByteArray())
                        start == "GET /_matrix/client/v3/devices HTTP/1.1"
                    }
                }
                val state = VGuardMaximum.refresh(app, owner, true) { true }
                assertTrue(result.get(15, TimeUnit.SECONDS))
                return state
            }
            try {
                sessions.write(saved)
                val dir = sessions.sdkDirectory(saved)
                File(dir,"matrix-sdk-crypto.sqlite3").writeBytes(byteArrayOf(1))
                assertTrue(lock.enroll(pin))
                assertFalse(VGuardMaximum.change(app,owner,pin,true) { true })
                assertTrue(grant.accept(owner,ticket))
                assertFalse(VGuardMaximum.change(app,"@other:example.test",pin,true) { true })
                assertFalse(VGuardMaximum.change(app,owner,pin,true) { false })
                assertFalse(VGuardMaximum.change(app,owner,"555555",true) { true })
                assertFalse(VGuardMaximum.selected(app))
                val showInbox = startSearch(owner)
                assertTrue(VGuardMaximum.change(app,owner,pin,true) { true })
                awaitText("Maximum selected")
                compose.onNodeWithText("1 of 2").assertDoesNotExist()
                compose.onNodeWithText("Text, sender or filename").assertDoesNotExist()
                compose.onNodeWithText("train").assertDoesNotExist()
                showInbox(true)
                compose.onNodeWithContentDescription("Search in messages").assertDoesNotExist()
                compose.onNodeWithText("1 matching message").assertDoesNotExist()
                compose.onNodeWithText("Preview hidden").assertDoesNotExist()
                showInbox(false)
                assertTrue(VGuardMaximum.enabled(app,owner))
                assertTrue(VGuardMaximum.suspended(app,owner))
                assertFalse(lock.disable(pin))
                assertTrue(lock.lockOnPause)
                assertFalse(lock.allowCallAnswer)
                assertTrue(app.alertPreferences.verifiedOnly)
                assertFalse(app.alertPreferences.setVerifiedOnly(false))
                assertTrue(app.alertPreferences.verifiedOnly)
                assertTrue(app.alertPreferences.relayOnly)
                assertFalse(app.alertPreferences.setRelayOnly(false))
                assertFalse(app.alertPreferences.setPreviews(true))
                assertFalse(app.alertPreferences.quickReplies)
                val single = "{\"device_id\":\"LOCAL\"}"
                assertEquals(MaximumStatus.Active,checkPhones(single))
                assertFalse(VGuardMaximum.suspended(app,owner))
                assertTrue(VGuardMaximum.suspended(app,"@other:example.test"))
                assertEquals(MaximumStatus.ExtraDevice,checkPhones(single+",{\"device_id\":\"OTHER\"}"))
                assertTrue(VGuardMaximum.suspended(app,owner))
                assertEquals(MaximumStatus.Unknown,checkPhones(""))
                assertTrue(VGuardMaximum.suspended(app,owner))
                assertEquals(MaximumStatus.Active,checkPhones(single))
                assertTrue(File(dir,"hardened-receipt.gcm").delete())
                assertFalse(VGuardMaximum.enabled(app,owner))
                assertTrue(VGuardMaximum.restricted(app,owner))
                assertEquals(MaximumStatus.Access,VGuardMaximum.status(app,owner))
                assertTrue(VGuardMaximum.suspended(app,owner))
                assertFalse(VGuardMaximum.change(app,owner,"555555",false) { true })
                assertTrue(VGuardMaximum.change(app,owner,pin,false) { true })
                assertFalse(VGuardMaximum.selected(app))
                awaitText("Text, sender or filename")
                compose.onNodeWithText("train").assertDoesNotExist()
                compose.onNodeWithText("1 of 2").assertDoesNotExist()
                assertFalse(VGuardMaximum.change(app,owner,pin,true) { true })
            } finally {
                saved.storeKey.fill(0)
                worker.shutdownNow()
                sessions.clear()
                if (lock.enabled) lock.disable(pin)
            }
        }
    }
}
