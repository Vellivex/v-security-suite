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
class MessengerSealedArchiveDeviceTest {
    @Test fun localKeystoreRecordRejectsMovingTamperingAndPostSignOutWrites() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "sealed-" + UUID.randomUUID()
        val sessions = MessengerSessionStore(context,namespace)
        val owner = "@reader:example.test"
        val peer = "@writer:example.test"
        val room = MessengerRoom("!main:example.test","Chat",peer,MessengerMembership.Joined,true,true,
            contactKeyRevision = ContactKeyRevision("local-synthetic"))
        val record = sessions.newSession(Session(accessToken = "synthetic",refreshToken = null,
            userId = owner,deviceId = "QA",homeserverUrl = "https://example.test",
            oauthData = null,slidingSyncVersion = SlidingSyncVersion.NATIVE))
        val policy = MessengerSafetyPolicy()
        try {
            sessions.write(record)
            val dir = sessions.sdkDirectory(record)
            val marker = "Synthetic sealed archive " + UUID.randomUUID()
            val clear = JSONObject().put("msgtype","m.text").put("body",marker)
            val row = SealedRow(sealedEventId(room.id,peer,"1"),peer,clear,false,
                System.currentTimeMillis(),Long.MAX_VALUE,"verified","")
            val archive = sessions.sealedArchive(record.storeId,room.id)
            archive.update(room,owner,policy,listOf(row))
            val file = dir.resolve("sealed-history51").walk().single { it.isFile }
            val bytes = file.readBytes()
            for (token in listOf(owner,peer,room.id,row.id,marker)) {
                assertFalse(bytes.decodeToString().contains(token))
                assertFalse(file.name.contains(token))
            }
            fun load(info: MessengerRoom) = MessengerSessionStore(context,namespace)
                .sealedArchive(record.storeId,info.id).update(info,owner,policy,emptyList())
            assertEquals(marker,load(room).single().content.getString("body"))
            val other = room.copy(id="!other:example.test")
            val second = sessions.sealedArchive(record.storeId,other.id)
            val otherRow = SealedRow(sealedEventId(other.id,peer,"2"),peer,clear,false,
                row.at,Long.MAX_VALUE,"verified","")
            second.update(other,owner,policy,listOf(otherRow))
            val secondFile = file.parentFile!!.listFiles()!!.single { it != file }
            file.copyTo(secondFile,overwrite=true)
            assertTrue(load(other).isEmpty())
            file.writeBytes(bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
            assertTrue(load(room).isEmpty())
            file.writeBytes(bytes)
            assertEquals(1,load(room).size)
            sessions.sealedArchive(record.storeId,room.id).prune(policy.hide(room.id,row.id))
            assertFalse(file.exists())
            assertTrue(archive.merged(room,owner,policy,emptyList()).isEmpty())
            archive.update(room,owner,policy,listOf(row))
            assertTrue(file.exists())
            sessions.clear()
            assertTrue(archive.merged(room,owner,policy,emptyList()).isEmpty())
            archive.update(room,owner,policy,listOf(row))
            assertFalse(dir.exists())
        } finally {
            record.storeKey.fill(0)
            sessions.clear()
        }
    }
}
