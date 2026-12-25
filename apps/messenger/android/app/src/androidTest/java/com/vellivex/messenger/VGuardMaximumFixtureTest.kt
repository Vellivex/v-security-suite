// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

/** Isolated CI debug APK only. No test grant, key or endpoint is injected into the release. */
@RunWith(AndroidJUnit4::class)
class VGuardMaximumFixtureTest {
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
                assertTrue(VGuardMaximum.change(app,owner,pin,true) { true })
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
