// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerSharingResetTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val namespace = "reset-${UUID.randomUUID()}"
    private val raw = context.getSharedPreferences("message_alert_settings_$namespace", Context.MODE_PRIVATE)
    private val self = "@alice:example.test"
    private val room = "!direct:example.test"
    private val group = "!group:example.test"
    private val audience = GroupDeliveryAudience(group, listOf(self to "\$join", "@bob:example.test" to "\$peer"))
    private val direct = ChatSharing(read = true, typing = true, delivery = true, attachmentDelivery = true)
    private fun prefs() = MessengerAlertPreferences(context, namespace)

    @After fun removeTestData() {
        assertTrue(prefs().clearForEmergency())
    }

    @Test fun allLocalOptInsAreRemovedTogetherAndOtherPrivacyChoicesStayIntact() {
        val settings = prefs()
        val hour = ChatTimerChoice(ChatExpiry.Hour)
        assertTrue(settings.setDefaultTextTimer(self, hour))
        assertTrue(settings.setDetailsHidden(self, room, true))
        assertTrue(settings.setMuted(self, group, true))
        assertTrue(settings.setVerifiedOnly(true))
        val before = raw.all
        val shared = ChatSharing(read = true, typing = true, groupDelivery = true, groupAttachmentDelivery = true)
        assertTrue(settings.setChatSharing(self, room, direct))
        assertTrue(settings.setChatSharing(self, group, shared, audience))
        assertEquals(direct, settings.chatSharing(self, room))
        assertEquals(shared, settings.chatSharing(self, group, audience))
        assertTrue(settings.resetChatSharing { true })
        val reopened = prefs()
        assertEquals(before, raw.all)
        assertEquals(ChatSharing(), reopened.chatSharing(self, room))
        assertEquals(ChatSharing(), reopened.chatSharing(self, group, audience))
        for (attachment in listOf(false, true)) {
            assertEquals(0L, reopened.deliverySince(self, room, attachment))
            assertEquals(0L, reopened.deliverySince(self, group, attachment, audience))
        }
        assertEquals(hour, reopened.textTimer(self, room))
        assertEquals(ChatAlertDetails.Hidden, reopened.alertDetails(self, room))
        assertTrue(reopened.isMuted(self, group))
        assertTrue(reopened.verifiedOnly)
        assertTrue(reopened.resetChatSharing { true })
        assertTrue(reopened.setChatSharing(self, room, ChatSharing(read = true)))
        assertEquals(ChatSharing(read = true), prefs().chatSharing(self, room))
        assertEquals(ChatSharing(), prefs().chatSharing(self, group, audience))
    }

    @Test fun scopeMustRemainCurrentAndANewGrantStartsAfterFreshConsent() {
        var now = 12_000L
        val settings = MessengerAlertPreferences(context, namespace) { now }
        assertTrue(settings.setChatSharing(self, room, direct))
        val original = settings.deliverySince(self, room)
        val before = raw.all
        assertFalse(settings.resetChatSharing { false })
        var attempts = 0
        assertFalse(settings.resetChatSharing { ++attempts == 1 })
        assertEquals(before, raw.all)
        assertEquals(direct, settings.chatSharing(self, room))
        assertTrue(settings.resetChatSharing { true })
        now = 50_000L
        assertTrue(settings.setChatSharing(self, room, ChatSharing(delivery = true), newestSeen = 60_000L))
        assertTrue(settings.deliverySince(self, room) > maxOf(60_000L, original))
        assertEquals(0L, settings.deliverySince(self, room, attachment = true))
    }

    @Test fun failedResetBlocksUseAndNewGrantsUntilRetrySucceeds() {
        assertTrue(prefs().setChatSharing(self, room, direct))
        var fail = true
        val failingStore = object : SharedPreferences by raw {
            override fun edit(): SharedPreferences.Editor {
                val delegate = raw.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun commit() = !fail && delegate.commit()
                }
            }
        }
        val wrapped = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = failingStore
        }
        val settings = MessengerAlertPreferences(wrapped, namespace)
        assertFalse(settings.resetChatSharing { true })
        assertEquals(ChatSharing(), settings.chatSharing(self, room))
        assertEquals(0L, settings.deliverySince(self, room))
        fail = false
        assertFalse(settings.setChatSharing(self, group, ChatSharing(typing = true)))
        assertTrue(settings.resetChatSharing { true })
        assertEquals(ChatSharing(), prefs().chatSharing(self, room))
        assertTrue(settings.setChatSharing(self, group, ChatSharing(typing = true)))
    }
}
