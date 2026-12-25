package com.vellivex.messenger

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerLifeDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun launcherAndEverySectionHaveAnActionAndCanBeHidden() {
        val active = mutableStateOf(false)
        val options = mutableStateOf(LifeOptions())
        val selected = arrayListOf<LifeModule>()
        var edits = 0
        var days = 0
        ui.setContent {
            VxTheme {
                if (active.value) LifeSheet("Dashboard", { active.value = false }) {
                    LifeBoard(options.value, DayCounts(3, 0, 7, 1, 9), null, 2, false, { edits++ }) { selected.add(it) }
                } else LifeLauncher(open = { active.value = true }, day = { days++ })
            }
        }
        ui.onNodeWithText("My Day").performClick()
        ui.onNodeWithText("Vellivex Life").performClick()
        ui.onNodeWithText("Customise").performClick()
        ui.onNodeWithText("2 unread").assertExists()
        ui.onNodeWithText("7 to get").assertExists()
        for (module in LifeModule.entries) {
            ui.onNodeWithText(module.label).performScrollTo().performClick()
            ui.runOnIdle { options.value = options.value.toggle(module) }
            ui.onNodeWithText(module.label).assertDoesNotExist()
        }
        ui.onNodeWithText("Use Customise to add sections to your dashboard.").assertExists()
        ui.runOnIdle {
            assertEquals(LifeModule.entries.toList(), selected)
            assertEquals(1, days)
            assertEquals(1, edits)
        }
        ui.onNodeWithText("Close").performClick()
        ui.onNodeWithText("Vellivex Life").assertExists()
    }

    @Test fun androidXmlReaderAcceptsOfficialFormatsAndRejectsDeclarations() {
        val at = java.time.Instant.parse("2026-12-20T17:30:00Z").toEpochMilli()
        val atom = """<?xml version="1.0" encoding="utf-8"?><?xml-stylesheet href="feed.xsl" type="text/xsl"?>
            <feed xmlns="http://www.w3.org/2005/Atom"><entry><title>Test alert</title>
            <link href="https://www.gov.uk/alerts/area"/><updated>2026-12-20T17:30:00Z</updated></entry></feed>"""
        assertFalse(readWorldFeed(WorldSource.UK, atom.encodeToByteArray(), at).single().notify)
        val rss = """<rss><channel><item><title>Correction about nuclear weapons</title>
            <guid>https://news.un.org/en/story/2026/12/111</guid>
            <pubDate>Sun, 20 Dec 2026 17:30:00 +0000</pubDate></item></channel></rss>"""
        assertEquals(WorldSignal.Revision, readWorldFeed(WorldSource.UN, rss.encodeToByteArray(), at).single().signal)
        assertTrue(runCatching { readWorldFeed(WorldSource.UN, ("<!DOCTYPE x>" + rss).encodeToByteArray(), at) }.isFailure)
    }
}
