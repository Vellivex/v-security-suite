// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/**
 * One automatic libsignal session per pair of current SFU seats. Only active
 * callers' device directories are checked. No joined-chat list is sent to the
 * directory, and a conference key never enters a direct chat or key store.
 * The stable contact/device pin is shared with ordinary conversations.
 */
internal class PrivateConferenceKeys(
    private val local: ConferenceDevice,
    private val invitation: PrivateCallInvite,
    members: Collection<String>,
    private val directory: suspend (Set<ConferenceDevice>) -> Map<String, ProtectedPair>,
    private val current: () -> Boolean,
    private val wall: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000L },
) : ConferenceKeyProtection, AutoCloseable {
    private val allowed = members.toSet()
    private val sessions = mutableMapOf<ConferenceDevice, Entry>()
    private var here: Pair<String,String>? = null
    private var closed = false
    private class Entry(val seat: String, val channel: AutomaticConversation, val created: Long) {
        var checked = created
        var last: AutomaticPacket? = null
        var lastSent = 0L
        var repeatAck = false
    }
    private class Outgoing(val peer: ConferenceDevice, val entry: Entry, val packet: AutomaticPacket)

    init {
        require(allowed.size in 2..GROUP_MAX_MEMBERS && allowed.size == members.size && local.user in allowed)
    }

    private fun live() = !closed && current() && invitation.current(wall())

    @Synchronized override fun acceptsFirstContact(peer: ConferenceDevice): Boolean =
        live() && peer in sessions

    @Synchronized fun ready(peer: ConferenceDevice): Boolean =
        live() && sessions[peer]?.channel?.ready == true

    @Synchronized fun acceptSetup(peer: ConferenceDevice, outer: JSONObject) {
        val active = sessions[peer] ?: return
        if (!live() || outer.length() != 2 || outer.opt("room_id") != invitation.proofId) return
        val packet = AutomaticPacket.read(outer.optJSONObject("packet") ?: return) ?: return
        val already = active.channel.ready
        if (active.channel.acceptSetupReply(packet,peer.user,peer.device,wall()) && already &&
            packet.kind == "start" && active.last?.kind == "ack") active.repeatAck = true
    }

    // Every binding includes both active connection IDs. Old setup packets,
    // including an offer from the same device after reconnect, cannot carry over.
    private fun binding(pair: ProtectedPair, audience: ConferenceAudience): ProtectedPair {
        require(pair.owner == local.user && pair.mine == local.device && pair.room == invitation.proofId)
        val seats = listOf(local.user,pair.peer).sorted().map { audience.seats.getValue(it) }
        val tag = protectedDigest(JSONArray(listOf("Private conference seats 1", pair.tag, audience.epoch) + seats).toString())
        return ProtectedPair(pair.owner,pair.peer,pair.room,pair.mine,pair.other,tag,pair.continuity)
    }

    suspend fun prepare(roster: ConferenceWidgetRoster,
        send: suspend (ConferenceDevice, JSONObject) -> Boolean): ConferenceWidgetRoster {
        val users = roster.audience.seats
        val peers = roster.devices - local
        val refresh = synchronized(this) {
            require(live() && roster.room == invitation.proofId && local in roster.devices &&
                roster.devices.size in 1..CONFERENCE_LIMIT && roster.devices.size == users.size &&
                users.keys == roster.devices.map { it.user }.toSet() && users.keys.all { it in allowed } &&
                users.values.distinct().size == users.size && users[local.user] == roster.audience.localSeat)
            val mine = roster.audience.epoch to roster.audience.localSeat
            if (mine != here) { sessions.clear(); here = mine }
            sessions.entries.removeAll { (id,entry) -> id !in peers || users[id.user] != entry.seat }
            peers.filterTo(linkedSetOf()) {
                sessions[it]?.let { entry -> elapsed() - entry.checked !in 0L until 30_000L } != false
            }
        }
        if (refresh.isNotEmpty()) {
            val verified = directory(refresh)
            synchronized(this) {
                check(live() && verified.keys == refresh.map { it.user }.toSet())
                for (device in refresh) {
                    val pair = binding(verified.getValue(device.user),roster.audience)
                    check(pair.peer == device.user && pair.other == device.device)
                    val existing = sessions[device]
                    if (existing == null) {
                        sessions[device] = Entry(users.getValue(device.user),AutomaticConversation.start(pair),elapsed())
                    } else {
                        check(existing.channel.pair.tag == pair.tag)
                        existing.checked = elapsed()
                    }
                }
            }
        }
        val requests = synchronized(this) {
            check(live())
            sessions.mapNotNull { (peer, entry) ->
                check(entry.channel.ready || elapsed() - entry.created in 0L..30_000L)
                val packet = entry.channel.next(wall()) ?: entry.last?.takeIf {
                    (entry.repeatAck || !entry.channel.ready) && elapsed() - entry.lastSent >= 2_000L
                } ?: return@mapNotNull null
                check(packet.kind != "data")
                Outgoing(peer,entry,packet)
            }
        }
        coroutineScope {
            requests.map { task -> async {
                val wire = JSONObject().put("room_id",invitation.proofId).put("packet",JSONObject(task.packet.content()))
                val sent = try {
                    synchronized(this@PrivateConferenceKeys) { live() && sessions[task.peer] === task.entry } &&
                        send(task.peer,wire)
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { false }
                synchronized(this@PrivateConferenceKeys) {
                    if (sent && live() && sessions[task.peer] === task.entry) {
                        task.entry.channel.delivered(task.packet)
                        task.entry.last = task.packet
                        task.entry.lastSent = elapsed()
                        task.entry.repeatAck = false
                    }
                }
            } }.awaitAll()
        }
        return synchronized(this) {
            check(live())
            val ready = roster.devices.filterTo(linkedSetOf()) { it == local || sessions[it]?.channel?.ready == true }
            val ids = ready.map { it.user }.toSet()
            roster.copy(devices = ready, audience = roster.audience.copy(seats = users.filterKeys { it in ids }))
        }
    }

    override suspend fun send(peer: ConferenceDevice, content: JSONObject,
        post: suspend (JSONObject) -> Boolean): Boolean {
        val (entry, packet) = synchronized(this) {
            val entry = sessions[peer] ?: return false
            val now = wall()
            if (!live() || !entry.channel.ready || entry.channel.pending || content.opt("room_id") != invitation.proofId)
                return false
            entry to entry.channel.seal(content,now,minOf(invitation.expires,now + 60_000L),toDevice = true)
        }
        var sent = false
        try {
            sent = post(JSONObject(packet.content()))
            return sent
        } finally {
            synchronized(this) {
                if (sent) entry.channel.delivered(packet) else entry.channel.abandon(packet)
            }
        }
    }

    override suspend fun open(peer: ConferenceDevice, packet: JSONObject): JSONObject? = synchronized(this) {
        if (!live()) return null
        val entry = sessions[peer] ?: return null
        val wire = automaticTarget(packet,local.user,peer.user) ?: return null
        if (wire.kind != "data") return null
        val now = wall()
        entry.channel.receiveDevice(AutomaticEvent(wire,"private-" + wire.reference,now,invitation.expires,false,true),now)
            ?.takeIf { it.opt("room_id") == invitation.proofId }
    }

    @Synchronized override fun close() {
        closed = true
        sessions.clear()
        here = null
    }
}
