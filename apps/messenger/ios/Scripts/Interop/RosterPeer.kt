// SPDX-License-Identifier: AGPL-3.0-only
package com.vellivex.messenger

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

// Test-only adapter around the app's actual v3 group engine. Every instance
// owns a fresh in-memory book. No Android context, disk, service or account.
internal class RosterPeer(private val owner: String) {
    private val users = listOf("@alpha:fixture.test", "@bravo:fixture.test", "@charlie:fixture.test")
    private val book = PrivateRosterBook.memory(owner)
    private val keys = users.mapIndexed { index, user ->
        val key = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32) { (3 + index).toByte() })
        user to ContactKeyRevision(key)
    }.toMap()

    fun receive(sender: String, content: JSONObject, now: Long, result: JSONObject) {
        require(sender in users)
        result.put("accepted",book.receive(sender,content,now))
        result.put("expires",privateRosterExpiry(content,now).toString())
    }

    fun take(peer: String, now: Long): JSONObject {
        require(peer in users)
        val copy = book.nextOutgoing(now).single { it.peer == peer }
        check(book.current(copy,now) && book.delivered(copy))
        return copy.content
    }

    fun command(input: JSONObject, result: JSONObject, now: Long): JSONObject {
        val peer = input.optString("peer","")
        val id = input.optString("id","")
        val group = book.groups(now).singleOrNull { it.id == id }
        val local = group?.let { localRosterView(it,owner,keys) }
        when(input.getString("action")) {
            "create" -> result.put("id",book.create("Private fixture",users - owner,direct = true))
            "accept" -> book.accept(id)
            "admin" -> book.admin(id,peer,true)
            "remove" -> book.remove(id,peer)
            "leave" -> book.leave(id)
            "receive" -> receive(peer,JSONObject(input.getString("packet")),now,result)
            "next" -> result.put("packet",take(peer,now).toString())
            "post" -> {
                val text = rosterText(input.getString("text"))
                book.post(id,withRosterKeys(text,local),now,now+600_000L)
            }
            "view" -> {
                result.put("pending",book.pendingCount(now))
                if (group != null) {
                    result.put("members",JSONArray(group.members)).put("status",group.status.name)
                    result.put("admins",JSONArray(group.admins.sorted())).put("readOnly",JSONArray(group.readOnly.sorted()))
                    result.put("revision",group.revision).put("awaiting",JSONArray(group.awaiting.sorted()))
                    result.put("messages",JSONArray(group.messages.map { it.content }))
                    result.put("claims",JSONArray(group.messages.map { it.keyView?.digest ?: "" }))
                    result.put("local",local?.digest)
                }
            }
            else -> error("Unknown group command")
        }
        return result
    }
}
