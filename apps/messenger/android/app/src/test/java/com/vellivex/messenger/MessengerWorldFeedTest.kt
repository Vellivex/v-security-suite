package com.vellivex.messenger

import java.time.Instant
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class MessengerWorldFeedTest {
    private val at = Instant.parse("2026-12-21T12:00:00Z").toEpochMilli()
    private val url = "https://www.gov.uk/alerts/example"
    private fun atom(title: String, status: String, path: String = url) = """
        <feed xmlns="http://www.w3.org/2005/Atom"><entry><title>$title</title>
        <link href="$path"/><updated>2026-12-21T12:00:00Z</updated>
        <summary>$status</summary></entry></feed>
    """.trimIndent().encodeToByteArray()

    @Test fun governmentStopsDrillsAndOldMessagesCannotNotify() {
        val feed = atom("Example area", "flood warning")
        val first = readWorldFeed(WorldSource.UK, feed, at).single()
        assertEquals(WorldSignal.Bulletin, first.signal)
        assertTrue(WorldState().news(listOf(first), at))
        assertFalse(WorldState().news(listOf(first), at + 90000000L))
        assertTrue(readWorldFeed(WorldSource.UK, feed, at + 8 * 86400000L).isEmpty())
        assertTrue(readWorldFeed(WorldSource.UK, feed, at - 600000L).isEmpty())
        for (s in listOf("Stopped sending at 14:25", "Testing the system", "Stopped: 7pm", "Drill"))
            assertFalse(readWorldFeed(WorldSource.UK, atom("Notice", s), at).single().notify)
    }

    @Test fun editedAndWithdrawnSourcesAreSeenAsUpdatesWithoutDuplicatingOldOnes() {
        val src = WorldSource.UK
        val original = readWorldFeed(src, atom("Notice", "Example"), at)
        val changed = readWorldFeed(src, atom("Notice", "Correction"), at)
        val job = UUID.randomUUID().toString()
        val checked = WorldState(job).reviewed(original, listOf(WorldSource.Defence), at)
        val restored = WorldState.decode(checked.encode())
        assertEquals(checked, restored)
        assertFalse(restored.news(original, at))
        assertTrue(restored.news(changed, at))
        assertEquals(WorldSignal.Revision, changed.single().signal)
        assertFalse(checked.reviewed(changed, emptyList(), at).news(original + changed, at))
        assertFalse(checked.toString().contains(job))
    }

    @Test fun unAndDefenceLeadReadersToReportsWithoutInferringEvents() {
        val rss = """
            <rss><channel><item><title>Diplomats discuss nuclear weapons</title>
            <link>https://tracking.example.test/url</link>
            <guid>https://news.un.org/en/story/2026/12/123</guid>
            <pubDate>Mon, 21 Dec 2026 12:00:00 +0000</pubDate></item></channel></rss>
        """.trimIndent()
        val un = readWorldFeed(WorldSource.UN, rss.encodeToByteArray(), at).single()
        assertEquals("https://news.un.org/en/story/2026/12/123", un.url)
        assertEquals(WorldSignal.Nuclear, un.signal)
        val news = "https://www.gov.uk/government/news/example"
        val report = readWorldFeed(WorldSource.Defence, atom("NATO discusses Russian attack risk", "", news), at)
        assertEquals(WorldSignal.Conflict, report.single().signal)
        assertNull(worldSignal(WorldSource.Defence, "NATO summit schedule"))
        assertNull(worldSignal(WorldSource.UN, "Construction of new nuclear power station"))
        assertNull(worldSignal(WorldSource.UN, "Russia and NATO hold talks"))
        assertEquals(WorldSignal.Revision, worldSignal(WorldSource.UN, "Correction to nuclear weapons report"))
    }

    @Test fun rejectsRedirectLikeUrlsOversizedXmlAndDeclarations() {
        for (path in listOf("http://www.gov.uk/alerts/a", "https://www.gov.uk.example.test/alerts/a",
            "https://www.gov.uk@other.test/alerts/a","https://www.gov.uk:444/alerts/a",
            "$url?next=x", "$url#other", "$url/../../x", "$url%2Fother", "https://news.un.org/en/story/23"))
            assertTrue(readWorldFeed(WorldSource.UK, atom("Update", "", path), at).isEmpty())
        for (bad in listOf("<feed/>", "<html><title>Denied</title></html>", "<!DOCTYPE feed><feed/>",
            "<feed>\u0000</feed>", "x".repeat(400000), "<feed>" + "<a>".repeat(40)))
            assertTrue(runCatching { readWorldFeed(WorldSource.UK, bad.encodeToByteArray(), at) }.isFailure)
    }
}
