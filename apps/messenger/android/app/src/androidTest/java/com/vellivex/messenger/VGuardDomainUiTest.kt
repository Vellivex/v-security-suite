// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VGuardDomainUiTest {
    @get:Rule val compose = createComposeRule()
    private val owner = "@vguard-domain:example.test"
    private fun await(label: String) {
        compose.waitUntil(15_000L) {
            compose.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun checkOfflineAndClearOnGrantLoss() {
        val now = System.currentTimeMillis() / 1000L
        var expiry by mutableLongStateOf(now + 3600L)
        compose.setContent { VxTheme { VGuardScreen(owner, {}, accessUntil = { expiry }) } }
        await("1429 domain hashes")
        compose.onNodeWithText("Enable automatic updates").assertExists()
        val field = compose.onNode(hasSetTextAction())
        field.performScrollTo().performTextInput("example.org")
        compose.onNodeWithText("Check offline").performScrollTo().performClick()
        await("No exact match.")
        compose.runOnIdle { expiry = now - 1 }
        await("Hardened access required")
        compose.onNodeWithText("No exact match.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Check for updates now").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    @Test fun unknownUserCannotStartAListOrDomainCheck() {
        compose.setContent { VxTheme { VGuardScreen(owner, {}) } }
        await("Hardened access required")
        for (title in listOf("Check offline","Check for updates now","Enable automatic updates")) {
            compose.onNodeWithText(title).assertDoesNotExist()
        }
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
    }
}
