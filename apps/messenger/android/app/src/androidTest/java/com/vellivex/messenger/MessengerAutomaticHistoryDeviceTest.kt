// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

@RunWith(AndroidJUnit4::class)
class MessengerAutomaticHistoryDeviceTest {
    @Test fun encryptedReceiptOutlivesShortCacheButCannotCrossAccountOrSignOut() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "receipts-" + UUID.randomUUID()
        val sessions = MessengerSessionStore(context,namespace)
        val owner = "@reader:example.test"
        val peer = "@writer:example.test"
        val room = "!messages:example.test"
        val record = sessions.newSession(Session(accessToken = "synthetic",refreshToken = null,
            userId = owner,deviceId = "QA",homeserverUrl = "https://example.test",
            oauthData = null,slidingSyncVersion = SlidingSyncVersion.NATIVE))
        try {
            sessions.write(record)
            val dir = sessions.sdkDirectory(record)
            val (writer,reader) = pairedAutomaticSessions(peer,owner,room)
            val now = System.currentTimeMillis()
            val hidden = "Synthetic receipt " + UUID.randomUUID()
            val body = JSONObject().put("msgtype","m.text").put("body",hidden)
            val packet = writer.seal(body,now,Long.MAX_VALUE)
            val event = AutomaticEvent(packet,"$" + UUID.randomUUID(),now,Long.MAX_VALUE,false)
            reader.ingest(listOf(event),now)
            val clear = checkNotNull(reader.clear(event,now))
            val receipts = sessions.automaticReceipts(record.storeId,room)
            assertEquals(Long.MAX_VALUE,event.authenticatedExpiry)
            assertTrue(receipts.save(event,clear,Long.MAX_VALUE))
            val file = dir.resolve("automatic-receipts46").walk().single { it.isFile }
            val raw = file.readBytes().decodeToString()
            for (marker in listOf(owner,peer,room,event.id,hidden)) {
                assertFalse(raw.contains(marker))
                assertFalse(file.path.contains(marker))
            }
            reader.forget(event.id)
            assertNull(reader.clear(event,now))
            reader.ingest(listOf(event),now)
            assertNull(reader.clear(event,now))
            val restored = MessengerSessionStore(context,namespace).automaticReceipts(record.storeId,room)
            assertEquals(hidden,restored.read(event,now)?.getString("body"))
            assertNull(sessions.automaticReceipts(record.storeId,"!else:example.test").read(event,now))
            assertNull(sessions.automaticReceipts(UUID.randomUUID().toString(),room).read(event,now))
            restored.remove(event.id)
            assertNull(receipts.read(event,now))
            assertTrue(receipts.save(event,clear,Long.MAX_VALUE))
            sessions.clear()
            assertNull(receipts.read(event,now))
            assertFalse(receipts.save(event,clear,Long.MAX_VALUE))
            assertFalse(dir.exists())
        } finally {
            record.storeKey.fill(0)
            sessions.clear()
        }
    }
}
