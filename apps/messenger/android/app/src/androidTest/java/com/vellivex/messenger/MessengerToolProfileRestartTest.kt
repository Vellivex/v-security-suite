package com.vellivex.messenger

import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** These methods run in separate Android process lifetimes without clearing app data. */
@RunWith(AndroidJUnit4::class)
class MessengerToolProfileRestartTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val receipt get() = File(context.cacheDir, "retired-profile-acceptance")
    private val origin = "https://retired.local.test/"

    private fun requireSeparateProcessInvocation(method: String) {
        val selected = InstrumentationRegistry.getArguments().getString("class")
        assumeTrue("The two independent process invocations must be selected explicitly",
            selected == "${javaClass.name}#$method")
    }

    @Test fun retireRealProfile() {
        requireSeparateProcessInvocation("retireRealProfile")
        val written = CountDownLatch(1)
        val owner = "@fixture-${UUID.randomUUID()}:local.test"
        instrumentation.runOnMainSync {
            val view = WebView(context)
            try {
                val store = ProfileStore.getInstance()
                val before = store.allProfileNames.toSet()
                attachHardenedWebProfile(view, owner)
                val profile = WebViewCompat.getProfile(view)
                val name = (store.allProfileNames.toSet() - before).single()
                receipt.writeText("${android.os.Process.myPid()}\n$name\n$owner")
                profile.cookieManager.setCookie(origin, "test=fixture; Secure; HttpOnly; Path=/") { written.countDown() }
            } finally { view.destroy() }
        }
        assertTrue(written.await(8, TimeUnit.SECONDS))
        assertTrue(runBlocking { clearHardenedWebProfiles(context) })
        instrumentation.runOnMainSync {
            val old = receipt.readLines()[1]
            val store = ProfileStore.getInstance()
            if (old in store.allProfileNames) assertNull(store.getProfile(old)?.cookieManager?.getCookie(origin))
        }
    }

    @Test fun verifyColdPhysicalCleanup() {
        requireSeparateProcessInvocation("verifyColdPhysicalCleanup")
        val (oldPid, oldName, owner) = receipt.readLines()
        assertNotEquals(oldPid, android.os.Process.myPid().toString())
        assertTrue(runBlocking { finishRetiredHardenedCleanup(context) })
        instrumentation.runOnMainSync {
            val store = ProfileStore.getInstance()
            assertFalse("Retired profile must be removed at cold start", oldName in store.allProfileNames)
            val before = store.allProfileNames.toSet()
            val view = WebView(context)
            try {
                attachHardenedWebProfile(view, owner)
                val newName = (store.allProfileNames.toSet() - before).single()
                assertNotEquals(oldName, newName)
                assertNull(WebViewCompat.getProfile(view).cookieManager.getCookie(origin))
            } finally { view.destroy() }
        }
        assertTrue(runBlocking { clearHardenedWebProfiles(context) })
        assertTrue(receipt.delete())
    }
}
