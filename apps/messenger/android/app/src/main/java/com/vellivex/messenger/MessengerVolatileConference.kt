package com.vellivex.messenger

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class ConferenceWidgetRoster(val room: String, val audience: ConferenceAudience, val devices: Set<ConferenceDevice>)

// These are the ordinary state reads made by the pinned Element Call compatibility widget.
// No timeline, sticky events, other call memberships, delayed events or room writes use the driver.
internal val conferenceRoomReads = setOf("m.room.create", "m.room.name", "m.room.member", "m.room.encryption")

/**
 * Local projection for one room, widget and device. It is never a source of authority for
 * admission, media keys or gestures. Only the native proof channel can authorise recipients.
 * Session serialises changes and delivery so an older update cannot overtake a departure.
 */
internal class MessengerVolatileConference(
    private val widget: String,
    private val room: String,
    private val local: ConferenceDevice,
    private val sfu: String,
    private val wall: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000L },
    private val privateCall: Boolean = false,
) : AutoCloseable {
    private data class Pending(val id: String, val duration: Long, val deadline: Long)
    private data class Peer(val seat: String, val event: JSONObject, val refresh: Long)
    @Volatile private var pending: Pending? = null
    private var own: JSONObject? = null
    private var epoch: String? = null
    @Volatile var left = false
        private set
    private val peers = mutableMapOf<ConferenceDevice, Peer>()

    // Explicit allowlist, in addition to removing write capabilities in the SDK. The session
    // still checks the token's SFU, homeserver, slot and room before forwarding it.
    fun mayForward(action: String, data: JSONObject): Boolean = when (action) {
        "supported_api_versions", "content_loaded", "set_always_on_screen",
        "org.matrix.msc4515.get_rtc_transports" -> true
        "org.matrix.msc4533.rtc_livekit_get_token" -> !left && data.opt("member_id") == member(local)
        "org.matrix.msc2876.read_events" -> data.optString("type") in conferenceRoomReads && readsHere(data)
        else -> false
    }

    private fun readsHere(data: JSONObject): Boolean {
        val rooms = data.optJSONArray("room_ids") ?: return false
        return rooms.length() == 1 && rooms.opt(0) == room && data.opt("state_key") == true
    }

    // The widget still needs membership IDs. Keep legacy profile fields, invitation details and
    // unsigned previous state out of its local copy. This does not change what the homeserver sees.
    private fun widgetState(event: JSONObject): JSONObject? {
        val type = event.opt("type") as? String ?: return null
        val key = event.opt("state_key") as? String ?: return null
        if (event.opt("room_id") != room || type !in conferenceRoomReads) return null
        val source = event.optJSONObject("content") ?: return null
        val content = JSONObject()
        when (type) {
            "m.room.member" -> {
                // A private call uses a local direct-chat rendering context.
                // Populate other identities only from authenticated live seats.
                if (privateCall && key != local.user) return null
                val membership = source.opt("membership") as? String ?: return null
                if (membership !in setOf("join", "invite", "leave", "ban", "knock")) return null
                content.put("membership", membership)
            }
            "m.room.name" -> content.put("name", PRIVATE_GROUP_NAME)
            "m.room.encryption" -> {
                if (source.opt("algorithm") != "m.megolm.v1.aes-sha2") return null
                content.put("algorithm", "m.megolm.v1.aes-sha2")
            }
            "m.room.create" -> {
                (source.opt("room_version") as? String)?.let { content.put("room_version", it) }
                (source.opt("creator") as? String)?.takeIf { it == event.opt("sender") }
                    ?.let { content.put("creator", it) }
            }
            else -> return null
        }
        val clean = JSONObject().put("room_id", room).put("type", type).put("state_key", key).put("content", content)
        (event.opt("event_id") as? String)?.let { clean.put("event_id", it) }
        (event.opt("sender") as? String)?.let { clean.put("sender", it) }
        (event.opt("origin_server_ts") as? Number)?.let { clean.put("origin_server_ts", it) }
        return clean
    }

    // Keep the initial update, even when empty. The embedded client's initial sync awaits it.
    @Synchronized fun filterDriver(message: JSONObject) {
        fun filter(data: JSONObject, field: String) {
            val list = data.getJSONArray(field)
            val allowed = JSONArray()
            for (i in 0 until list.length()) {
                widgetState(list.getJSONObject(i))?.let { allowed.put(it) }
            }
            if (privateCall && message.optString("action") == "org.matrix.msc2876.read_events" &&
                message.optJSONObject("data")?.opt("type") == "m.room.member")
                peers.keys.forEach { allowed.put(projectedMember(it,true)) }
            data.put(field, allowed)
        }
        when (message.optString("action")) {
            "update_state" -> filter(message.getJSONObject("data"), "state")
            "org.matrix.msc2876.read_events" -> message.optJSONObject("response")?.let {
                if (!it.has("error")) filter(it, "events")
            }
        }
    }

    private fun member(id: ConferenceDevice) = "${id.user}:${id.device}"
    private fun key(id: ConferenceDevice) = "_${id.user}_${id.device}_m.call"

    private fun update(state: JSONArray): JSONObject = JSONObject().put("api", "toWidget").put("widgetId", widget)
        .put("requestId", "vx-members-" + UUID.randomUUID()).put("action", "update_state")
        .put("data", JSONObject().put("state", state))

    private fun event(id: ConferenceDevice, stateKey: String, body: JSONObject) =
        JSONObject().put("event_id", "\$" + UUID.randomUUID()).put("room_id", room)
            .put("type", CONFERENCE_MEMBER_EVENT).put("state_key", stateKey).put("sender", id.user)
            .put("origin_server_ts", wall()).put("content", body)

    private fun projectedMember(id: ConferenceDevice, joined: Boolean) =
        event(id,id.user,JSONObject().put("membership",if (joined) "join" else "leave"))
            .put("type","m.room.member")

    private fun membership(id: ConferenceDevice, created: Long, expires: Long): JSONObject =
        JSONObject().put("application", "m.call").put("call_id", "").put("scope", "m.room")
            .put("device_id", id.device).put("membershipID", member(id))
            .put("created_ts", created).put("expires", expires)
            .put("focus_active", JSONObject().put("type", "livekit").put("focus_selection", "multi_sfu"))
            .put("foci_preferred", JSONArray().put(JSONObject().put("type", "livekit").put("url", sfu)))

    private fun validJoin(body: JSONObject): Boolean {
        val routes = body.optJSONArray("foci_preferred") ?: return false
        val route = routes.optJSONObject(0) ?: return false
        val active = body.optJSONObject("focus_active") ?: return false
        return body.opt("application") == "m.call" && body.opt("call_id") == "" && body.opt("scope") == "m.room" &&
            body.opt("device_id") == local.device && body.opt("membershipID") == member(local) &&
            active.opt("type") == "livekit" && active.opt("focus_selection") == "multi_sfu" &&
            routes.length() == 1 && route.length() == 2 && route.opt("type") == "livekit" && route.opt("url") == sfu
    }

    private fun millis(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }?.takeIf { it > 0 }

    /** Handle only local state. No rejected request, including a new SDK action, falls back to Matrix. */
    @Synchronized fun reply(request: JSONObject, issued: Boolean, leaving: Boolean): List<JSONObject> {
        fun answer(data: JSONObject) = JSONObject(request.toString()).put("response", data)
        fun denied() = listOf(answer(JSONObject().put("error", JSONObject().put("message", "Unavailable in this call."))))
        if (request.opt("widgetId") != widget || request.opt("api") != "fromWidget" || request.has("response")) return denied()
        val data = request.optJSONObject("data") ?: return denied()
        val action = request.optString("action")
        if (action == "org.matrix.msc2876.read_events" && data.opt("type") == CONFERENCE_MEMBER_EVENT && readsHere(data)) {
            val events = JSONArray()
            if (issued && !leaving && !left) {
                own?.let { events.put(it) }
                peers.values.forEach { events.put(it.event) }
            }
            return listOf(answer(JSONObject().put("events", events)))
        }
        if (!issued || left) return denied()
        checkAlive()
        if (action == "org.matrix.msc4157.update_delayed_event") {
            val scheduled = pending ?: return denied()
            if (data.length() != 2 || data.opt("delay_id") != scheduled.id) return denied()
            when (data.opt("action")) {
                "cancel" -> pending = null
                "restart" -> if (!leaving) pending = scheduled.copy(deadline = elapsed() + scheduled.duration) else return denied()
                "send" -> {
                    val echo = event(local, own?.getString("state_key") ?: key(local), JSONObject())
                    return listOf(answer(JSONObject()), leave(echo))
                }
                else -> return denied()
            }
            return listOf(answer(JSONObject()))
        }
        if (action != "send_event" || data.opt("type") != CONFERENCE_MEMBER_EVENT || data.opt("room_id") != room ||
            data.has("sticky_duration_ms") || data.has("parent_delay_id")) return denied()
        val stateKey = data.opt("state_key") as? String ?: return denied()
        if (stateKey != key(local) && stateKey != key(local).drop(1)) return denied()
        if (own != null && own?.opt("state_key") != stateKey) return denied()
        val body = data.optJSONObject("content") ?: return denied()
        if (data.has("delay")) {
            val duration = millis(data.opt("delay")) ?: return denied()
            if (leaving || body.length() != 0 || pending != null || duration > 3_600_000) return denied()
            val id = UUID.randomUUID().toString()
            pending = Pending(id, duration, elapsed() + duration)
            return listOf(answer(JSONObject().put("delay_id", id)))
        }
        val echo = if (body.length() == 0) event(local, stateKey, JSONObject()) else {
            if (leaving || !validJoin(body)) return denied()
            val expires = millis(body.opt("expires")) ?: return denied()
            val created = own?.getJSONObject("content")?.getLong("created_ts") ?: wall()
            val content = membership(local, created, expires)
            val intent = body.opt("m.call.intent")
            if (intent == "audio" || intent == "video") content.put("m.call.intent", intent)
            event(local, stateKey, content).also { own = it }
        }
        val response = answer(JSONObject().put("event_id", echo.getString("event_id")))
        return listOf(response, if (body.length() == 0) leave(echo) else update(JSONArray().put(echo)))
    }

    private fun leave(echo: JSONObject): JSONObject {
        val state = JSONArray().put(echo)
        peers.keys.forEach { state.put(event(it, key(it), JSONObject())) }
        close()
        return update(state)
    }

    // An expired local delayed leave ends the session. Other phones independently
    // remove this device once the media server no longer reports an ACTIVE seat.
    fun checkAlive() {
        pending?.let { check(elapsed() < it.deadline) { "Conference membership expired" } }
    }

    @Synchronized fun refresh(snapshot: ConferenceWidgetRoster?): JSONObject? {
        if (left || own == null) return null
        val seats = snapshot?.audience
        val devices = snapshot?.devices.orEmpty()
        if (seats != null) {
            check(snapshot.room == room && local in devices && seats.seats[local.user] == seats.localSeat &&
                devices.size in 1..CONFERENCE_LIMIT && devices.size == seats.seats.size &&
                devices.all { it.valid() } && devices.map { it.user }.toSet() == seats.seats.keys &&
                devices.map(::key).toSet().size == devices.size)
            check(epoch == null || epoch == seats.epoch) { "Conference changed" }
            epoch = seats.epoch
        }
        val state = JSONArray()
        val departed = peers.filter { (id, peer) -> id !in devices || peer.seat != seats?.seats?.get(id.user) }
        for (id in departed.keys) {
            peers.remove(id)
            state.put(event(id, key(id), JSONObject()))
            if (privateCall) state.put(projectedMember(id,false))
        }
        for (id in devices) {
            // A seat replacement must be observed as a departure before a fresh join.
            if (id == local || departed.keys.any { it.user == id.user }) continue
            val previous = peers[id]
            if (previous != null && elapsed() < previous.refresh) continue
            if (privateCall && previous == null) state.put(projectedMember(id,true))
            val now = wall()
            val created = previous?.event?.getJSONObject("content")?.getLong("created_ts") ?: now
            val body = membership(id, created, (now - created).coerceAtLeast(0L) + 30_000L)
            val next = event(id, key(id), body)
            peers[id] = Peer(checkNotNull(seats).seats.getValue(id.user), next, elapsed() + 15_000L)
            state.put(next)
        }
        return if (state.length() == 0) null else update(state)
    }

    @Synchronized override fun close() {
        left = true
        own = null
        pending = null
        epoch = null
        peers.clear()
    }
}
