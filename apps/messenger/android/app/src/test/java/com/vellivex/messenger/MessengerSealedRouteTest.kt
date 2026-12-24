// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerSealedRouteTest {
    private fun post() = JSONObject().put("id","id").put("mailbox","opaque")
        .put("access","one").put("data","cipher")
    private fun rejected(block: () -> Unit) {
        assertTrue(runCatching { block() }.isFailure)
    }
    @Test fun depositsExcludeAuthenticationAndUnrecognisedIdentifiers() {
        val headers = sealedRequestFields("send",null,post())
        assertEquals(setOf("Content-Type","Accept","Accept-Encoding","User-Agent","Connection","Cache-Control"),headers.keys)
        assertEquals("close",headers["Connection"])
        rejected { sealedRequestFields("send","absent",post()) }
        for (field in listOf("read","token","from","to","sender","device","room","user_id","text"))
            rejected { sealedRequestFields("send",null,post().put(field,"private")) }
        rejected { sealedRequestFields("send",null,post().apply { remove("data") }) }
        rejected { sealedRequestFields("send?",null,post()) }
    }
    @Test fun managementRequiresValidAuthorization() {
        val request = JSONObject().put("mailbox","opaque").put("read","recipient")
        for (operation in listOf("poll","revoke","ack","provision")) {
            val body = JSONObject(request.toString())
            if (operation=="ack") body.put("ids",org.json.JSONArray())
            if (operation=="provision") body.put("access","one")
            for (invalid in listOf(null,"","a b","a\nother","a".repeat(8193)))
                rejected { sealedRequestFields(operation,invalid,body) }
            assertEquals("Bearer session",sealedRequestFields(operation,"session",body)["Authorization"])
        }
    }
    @Test fun retainedConflictAndMalformedCheckpointsFailClosed() {
        val record=KeyLogRecord("fictional-checkpoint",true)
        val restored=KeyLogRecord.decode(record.bytes())
        assertTrue(restored.conflict)
        assertEquals(record.checkpoint,restored.checkpoint)
        assertFalse(record.toString().contains("fictional"))
        assertFalse(PrivateText(false,"fictional",42).toString().contains("fictional"))
        rejected { KeyLogRecord("",false) }
        rejected { KeyLogRecord("x".repeat(4097),false) }
        rejected { KeyLogRecord.decode(JSONObject().put("checkpoint","head").put("conflict","false").toString().encodeToByteArray()) }
        rejected { KeyLogRecord.decode(record.bytes().copyOf(5)) }
    }
}
