// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerSealedTimersTest {
    private val alice = "@a:example"
    private val bob = "@b:example"
    private val room = MessengerRoom("!room:example", "Direct", bob, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("sample"))
    private val source = MessengerMessage("\$sealed-1", bob, "covered test", 10_000, false,
        MessengerDelivery.Received, expiresAt = Long.MAX_VALUE)
    private val five = requireNotNull(ChatExpiry.fromMillis(5_000L))
    private val afterOpen = MessengerSafetyPolicy(incomingTimers =
        IncomingTimers().change(room.id,ChatExpiry.Hour,1,afterOpening = five))
    private val afterRead = MessengerSafetyPolicy(incomingTimers =
        IncomingTimers().change(room.id,null,1,afterReading = five))
    // Synthetic signed fixture. The account and membership checks live at the repository boundary.
    private val log = MessengerTransparency(
        "messenger.vellivex.com/keys/v1+55668213+AaLipfpxikc1JwJo3RY00UZwIA9bUVnLdLjaroLwkEek"
    ).verify(JSONObject().put("leaves","").put("checkpoint",
        "messenger.vellivex.com/keys/v1\n0\n47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU=\n\n" +
        "— messenger.vellivex.com/keys/v1 VWaCEwjlRpUJX+iszG2Cj3DnMqinvX0QqgCt9CgbqN0ZjLSdXJxszf6nhnQ6GdN8YS9dvpkAvptKCtUsR5+Hvd6syg8=\n"))
    private fun preview(policy: MessengerSafetyPolicy, actual: MessengerMessage = source) =
        PrivateText.reviewed(policy.messageDeadline(room,actual,11_000L),log,11_000L)

    @Test fun onlyOneVisibleReadStartsAndRestartCannotExtendItsTimer() {
        val first = preview(afterRead)
        val second = preview(afterRead,source.copy(id = "\$sealed-2"))
        val old = PrivateView(TransparencyStatus.Match,TransparencyStatus.Match,0,"root",false,true,
            null,listOf(first,second))
        assertEquals("",first.text)
        assertTrue(first.waitingForRead)
        assertEquals(Long.MAX_VALUE,first.until)
        assertEquals(source.id,first.coveredId)
        assertFalse(first.toString().contains(source.text))
        var persisted: MessengerSafetyPolicy? = null
        val seen = checkNotNull(afterRead.consumeSealedText(alice,room,first,source,50_000L,900L,
            { persisted = it }, { error("Read does not consume") }))
        val saved = checkNotNull(persisted)
        val visible = checkNotNull(seen.line)
        assertEquals(source.text,visible.text)
        assertEquals(55_000L,visible.until)
        val updated = old.replaceCovered(first,visible,50_000L)
        assertEquals(listOf(visible,second),updated.lines)
        assertEquals(listOf(second),updated.liveOnly(55_000L).lines)
        assertTrue(second.waitingForRead)
        assertEquals(55_000L, saved.messageDeadline(room,source,54_000L).expiresAt)
        assertEquals(0L,saved.messageDeadline(room,source,49_999L).expiresAt)
        val repeated = saved.consumeSealedText(alice,room,first,source,54_000L,4_900L,
            { error("Already read") }, { error("Unexpected hide") })
        assertEquals(55_000L,repeated?.line?.until)
    }

    @Test fun oneTimeBodyWaitsForDurableRemovalAndEndsAtTheEarlierSenderDeadline() {
        val actual = source.copy(expiresAt = 13_000L)
        val covered = preview(afterOpen,actual)
        assertEquals("",covered.text)
        assertFalse(covered.waitingForRead)
        assertEquals(13_000L,covered.until)
        var removed = false
        val result = checkNotNull(afterOpen.consumeSealedText(alice,room,covered,actual,12_000L,100L,
            { error("Unexpected save") }, { removed = true }))
        assertTrue(removed)
        assertNull(result.line)
        val viewer = checkNotNull(result.viewer)
        assertEquals(source.text,viewer.read(12_000L,100L))
        assertEquals(1_000L,viewer.duration)
        assertNull(viewer.read(12_999L,1_100L))
        assertNull(viewer.read(12_100L,200L))
        val page = PrivateView(TransparencyStatus.Match,TransparencyStatus.Match,0,"root",false,true,
            null,listOf(covered))
        assertTrue(page.replaceCovered(covered,null,12_000L).lines.isEmpty())
    }

    @Test fun failedSavesClearedTextsBlockedContactsChangedTimersAndWrongRowsDoNotReveal() {
        for (policy in listOf(afterRead,afterOpen)) {
            val covered = preview(policy)
            fun attempt(with: MessengerSafetyPolicy, at: Long = 12_000L, row: MessengerMessage = source) =
                with.consumeSealedText(alice,room,covered,row,at,100L,{}, {})
            assertThrows(IllegalStateException::class.java) {
                policy.consumeSealedText(alice,room,covered,source,12_000L,100L,
                    { error("Save failed") }, { error("Removal failed") })
            }
            assertThrows(IllegalStateException::class.java) { attempt(policy.hide(room.id,source.id)) }
            assertThrows(IllegalStateException::class.java) { attempt(policy.clear(room.id,source.timestampMillis)) }
            assertThrows(IllegalStateException::class.java) { attempt(policy.copy(phoneUsers = setOf(bob))) }
            assertThrows(IllegalStateException::class.java) { attempt(policy,10_999L) }
            assertThrows(IllegalStateException::class.java) { attempt(policy,row = source.copy(id = "\$other")) }
            assertThrows(IllegalStateException::class.java) { attempt(policy,row = source.copy(own = true)) }
            assertThrows(IllegalStateException::class.java) { attempt(policy,row = source.copy(expiresAt = 12_000L)) }
            assertThrows(IllegalStateException::class.java) { attempt(if (policy === afterRead) afterOpen else afterRead) }
        }
    }
}
