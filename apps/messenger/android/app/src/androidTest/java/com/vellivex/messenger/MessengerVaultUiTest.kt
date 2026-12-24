package com.vellivex.messenger

import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerVaultUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun encryptedOutputCanBeCheckedInRelayWithoutReenteringThePassphrase() {
        val confirmed = AtomicReference<String?>(null)
        compose.setContent {
            var envelope by remember { mutableStateOf<String?>(null) }
            MaterialTheme {
                key(envelope) {
                    MessengerVaultRelayPanel(userId = "@fixture:example.test", relay = envelope != null, onBack = {}, onUsePackage = { value ->
                        if (envelope == null) envelope = value else confirmed.set(value)
                    }, initialPackage = envelope, canUse = { true })
                }
            }
        }
        compose.onNode(hasSetTextAction() and hasText("Message")).performTextInput("Synthetic handoff")
        compose.onNode(hasSetTextAction() and hasText("Passphrase")).performTextInput("public relay test phrase")
        compose.onNodeWithText("Encrypt message").performScrollTo().performClick()
        compose.waitUntil(45_000) { compose.onAllNodes(hasText("Use in chat")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Use in chat").performScrollTo().performClick()
        compose.onNodeWithText("VRelay").assertExists()
        compose.onNodeWithText("Passphrase").assertDoesNotExist()
        compose.onNodeWithText("Check package").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("VVault package format checked.")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Use in chat").performScrollTo().performClick()
        val verified = requireNotNull(confirmed.get())
        assertEquals("Synthetic handoff", MessengerVVault.decrypt(verified, "public relay test phrase"))
    }

    @Test fun guideExplainsSeparatePhonesAndEmergencyAccessWithoutStartingSetup() {
        var closed = false
        compose.setContent { MaterialTheme { HardenedGuide { closed = true } } }
        compose.onNodeWithText("V Cipher · two phones").performScrollTo().assertExists()
        compose.onNodeWithText("Optional emergency PIN").performScrollTo().assertExists()
        compose.onNodeWithText("It requires current Hardened access", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("VNumber SMS inboxes are public", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("Back").performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test fun expiredAccessStopsAnAlreadyCheckedPackageBeingPassedToChat() {
        val envelope = MessengerVVault.encrypt("Fictional handoff", "separate test phrase")
        var permitted = true
        var sent = false
        compose.setContent {
            MaterialTheme {
                MessengerVaultRelayPanel(userId = "@fixture:example.test", relay = true, onBack = {},
                    onUsePackage = { sent = true }, initialPackage = envelope, canUse = { permitted })
            }
        }
        compose.onNodeWithText("Check package").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Use in chat")).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { permitted = false }
        compose.onNodeWithText("Use in chat").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(!sent) }
    }

    @Test fun originalBrowserModuleDecryptsNativeUnicodeEnvelope() {
        val clear = "Fictional native-to-web 🗝️"
        val phrase = "public ÄΩ test 🧪 sentence"
        val envelope = MessengerVVault.encrypt(clear, phrase)
        val browserModule = InstrumentationRegistry.getInstrumentation().context.assets.open("crypto.js")
            .bufferedReader().use { it.readText() }
        val page = """<!doctype html><meta charset="utf-8"><script type="module">
            $browserModule
            try {
                const opened = await decryptMessage(${JSONObject.quote(envelope)}, ${JSONObject.quote(phrase)});
                document.title = opened === ${JSONObject.quote(clear)} ? "passed" : "mismatch";
            } catch { document.title = "failed"; }
            </script>"""
        val done = CountDownLatch(1)
        val result = AtomicReference<String?>(null)
        compose.setContent {
            AndroidView(factory = { context ->
                WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.blockNetworkLoads = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    webChromeClient = object : WebChromeClient() {
                        override fun onReceivedTitle(view: WebView?, title: String?) {
                            if (title in setOf("passed", "mismatch", "failed")) {
                                result.set(title)
                                done.countDown()
                            }
                        }
                    }
                    loadDataWithBaseURL("https://appassets.androidplatform.net/", page, "text/html", "UTF-8", null)
                }
            }, onReset = null, onRelease = { it.destroy() }, update = {})
        }
        assertTrue("The local browser module did not finish", done.await(45, TimeUnit.SECONDS))
        assertEquals("passed", result.get())
    }
}
