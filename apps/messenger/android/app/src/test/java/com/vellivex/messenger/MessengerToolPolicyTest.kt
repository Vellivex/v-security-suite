package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerToolPolicyTest {
    @Test fun eachHostedToolAcceptsOnlyItsEntryAndReviewedSignInHops() {
        assertEquals(11, HardenedTool.entries.size)
        for (tool in HardenedTool.entries.filter { it.host != null }) {
            assertTrue(tool.isToolDocument(tool.entryUrl))
            assertTrue(tool.allowsDocument("https://call.vellivex.com/access?flow=example#_"))
            for (step in listOf("start", "finish", "return"))
                assertTrue(tool.allowsDocument("https://${tool.host}/__access/$step?state=sample"))
            for (outside in listOf("http://${tool.host}${tool.path}", "https://${tool.host}.example${tool.path}",
                "https://${tool.host}:444${tool.path}", "https://user@${tool.host}${tool.path}",
                "file:///data/data/package", "data:text/html,hi", "javascript:alert(1)", "https://call.vellivex.com/",
                "https://www.vellivex.com/apps/cipher/vault", "https://www.vellivex.com/offline/cipher/vault",
                "https://www.vellivex.com/apps/cipher/%72elay", "https://example.org"))
                assertFalse("$tool must block $outside", tool.allowsDocument(outside))
        }
    }

    @Test fun captureDocumentAndFrameCapabilitiesAreToolSpecific() {
        assertTrue(HardenedTool.CipherScanner.videoCapture)
        assertFalse(HardenedTool.CipherScanner.audioCapture)
        assertTrue(HardenedTool.Call.audioCapture)
        assertFalse(HardenedTool.Key.audioCapture)
        assertTrue(HardenedTool.Decoy.allowsMediaOrigin("https://vdecoy.vellivex.com/", HardenedTool.Decoy.entryUrl))
        assertFalse(HardenedTool.Decoy.allowsMediaOrigin("https://vdecoy.vellivex.com/", "https://call.vellivex.com/access"))
        assertFalse(HardenedTool.Decoy.allowsMediaOrigin("https://other@vdecoy.vellivex.com/", HardenedTool.Decoy.entryUrl))
        val challenge = "https://challenges.cloudflare.com/turnstile/v0/api.js"
        assertTrue(HardenedTool.Mail.allowsResource(challenge))
        assertTrue(HardenedTool.Mail.allowsFrame(challenge))
        assertFalse(HardenedTool.Mail.allowsDocument(challenge))
        assertFalse(HardenedTool.CipherScanner.allowsResource("https://www.vellivex.com/apps/cipher/vault"))
        assertFalse(HardenedTool.Decoy.allowsResource(challenge))
        assertTrue(HardenedTool.PrivatePhone.isToolDocument("https://private.vellivex.com/live/"))
        assertFalse(HardenedTool.PrivatePhone.isToolDocument("https://private.vellivex.com/unknown"))
        assertFalse(HardenedTool.Vault.allowsDocument("https://call.vellivex.com/access"))
    }
}
