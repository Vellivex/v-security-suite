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

    @Test fun sharedHostKeepsMailboxSmsAndCipherRequestsSeparate() {
        val site = "https://www.vellivex.com"
        val tools = listOf(HardenedTool.Mail, HardenedTool.Number, HardenedTool.CipherScanner)
        val routes = mapOf(
            HardenedTool.Mail to listOf("/api/mail/status", "/api/mail/inbox", "/api/mail/inbox/fixture"),
            HardenedTool.Number to listOf("/api/public-sms", "/api/public-sms-extra?limit=5"),
            HardenedTool.CipherScanner to listOf("/apps/cipher/protocol.js", "/apps/cipher/qr.js",
                "/apps/cipher/vendor/qrcodegen.js", "/apps/cipher/vendor/jsqr.js", "/apps/vault/crypto.js",
                "/offline/cipher/relay"),
        )
        for (tool in tools) {
            assertTrue(tool.allowsResource("$site/style.css"))
            assertTrue(tool.allowsResource("$site/site.js?v=1"))
            for (owner in tools) for (path in routes.getValue(owner) + owner.path)
                assertEquals("$tool · $path", owner == tool, tool.allowsResource(site + path))
            for (path in listOf("/apps/cipher/vault/", "/offline/cipher/vault.html", "/apps/vault", "/apps/vault/",
                "/offline/vault", "/apps/%63ipher/vault", "/apps/cipher/../cipher/vault", "/apps//cipher/vault"))
                assertFalse("$tool · $path", tool.allowsResource(site + path))
            assertTrue(tool.allowsResource("https://call.vellivex.com/api/app-access/start?flow=test"))
            assertFalse(tool.allowsResource("https://call.vellivex.com/api/app-access/../other"))
            assertTrue(tool.allowsDocument("$site:443${tool.path}"))
            assertFalse(tool.allowsDocument("$site:${tool.path}"))
        }
    }

    @Test fun nativeVaultAndRelayNeverOpenHostedTools() {
        assertEquals(setOf(HardenedTool.Relay, HardenedTool.Vault), HardenedTool.entries.filter { it.usesVaultFiles }.toSet())
        for (tool in HardenedTool.entries.filter { it.host == null }) {
            for (page in HardenedTool.entries.filter { it.host != null }) {
                assertFalse(tool.allowsDocument(page.entryUrl))
                assertFalse(tool.allowsResource(page.entryUrl))
            }
        }
    }
}
