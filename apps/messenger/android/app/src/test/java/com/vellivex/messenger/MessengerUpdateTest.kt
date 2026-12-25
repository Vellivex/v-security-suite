package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerUpdateTest {
    private fun item(n: Int): JSONObject {
        val release = MessengerUpdate(n, 130_000_000, "a".repeat(64))
        val author = JSONObject().put("login", "github-actions[bot]")
        return JSONObject().put("tag_name", release.tag).put("prerelease", true).put("draft", false)
            .put("html_url", release.notes).put("author", author)
            .put("assets", JSONArray().put(JSONObject().put("name", release.file)
                .put("digest", "sha256:" + release.digest).put("size", release.bytes)
                .put("browser_download_url", release.url).put("state", "uploaded").put("uploader", author)))
    }

    @Test fun acceptsPublishedMessengerBuildOnlyAndChoosesNumerically() {
        val input = JSONArray().put(item(9)).put(item(40).put("draft", true))
            .put(item(35)).put(item(42).put("tag_name","another-project"))
        val chosen = latestMessengerUpdate(input.toString())
        assertEquals(35, chosen.number)
        assertEquals("https://github.com/Vellivex/v-security-suite/releases/download/messenger-v0.1.0-alpha35/Vellivex-Messenger-0.1.0-alpha35-universal.apk", chosen.url)
    }

    @Test fun rejectsAmbiguityRedirectsAndMissingChecksums() {
        fun reject(data: JSONArray) = assertTrue(runCatching { latestMessengerUpdate(data.toString()) }.isFailure)
        reject(JSONArray().put(item(36)).put(item(36)))
        reject(JSONArray().put(item(36).put("html_url","https://example.test")))
        reject(JSONArray().put(item(36).put("author",JSONObject().put("login","test"))))
        for ((key, value) in listOf("name" to "different.apk", "state" to "new", "size" to 0, "size" to "130000000", "size" to 130000000.5,
            "browser_download_url" to "https://example.test", "digest" to "sha256:abc")) {
            val changed = item(37)
            changed.getJSONArray("assets").getJSONObject(0).put(key, value)
            reject(JSONArray().put(item(36)).put(changed))
        }
    }

    @Test fun productionAndDebugNeverUseTheAlphaChannel() {
        assertEquals(true, allowAlphaUpdates("com.vellivex.messenger.alpha", false))
        assertFalse(allowAlphaUpdates("com.vellivex.messenger", false))
        assertFalse(allowAlphaUpdates("com.vellivex.messenger.alpha", true))
        assertFalse(allowAlphaUpdates("com.vellivex.messenger.alpha.other", false))
    }

    @Test fun futureUpdatesRequireImmutableAssetsWithoutFallingBack() {
        val list = JSONArray().put(item(56)).put(item(57))
        val last = list.getJSONObject(1)
        assertTrue(runCatching { latestMessengerUpdate(list.toString()) }.isFailure)
        for (invalid in listOf<Any>(false, "true", 1, JSONObject.NULL)) {
            last.put("immutable", invalid)
            assertTrue(runCatching { latestMessengerUpdate(list.toString()) }.isFailure)
        }
        last.put("immutable", true)
        assertEquals(57, latestMessengerUpdate(list.toString()).number)
    }

    @Test fun optionalChecksAreThrottledAndHandleAClockChange() {
        assertFalse(updateCheckDue(0L, 0L))
        assertTrue(updateCheckDue(1L, 0L))
        assertFalse(updateCheckDue(86_400_000L, 1L))
        assertTrue(updateCheckDue(86_400_001L, 1L))
        assertTrue(updateCheckDue(1L, 2L))
    }
}
