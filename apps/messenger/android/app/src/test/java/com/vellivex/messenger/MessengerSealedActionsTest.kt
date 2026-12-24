// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerSealedActionsTest {
    private val message = JSONObject().put("msgtype","m.text").put("body","Test note")
    private fun entry(index: Int, content: JSONObject = message, at: Long = 123L, peer: String = "A",
        own: Boolean = false, group: String = "") =
        SealedRow("\$sealed-row-$index",peer,content,own,at,Long.MAX_VALUE,"fixture",group)

    @Test fun authenticatedRemovalRequiresExactSenderRosterAndTime() {
        val original = entry(0)
        val request = sealedRemoval(original.id)
        fun matches(control: SealedRow) = original.id in sealedRemovals(listOf(control,original))
        assertTrue(matches(entry(1,request)))
        assertFalse(matches(entry(1,request,own=true)))
        assertFalse(matches(entry(1,request,group="different")))
        assertFalse(matches(entry(1,request,at=120L)))
        assertFalse(matches(entry(1,request,at=123L+MESSAGE_RETRACTION_MILLIS)))
        assertFalse(matches(entry(1,request,peer="B")))
        assertFalse(matches(entry(1,request.put("unknown",true))))
    }
    @Test fun perChatTextDefaultsCannotStrandControls() {
        assertTrue(sealedTextTimerApplies(message))
        assertTrue(sealedTextTimerApplies(timedTextContent("hi",ChatExpiry.Day)))
        assertFalse(sealedTextTimerApplies(sealedRemoval(entry(0).id)))
        for (control in listOf(PRIVATE_ROSTER_FIELD,MESSAGE_PIN_FIELD,POLL_FIELD,GROUP_REQUEST_FIELD,
                DEVICE_DELIVERY_FIELD,"com.vellivex.reaction")) {
            assertFalse(sealedTextTimerApplies(JSONObject(message.toString()).put(control,JSONObject())))
        }
    }
    @Test fun failedPollDoesNotBlockOtherContactsOrHotLoop() {
        val clock = SealedPollClock()
        val rooms = listOf("a","b","c")
        assertEquals("a",clock.next(rooms,"a",1))
        clock.pause("a",2)
        assertEquals("b",clock.next(rooms,"a",500))
        clock.more("b")
        assertEquals("c",clock.next(rooms,"a",1000))
        assertEquals("b",clock.next(rooms,"a",1500))
        assertNull(clock.next(rooms,"a",2000))
        assertEquals("c",clock.next(rooms,"a",22000))
        assertEquals("a",clock.next(rooms,"a",62000))
        assertNull(clock.next(emptyList(),"a",63000))
    }
    @Test fun unreadableVoiceChoiceDoesNotEnableTheOriginal() {
        assertEquals(MessengerVoiceEffect.Original,storedEffect(null))
        for (effect in MessengerVoiceEffect.entries) assertEquals(effect,storedEffect(effect.name))
        assertThrows(IllegalArgumentException::class.java) { storedEffect("removed-preset") }
    }
}
