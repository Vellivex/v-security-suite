package com.vellivex.messenger

import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerToolProfileTest {
    @Test fun pickerStateDropsSupersededBytesAndConsumesExactOwnerRequestOnce() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val files = MessengerToolFileState()
            val bytes = byteArrayOf(2, 3)
            val original = ToolFileRequest("@first:local.test", HardenedTool.Decoy, bytes)
            files.begin(original)
            files.complete(original, android.net.Uri.parse("content://example.test/selected"))
            val first = requireNotNull(files.result)
            val replacement = ToolFileRequest("@second:local.test", HardenedTool.CipherScanner)
            files.begin(replacement)
            assertArrayEquals(byteArrayOf(0, 0), bytes)
            files.complete(original, android.net.Uri.parse("content://example.test/stale"))
            assertNull(files.result)
            files.complete(replacement, null)
            assertFalse(files.take(first))
            val second = requireNotNull(files.result)
            assertEquals("@second:local.test", second.request.owner)
            assertEquals(HardenedTool.CipherScanner, second.request.tool)
            assertTrue(files.take(second))
            assertFalse(files.take(second))
            assertNull(files.result)
        }
    }

    @Test fun unavailableProviderRetiresOldSessionAndRetriesAfterIndependentMatrixDeletion() {
        val root = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "tool-journal-" + java.util.UUID.randomUUID()).also { assertTrue(it.mkdirs()) }
        try {
            val journal = HardenedProfileJournal(root)
            val old = journal.generation { fail("A fresh install has nothing to delete"); false }
            assertTrue(journal.retire())
            assertFalse(journal.finish { false })
            assertTrue(journal.pending)
            java.io.File(root, "messenger/default").deleteRecursively()
            val reopened = HardenedProfileJournal(root)
            assertTrue(reopened.pending)
            assertTrue(runCatching { reopened.generation { false } }.isFailure)
            var attempts = 0
            val fresh = reopened.generation { attempts++; true }
            assertEquals(1, attempts)
            assertNotEquals(old, fresh)
            assertFalse(reopened.pending)
        } finally { root.deleteRecursively() }
    }

    @Test fun separateOwnersAndPurgeSignedInWebState() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val uuid = java.util.UUID.randomUUID().toString()
        val owners = listOf("@first-$uuid:local.test", "@second-$uuid:local.test")
        val profiles = mutableListOf<String>()
        val cookieSet = java.util.concurrent.CountDownLatch(owners.size)
        val origin = "https://tool.local.test/"
        instrumentation.runOnMainSync {
            assertTrue("This device must support account-isolated WebView profiles", supportsHardenedWebProfiles())
            val store = ProfileStore.getInstance()
            for ((index, owner) in owners.withIndex()) {
                val before = store.allProfileNames.toSet()
                val view = WebView(context)
                try {
                    attachHardenedWebProfile(view, owner)
                    profiles += (store.allProfileNames.toSet() - before).single()
                    val cookies = WebViewCompat.getProfile(view).cookieManager
                    assertNull(cookies.getCookie(origin))
                    cookies.setCookie(origin, "owner=test$index; Secure; HttpOnly; Path=/") { cookieSet.countDown() }
                } finally { view.destroy() }
            }
            assertNotEquals(profiles[0], profiles[1])
            assertFalse(profiles.any { uuid in it })
        }
        assertTrue(cookieSet.await(8, java.util.concurrent.TimeUnit.SECONDS))
        instrumentation.runOnMainSync {
            for ((index, name) in profiles.withIndex()) {
                assertEquals("owner=test$index", ProfileStore.getInstance().getProfile(name)!!.cookieManager.getCookie(origin))
            }
        }
        assertTrue(runBlocking { clearHardenedWebProfiles(context) })
        instrumentation.runOnMainSync {
            val store = ProfileStore.getInstance()
            for (name in profiles.filter { it in store.allProfileNames }) {
                assertNull("Authentication must clear immediately, including in provider-retained shells",
                    store.getProfile(name)?.cookieManager?.getCookie(origin))
            }
            val before = store.allProfileNames.toSet()
            val view = WebView(context)
            try {
                val journal = HardenedProfileJournal(context.noBackupFilesDir)
                if (journal.pending) {
                    // Older providers can finish their full wipe only after releasing loaded profiles.
                    assertTrue(runCatching { attachHardenedWebProfile(view, owners.first()) }.isFailure)
                } else {
                    attachHardenedWebProfile(view, owners.first())
                    assertFalse((store.allProfileNames.toSet() - before).single() in profiles)
                    assertNull(WebViewCompat.getProfile(view).cookieManager.getCookie(origin))
                }
            } finally { view.destroy() }
        }
        assertTrue(runBlocking { clearHardenedWebProfiles(context) })
    }
}
