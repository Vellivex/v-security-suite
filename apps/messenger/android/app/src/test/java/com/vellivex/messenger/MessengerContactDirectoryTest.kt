package com.vellivex.messenger

import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerContactDirectoryTest {
    private val account = "@vx_" + "a".repeat(32) + ":example.test"
    private val peer = "@vx_" + "b".repeat(32) + ":example.test"
    private val origin = "https://chat.example.test"
    private val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })
    private val invite = ContactInvite(origin, token)
    private fun state() = JSONObject().put("user_id", account).put("username", JSONObject.NULL)
        .put("revision", 0).put("link_active", false)

    @Test fun usernameInputIsExactAsciiAndNeverMistakesAFullIdForAUsername() {
        assertEquals("kit_27", contactUsername(" @Kit_27 "))
        assertEquals("abc", ContactLookup.parse("Abc")?.body(origin)?.getString("username"))
        assertEquals("a".repeat(32), contactUsername("A".repeat(32)))
        for (invalid in listOf("ab", "a".repeat(33), "1test", "user.name", "vx_old", "VX_777", "ki t", "kít",
            "@@name", "abc:host", "Kit", "test\u202Eend", account, vellivexInvitation(account)))
            assertNull(ContactLookup.parse(invalid))
        assertEquals(account, readContactInvitation(vellivexInvitation(account)))
        assertEquals(peer, matrixUserId("https://matrix.to/#/$peer"))
        assertNull(readContactInvitation("https://matrix.to/#/$peer"))
        assertNull(readContactInvitation("https://unrelated.example/"))
    }

    @Test fun revocableLinkIsCanonicalBoundToOneOriginAndSeparateFromOtherQrFormats() {
        val url = invite.url()
        assertTrue(url.startsWith("https://www.vellivex.com/invite#/contact/"))
        assertEquals(url, readContactInvitation(url))
        assertEquals(url, ContactInvite.parse(url)?.url())
        val query = requireNotNull(ContactLookup.parse(url))
        assertEquals(token, query.body(origin).getString("token"))
        assertEquals(1, query.body(origin).length())
        assertEquals(DirectoryProblem.OtherService,
            assertThrows(DirectoryFailure::class.java) { query.body("https://other.example.test") }.reason)
        assertNull(parseGroupLink(url))
        assertNull(MessengerCallLink.parse(url))
        assertNull(matrixUserId(url))
        assertFalse(listOf(invite, query).any { it.toString().contains(token) })
        assertFalse(url.contains(account) || url.contains(peer))
        val wrongLast = if (token.last() == 'B') 'C' else 'B'
        for (bad in listOf(url + "=", url + "/", url.dropLast(1) + wrongLast, url.replace(token, token.dropLast(1)),
            url.replace("/invite#", "/invite?x=y#"), url.replace("https:", "http:"),
            url.replace("www.", "evil.www."), url.replace("#/contact/", "#/group/"),
            url.replace("/contact/", "/contact/fake/"), url.replace(token, "%00$token")))
            assertNull(ContactInvite.parse(bad))
        for (bad in listOf("http://chat.example.test", origin + "/", origin + "#x", origin + "?x",
            "https://u:p@host", "https://x.example:0", "https://x.example:99999", origin + "/contacts"))
            assertThrows(IllegalArgumentException::class.java) { ContactInvite(bad, token) }
    }

    @Test fun updatesUseTheReviewedRevisionAndOnlyResetReturnsTheToken() {
        val original = readContactSettings(state(), account, origin, null)
        val set = ContactChange(ContactEdit.SetName, original, "kit")
        assertEquals("username", set.route)
        assertEquals(0L, set.body().getLong("revision"))
        val namedJson = state().put("username", "kit").put("revision", 1)
        assertThrows(IllegalArgumentException::class.java) {
            readContactSettings(state().put("username", "kit").put("revision", 1).put("user_id", peer), peer, origin, set)
        }
        val named = readContactSettings(namedJson, account, origin, set)
        assertEquals("kit", named.username)
        assertTrue(ContactChange(ContactEdit.RemoveName, named).body().isNull("username"))
        val reset = ContactChange(ContactEdit.Reset, named)
        assertEquals("reset", reset.body().getString("action"))
        val activeJson = namedJson.put("revision", 2).put("link_active", true).put("token", token)
        val active = readContactSettings(activeJson, account, origin, reset)
        assertEquals(invite.url(), active.created?.url())
        assertFalse(active.toString().contains(token))
        assertThrows(IllegalArgumentException::class.java) { readContactSettings(activeJson, account, origin, null) }
        val revoke = ContactChange(ContactEdit.Revoke, active)
        assertEquals("revoke", revoke.body().getString("action"))
        assertEquals(2L, revoke.body().getLong("revision"))
        val disabled = readContactSettings(state().put("username", "kit").put("revision", 3), account, origin, revoke)
        assertFalse(disabled.linkActive)
        assertNull(disabled.created)
        assertThrows(IllegalArgumentException::class.java) { readContactSettings(state(), account, origin, set) }
    }

    @Test fun malformedOrCrossAccountRepliesFailClosed() {
        val result = JSONObject().put("user_id", peer)
        assertEquals(peer, readContactIdentity(result, account))
        assertEquals(DirectoryProblem.Self, assertThrows(DirectoryFailure::class.java) {
            readContactIdentity(JSONObject().put("user_id", account), account)
        }.reason)
        for (bad in listOf(peer.replace("example.test", "elsewhere.test"), "@other:example.test",
            " $peer", peer.uppercase(), vellivexInvitation(peer)))
            assertThrows(IllegalArgumentException::class.java) { readContactIdentity(JSONObject().put("user_id", bad), account) }
        for (bad in listOf(state().put("user_id", peer), state().put("username", "Kit"), state().put("username", "vx_abc"),
            state().put("link_active", "true"), state().put("revision", -1), state().put("revision", "1"),
            state().put("revision", 1.5), state().put("revision", 9_007_199_254_740_992L),
            state().also { it.remove("username") }, state().put("token", token)))
            assertTrue(runCatching { readContactSettings(bad, account, origin, null) }.isFailure)
        assertEquals("kit", directoryJson("""{"name":"kit"}""".byteInputStream()).getString("name"))
        assertTrue(runCatching { directoryJson(("{\"padding\":\"" + "x".repeat(4096) + "\"}").byteInputStream()) }.isFailure)
    }

    @Test fun unsupportedServersAndStaleOrRevokedLookupsHaveDifferentOutcomes() {
        assertEquals(DirectoryProblem.Unsupported, directoryProblem(404, "self", null))
        assertEquals(DirectoryProblem.Unsupported, directoryProblem(400, "self", JSONObject().put("errcode", "M_UNRECOGNIZED")))
        assertEquals(DirectoryProblem.Missing, directoryProblem(404, "resolve", null))
        assertEquals(DirectoryProblem.Busy, directoryProblem(429, "resolve", null))
        assertEquals(DirectoryProblem.Taken, directoryProblem(409, "username", JSONObject().put("errcode", "M_USER_IN_USE")))
        assertEquals(DirectoryProblem.Changed, directoryProblem(409, "username", JSONObject().put("errcode", "M_CONFLICT")))
        assertEquals(DirectoryProblem.Unconfirmed, directoryProblem(302, "resolve", null))
    }
}
