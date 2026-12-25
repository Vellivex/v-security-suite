// SPDX-License-Identifier: AGPL-3.0-only
package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

// Synthetic direct conversation only. No accounts, network, disk state or credentials.
private const val ROOM = "!room:fixture.test"
private const val A = "@alpha:fixture.test"
private const val B = "@bravo:fixture.test"
private const val NOTE = "fixture.test/log\n1\nfixture-checkpoint\n\nsigned note fixture\n"
private const val TAG = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

private class AndroidPeer {
    private lateinit var conversation: AutomaticConversation
    private var sequence = 0

    private fun message(input: JSONObject): JSONObject {
        val body = input.getString("text")
        require(body.isNotBlank() && body.encodeToByteArray().size <= 4_096)
        return JSONObject().put("msgtype", "m.text").put("body", body)
    }

    private fun acceptMail(post: JSONObject, now: Long): String {
        val box = conversation.sealedMailbox()
        val keys = box.provision()
        check(post.length() == 4 && post.getString("mailbox") == keys.getString("mailbox") &&
            post.getString("access") == keys.getString("access"))
        val entry = JSONObject().put("id",post.getString("id")).put("data",post.getString("data"))
        val response = JSONObject().put("messages",JSONArray().put(entry)).put("more",false)
        val existing = box.rows(now).map { it.id }.toSet()
        val ack = checkNotNull(box.receiveChecked(response,now,checkNotNull(box.poll()),"") { check(it == NOTE) })
        check(ack.getJSONArray("ids").getString(0) == post.getString("id"))
        return box.rows(now).single { !it.own && it.id !in existing }.content.getString("body")
    }

    fun command(input: JSONObject): JSONObject {
        val now = System.currentTimeMillis()
        val result = JSONObject().put("ok",true)
        fun emit(item: AutomaticPacket?) {
            if (item == null) return
            result.put("packet", item.content())
            conversation.delivered(item)
        }
        when (input.getString("op")) {
            "start" -> {
                val pair = when (input.getString("side")) {
                    "a" -> ProtectedPair(A,B,ROOM,"A","B",TAG,TAG)
                    "b" -> ProtectedPair(B,A,ROOM,"B","A",TAG,TAG)
                    else -> error("Unknown fixture")
                }
                conversation = AutomaticConversation.start(pair)
                sequence = 0
                emit(conversation.next(now))
            }
            "receive" -> {
                val packet = requireNotNull(AutomaticPacket.read(JSONObject(input.getString("packet"))))
                val pair = conversation.pair
                check(packet.sender == pair.peer && packet.recipient == pair.owner && packet.tag == pair.tag)
                val event = AutomaticEvent(packet,"\$event" + sequence++,now,Long.MAX_VALUE,false)
                conversation.ingest(listOf(event),now)
                check(!conversation.incomplete)
                if (packet.kind == "data") result.put("text",checkNotNull(conversation.clear(event,now)).getString("body"))
                emit(conversation.next(now))
            }
            "send" -> emit(conversation.seal(message(input),now,Long.MAX_VALUE))
            "setup" -> {
                conversation.sealedMailbox().provision()
                emit(conversation.sealedSetup(now,NOTE,""))
            }
            "sealedSend" -> {
                val box = conversation.sealedMailbox()
                val mail = box.prepare(message(input),now,NOTE,"",newSealedReference())
                result.put("packet",mail.body.toString())
                box.sent(mail.id,now)
            }
            "sealedReceive" -> result.put("text",acceptMail(JSONObject(input.getString("packet")),now))
            "reload" -> {
                val state = conversation.save()
                try { conversation = AutomaticConversation.open(conversation.pair,state) }
                finally { state.fill(0) }
            }
            else -> error("Unknown operation")
        }
        return result.put("ready",conversation.ready)
            .put("sealed",conversation.ready && conversation.sealedMailbox().status().automaticReady)
    }
}

fun main() {
    val peer = AndroidPeer()
    System.`in`.bufferedReader(Charsets.UTF_8).forEachLine { line ->
        val response = try {
            require(line.length <= 200_000)
            peer.command(JSONObject(line)).toString()
        } catch (_: Exception) { """{"ok":false}""" }
        println(response)
        System.out.flush()
    }
}
