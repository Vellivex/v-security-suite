package com.vellivex.messenger

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ClientProperties
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.WidgetCapabilities
import org.matrix.rustcomponents.sdk.WidgetCapabilitiesProvider
import org.matrix.rustcomponents.sdk.WidgetEventFilter
import org.matrix.rustcomponents.sdk.WidgetSettings
import org.matrix.rustcomponents.sdk.generateWebviewUrl
import org.matrix.rustcomponents.sdk.getElementCallRequiredPermissions
import org.matrix.rustcomponents.sdk.makeWidgetDriver
import org.matrix.rustcomponents.sdk.newVirtualElementCallWidget
import uniffi.matrix_sdk.EncryptionSystem
import uniffi.matrix_sdk.Intent
import uniffi.matrix_sdk.VirtualElementCallWidgetConfig
import uniffi.matrix_sdk.VirtualElementCallWidgetProperties
import java.net.URI
import java.util.UUID

internal const val CONFERENCE_ORIGIN = "https://appassets.androidplatform.net"
internal const val CONFERENCE_ENTRY = "$CONFERENCE_ORIGIN/element-call/index.html"
internal const val CONFERENCE_LIMIT = 20
internal const val CONFERENCE_MEMBER_EVENT = "org.matrix.msc3401.call.member"
internal data class ConferenceAvailability(val service: ConferenceService, val powerEvent: String?, val mayEnable: Boolean)

internal fun ordinaryMembersCanCall(power: JSONObject): Boolean {
    val threshold = power.optJSONObject("events")?.optInt(CONFERENCE_MEMBER_EVENT, power.optInt("state_default", 50))
        ?: power.optInt("state_default", 50)
    return threshold <= power.optInt("users_default", 0)
}

internal fun MessengerRoom.canUseConference() = isGroup && encrypted && peerVerified && canReadHistory &&
    membership == MessengerMembership.Joined && members.count { it.membership == MessengerMembership.Joined } >= 2 &&
    members.all { it.verified }

internal fun MessengerState.permitsConference(room: String) = userId != null && recovery == MessengerRecovery.Ready &&
    connection == MessengerConnection.Synced && selectedRoom?.let { it.id == room && it.canUseConference() } == true

// This is the group the user reviewed, not a reservation or a list of live call seats.
// Keep it only for this prompt. Room labels and display order do not grant access.
internal class ConferenceReview private constructor(
    private val session: Any, val owner: String, val roomId: String,
    val members: List<MessengerGroupMember>, private val revisions: Map<String, String>,
) {
    val joined = members.count { it.membership == MessengerMembership.Joined }
    val invited = members.size - joined
    override fun toString() = "ConferenceReview(private)"

    fun current(token: Any, state: MessengerState): Boolean =
        session === token && owner == state.userId && state.permitsConference(roomId) &&
            sameGroup(state.selectedRoom)

    fun confirmed(group: MessengerRoom, events: Map<String, String>): Boolean =
        sameGroup(group) && revisions == events

    private fun sameGroup(group: MessengerRoom?): Boolean =
        group != null && group.id == roomId && group.canUseConference() && normalized(group) == members

    companion object {
        private fun normalized(room: MessengerRoom) = room.members.map { it.copy(label = null) }.sortedBy { it.userId }

        fun capture(session: Any, owner: String, room: MessengerRoom, events: Map<String, String>): ConferenceReview? {
            if (!room.canUseConference() || room.members.size !in 2..GROUP_MAX_MEMBERS ||
                room.members.none { it.userId == owner && it.membership == MessengerMembership.Joined } ||
                events.size != room.members.size || events.keys != room.members.map { it.userId }.toSet() ||
                events.values.toSet().size != events.size || events.values.any { !validPollEventId(it) } ||
                room.members.any { it.membershipEvent != null && it.membershipEvent != events[it.userId] }) return null
            return ConferenceReview(session, owner, room.id, normalized(room), events.toMap())
        }
    }
}

private const val VOLATILE_CONFERENCE_PROTOCOL = "matrixrtc-volatile-v1"
internal const val CONFERENCE_FIXTURE_ORIGIN = "https://localhost:8448"
private const val CONFERENCE_FIXTURE_SFU = "wss://localhost:8449"

// A production widget must never delegate membership to Matrix room state.
// The older protocol exists solely for the isolated compatibility fixture.
internal fun ConferenceService.permittedForSession(): Boolean = volatileMembership ||
    (BuildConfig.DEBUG && homeserver == CONFERENCE_FIXTURE_ORIGIN && sfu == CONFERENCE_FIXTURE_SFU)

internal data class ConferenceService(val homeserver: String, val sfu: String, val volatileMembership: Boolean = true,
    val privateInvites: Boolean = false) {
    val sfuOrigin: String get() = URI(sfu).let { "${it.scheme}://${it.rawAuthority}" }
    val sfuHttps: String get() = "https://" + URI(sfu).rawAuthority

    companion object {
        fun parse(advertised: JSONObject, homeserver: String, legacyFixture: Boolean = false): ConferenceService? = runCatching {
            val requiredProtocol = if (legacyFixture) "matrixrtc" else VOLATILE_CONFERENCE_PROTOCOL
            require(advertised.opt("protocol") == requiredProtocol && advertised.get("maxParticipants") == CONFERENCE_LIMIT)
            val base = URI(homeserver)
            require(base.scheme == "https" && base.host != null && base.rawUserInfo == null && base.rawQuery == null &&
                base.rawFragment == null && base.rawPath.orEmpty() in setOf("", "/"))
            val origin = "${base.scheme}://${base.rawAuthority}"
            require(advertised.getString("serviceUrl").removeSuffix("/") == origin)
            val sfu = URI(advertised.getString("sfuUrl"))
            require(sfu.scheme == "wss" && sfu.host != null && sfu.rawUserInfo == null && sfu.rawFragment == null &&
                sfu.rawQuery == null && sfu.rawPath.orEmpty() in setOf("", "/") &&
                sfu.port in -1..65535 && sfu.port != 0)
            if (base.host.equals("messenger.vellivex.com",ignoreCase = true))
                require(sfu.toASCIIString() == "wss://messenger.vellivex.com")
            ConferenceService(origin, sfu.toASCIIString(), volatileMembership = !legacyFixture,
                privateInvites = !legacyFixture && advertised.opt("privateInvites") == "direct-v1")
                .also { require(it.permittedForSession()) }
        }.getOrNull()
    }
}

// Widget reactions use ordinary Matrix timeline events. Conference activity must only use
// the authenticated to-device channel. Never let the widget publish a fallback room reaction.
internal val conferenceDeniedRoomEvents = setOf(CONFERENCE_MEDIA_KEY, CONFERENCE_GESTURE,
    CONFERENCE_PROTECTED_KEY, CONFERENCE_CHALLENGE, CONFERENCE_RESPONSE, PRIVATE_CALL_SETUP,
    "m.reaction", "io.element.call.reaction", "org.matrix.rageshake_request", "m.rtc.member", "org.matrix.msc4354.rtc.member")

private const val CONFERENCE_TICKET = "org.matrix.msc4533.rtc_livekit_get_token"

internal fun conferenceTicketReply(message: JSONObject, widgetId: String): Boolean =
    message.opt("api") == "fromWidget" && message.opt("widgetId") == widgetId &&
        message.opt("action") == CONFERENCE_TICKET && message.has("response")

internal fun conferenceAdmitted(message: JSONObject, widgetId: String): Boolean {
    if (!conferenceTicketReply(message, widgetId)) return false
    val grant = message.optJSONObject("response") ?: return false
    return !grant.has("error") && !(grant.opt("jwt") as? String).isNullOrBlank()
}

internal fun conferenceCapabilities(requested: WidgetCapabilities, allowed: WidgetCapabilities,
    volatileMembership: Boolean): WidgetCapabilities {
    fun safe(filters: List<WidgetEventFilter>, maximum: List<WidgetEventFilter>) = filters.filter { filter ->
        filter in maximum && if (volatileMembership) when (filter) {
            is WidgetEventFilter.StateWithType -> filter.eventType in conferenceRoomReads
            is WidgetEventFilter.StateWithTypeAndStateKey -> filter.eventType in conferenceRoomReads
            else -> false
        } else when (filter) {
            // The fallback timeline key is readable by everyone in the chat, including non-callers.
            is WidgetEventFilter.MessageLikeWithType -> filter.eventType !in conferenceDeniedRoomEvents
            is WidgetEventFilter.ToDevice -> filter.eventType == CONFERENCE_MEDIA_KEY
            else -> true
        }
    }
    return requested.copy(
        read = safe(requested.read, allowed.read),
        send = if (volatileMembership) emptyList() else safe(requested.send, allowed.send),
        requiresClient = requested.requiresClient && allowed.requiresClient, downloadFiles = false,
        rtcTransports = requested.rtcTransports && allowed.rtcTransports,
        rtcLivekitGetToken = requested.rtcLivekitGetToken && allowed.rtcLivekitGetToken,
        rtcLivekitDelegateDelayedLeave = !volatileMembership &&
            requested.rtcLivekitDelegateDelayedLeave && allowed.rtcLivekitDelegateDelayedLeave,
        updateDelayedEvent = !volatileMembership && requested.updateDelayedEvent && allowed.updateDelayedEvent,
        sendDelayedEvent = !volatileMembership && requested.sendDelayedEvent && allowed.sendDelayedEvent,
    )
}

/** Binds one local widget to one already-verified, selected Matrix room. No Matrix bearer crosses into the WebView. */
internal class MessengerConferenceSession private constructor(
    override val url: String,
    override val service: ConferenceService,
    override val ownId: String,
    private val room: Room,
    private val client: Client,
    private val settings: WidgetSettings,
    private val lease: suspend () -> JSONObject,
    private val protection: ConferenceKeyProtection,
    private val current: () -> Boolean,
    private val privateRoute: PrivateCallRoute?,
    video: Boolean,
) : AutoCloseable, ConferenceWidgetHost {
    val activity = ConferenceActivity(ownId)
    val media = ConferenceMediaControls(video)
    val mediaDeliveryFailures = MutableStateFlow<Set<String>>(emptySet())
    private val bridge = makeWidgetDriver(settings)
    private val maximum = getElementCallRequiredPermissions(ownId, client.deviceId())
    private val incoming = Channel<String>(64)
    private val end = CompletableDeferred<Unit>()
    @Volatile private var closed = false

    override fun submit(raw: String) = !closed && raw.length <= 512_000 && incoming.trySend(raw).isSuccess

    fun requestLeave() {
        end.complete(Unit)
        activity.close()
        media.close()
    }

    suspend fun run(send: suspend (String) -> Unit, hungUp: () -> Unit): Unit = coroutineScope {
        val stop = CompletableDeferred<Unit>()
        val keys = Channel<JSONObject>(CONFERENCE_LIMIT)
        val requested = CompletableDeferred<Unit>()
        val issued = CompletableDeferred<Unit>()
        val projection = if (service.volatileMembership) MessengerVolatileConference(settings.widgetId, room.id(),
            ConferenceDevice(ownId, client.deviceId()), service.sfu, privateCall = privateRoute != null) else null
        val updates = Mutex()
        val proofId = privateRoute?.invitation?.proofId ?: room.id()
        val proof = MessengerConferenceProof(client, proofId, lease, this, protection,
            permitted = { issued.isCompleted && !closed && !end.isCompleted && projection?.left != true && current() })
        try {
            proof.start(activity) { sender, _, content ->
                launch {
                    if (privateRoute != null) {
                        check(content.opt("room_id") == proofId)
                        content.put("room_id",room.id())
                    }
                    val data = JSONObject().put("type", CONFERENCE_MEDIA_KEY).put("sender", sender)
                        .put("encrypted", true).put("content", content)
                    val out = JSONObject().put("api", "toWidget").put("widgetId", settings.widgetId)
                        .put("requestId", "vx-proof-" + UUID.randomUUID()).put("action", "send_to_device").put("data", data)
                    if (!end.isCompleted && !closed && projection?.left != true && current()) send(out.toString())
                }
            }
            // Issuing a token does not reserve a media seat. Wait for this authenticated
            // device to become ACTIVE before showing participants and call controls.
            launch(Dispatchers.IO) {
                issued.await()
                var wasAdmitted = false
                var misses = 0
                while (!end.isCompleted) {
                    check(current())
                    val seats = if (projection == null) proof.audience() else {
                        val roster = proof.widgetRoster()
                        val snapshot = if (privateRoute != null) roster?.copy(room = room.id()) else roster
                        updates.withLock {
                            if (!end.isCompleted && !closed && !projection.left) {
                                check(current())
                                projection.refresh(snapshot)?.let { send(it.toString()) }
                            }
                        }
                        snapshot?.audience
                    }
                    if (end.isCompleted) break
                    activity.update(seats)
                    when {
                        seats != null -> { wasAdmitted = true; misses = 0 }
                        wasAdmitted && ++misses >= 4 -> throw ConferenceRosterLost()
                    }
                    delay(if (seats == null) 900L else 1_500L)
                }
            }
            launch {
                requested.await()
                while (!end.isCompleted) {
                    if (privateRoute != null) check(current())
                    if (activity.admissionTimedOut()) throw ConferenceAdmissionTimeout()
                    if (issued.isCompleted) projection?.checkAlive()
                    if (activity.joinTimedOut()) throw ConferenceJoinTimeout()
                    activity.tick()
                    delay(250)
                }
            }
            launch(Dispatchers.IO) {
                for (command in activity.outgoing) {
                    check(current())
                    if (end.isCompleted) break
                    activity.complete(command, proof.sendGesture(command))
                }
            }
            launch {
                for (request in media.outgoing) {
                    check(current())
                    if (end.isCompleted) break
                    val id = request.getString("requestId")
                    if (!media.pending(id)) continue
                    if (activity.state.value.participants.isEmpty()) {
                        media.timeout(id)
                        continue
                    }
                    send(request.put("widgetId", settings.widgetId).toString())
                    launch { delay(3_000); media.timeout(id) }
                }
            }
            launch {
                end.await()
                val action = JSONObject().put("api", "toWidget").put("widgetId", settings.widgetId)
                    .put("requestId", "vx-leave-" + UUID.randomUUID()).put("action", "im.vector.hangup").put("data", JSONObject.NULL)
                send(action.toString())
            }
            launch(Dispatchers.IO) {
                bridge.driver.run(room, object : WidgetCapabilitiesProvider {
                    override suspend fun acquireCapabilities(capabilities: WidgetCapabilities) =
                        conferenceCapabilities(capabilities, maximum, service.volatileMembership)
                })
                stop.complete(Unit)
            }
            launch(Dispatchers.IO) {
                while (true) {
                    val raw = bridge.handle.recv() ?: break
                    val out = JSONObject(raw)
                    if (requested.isCompleted && !issued.isCompleted && !end.isCompleted &&
                        conferenceTicketReply(out, settings.widgetId)) {
                        if (activity.admissionTimedOut()) throw ConferenceAdmissionTimeout()
                        if (!conferenceAdmitted(out, settings.widgetId)) throw ConferenceAdmissionDenied()
                        activity.ticketIssued()
                        issued.complete(Unit)
                    }
                    if ((out.optString("action") == "send_to_device" ||
                            (projection != null && out.optString("action") == "send_event")) &&
                        out.optString("api") == "toWidget" && !out.has("response")) {
                        // The ordinary widget stream has lost the crypto SDK's authenticated sender device.
                        // Acknowledge it privately. Only the separate strictly verified subscription can deliver a key.
                        bridge.handle.send(out.put("response", JSONObject()).toString())
                    } else {
                        check(current())
                        projection?.filterDriver(out)
                        send(if (projection == null) raw else out.toString())
                    }
                }
                stop.complete(Unit)
            }
            // Admission and Olm handshakes may wait for a just-joining device. Keep the
            // widget's token, membership and hang-up actions flowing independently.
            launch(Dispatchers.IO) {
                for (event in keys) {
                    check(current())
                    val data = event.getJSONObject("data")
                    val targets = conferenceKeyTargets(data)
                    if (targets == null) {
                        val denied = JSONObject().put("message", "Invalid conference key recipients.")
                        send(event.put("response", JSONObject().put("error", denied)).toString())
                    } else {
                        val mapping = data.getJSONObject("messages")
                        val failures = JSONObject()
                        for ((body, peers) in targets.groupBy { (user, device) ->
                            mapping.getJSONObject(user).getJSONObject(device).toString()
                        }) {
                            val payload = JSONObject(body)
                            if (privateRoute != null) {
                                check(payload.opt("room_id") == room.id())
                                payload.put("room_id",proofId)
                            }
                            for ((user, device) in proof.sendKeysWithFailures(peers.toSet(), payload)) {
                                val rejected = failures.optJSONArray(user) ?: org.json.JSONArray().also { failures.put(user, it) }
                                rejected.put(device)
                            }
                        }
                        val response = JSONObject()
                        // A caller on an earlier client or without the selected
                        // protected session must not be shown as a successful
                        // media recipient. Do not disclose keys in the warning.
                        mediaDeliveryFailures.value =
                            (mediaDeliveryFailures.value - targets.map { it.first }.toSet()) +
                                failures.keys().asSequence().toSet()
                        if (failures.length() != 0) {
                            response.put("failures", failures)
                        }
                        send(event.put("response", response).toString())
                    }
                }
            }
            launch(Dispatchers.IO) {
                for (raw in incoming) {
                    check(current())
                    val event = JSONObject(raw)
                    if (event.optString("widgetId") != settings.widgetId) continue
                    val action = event.optString("action")
                    if (event.optString("api") == "toWidget" && event.has("response")) {
                        val id = event.optString("requestId")
                        if (action == CONFERENCE_DEVICE_MUTE && id.startsWith("vx-mute-")) {
                            media.observe(event.optJSONObject("response"), responseTo = id)
                        } else if (!id.startsWith("vx-")) {
                            bridge.handle.send(if (projection == null) raw else event.toString())
                        }
                        continue
                    }
                    if (event.optString("api") != "fromWidget" || event.has("response")) continue
                    if (action in setOf("io.element.join", CONFERENCE_DEVICE_MUTE, "im.vector.hangup", "io.element.close")) {
                        if (action == CONFERENCE_DEVICE_MUTE) media.observe(event.optJSONObject("data"))
                        send(event.put("response", JSONObject()).toString())
                        if (action == "im.vector.hangup" || action == "io.element.close") break
                        continue
                    }
                    val data = event.optJSONObject("data") ?: JSONObject()
                    if (action == "send_to_device") {
                        if (!keys.trySend(event).isSuccess) {
                            val error = JSONObject().put("message", "Conference key exchange is busy.")
                            send(event.put("response", JSONObject().put("error", error)).toString())
                        }
                        continue
                    }
                    if (projection != null && !projection.mayForward(action, data)) {
                        updates.withLock {
                            for (frame in projection.reply(event, issued.isCompleted, end.isCompleted)) {
                                check(current())
                                send(frame.toString())
                            }
                        }
                        continue
                    }
                    val ok = when (action) {
                        "get_openid" -> false
                        CONFERENCE_TICKET, "org.matrix.msc4533.rtc_livekit_delegate_delayed_leave" ->
                            data.optString("url") == service.sfu && data.optString("room_id") == room.id() &&
                                data.optString("slot_id") in setOf("m.call#ROOM", "m.call#room") &&
                                (!data.has("server_name") || data.optString("server_name") == client.userIdServerName())
                        "send_event" -> data.optString("type") !in conferenceDeniedRoomEvents
                        else -> true
                    }
                    if (ok) {
                        if (action == CONFERENCE_TICKET && !requested.isCompleted) {
                            activity.ticketRequested()
                            requested.complete(Unit)
                        }
                        if (action == CONFERENCE_TICKET && privateRoute != null) {
                            // Do not pass the local SDK room into MatrixRTC. Request
                            // one ticket for the invitation the caller reviewed.
                            check(!end.isCompleted && !closed && current() && projection?.left == false)
                            val ticket = privateRoute.ticket()
                            if (activity.admissionTimedOut()) throw ConferenceAdmissionTimeout()
                            check(current() && !closed && !end.isCompleted && !projection.left)
                            val reply = event.put("response",ticket)
                            if (!conferenceAdmitted(reply,settings.widgetId)) throw ConferenceAdmissionDenied()
                            activity.ticketIssued()
                            issued.complete(Unit)
                            send(reply.toString())
                            continue
                        }
                        check(bridge.handle.send(if (projection == null) raw else event.toString()))
                    } else {
                        val error = JSONObject().put("message", "This call operation is not authorised.")
                        send(event.put("response", JSONObject().put("error", error)).toString())
                    }
                }
                stop.complete(Unit)
            }
            stop.await()
            withContext(Dispatchers.Main.immediate) { hungUp() }
            throw CancellationException("Conference ended")
        } finally {
            keys.cancel()
            proof.close()
            projection?.close()
            activity.close()
            media.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        requestLeave()
        incoming.close()
        bridge.handle.close()
        bridge.driver.close()
        room.close()
    }

    companion object {
        suspend fun open(client: Client, room: Room, service: ConferenceService, video: Boolean, active: Boolean,
            lease: suspend () -> JSONObject, protection: ConferenceKeyProtection, privateRoute: PrivateCallRoute? = null,
            current: () -> Boolean): MessengerConferenceSession {
            require(service.permittedForSession())
            require((privateRoute == null) == (protection !is PrivateConferenceKeys))
            if (privateRoute != null) require(service.permitsPrivateCalls() && privateRoute.invitation.current() && current())
            val widgetId = UUID.randomUUID().toString()
            // Route playback through WebView's audio devices, including Android's current output.
            val config = VirtualElementCallWidgetConfig(intent = if (active) Intent.JOIN_EXISTING else Intent.START_CALL,
                skipLobby = false, appPrompt = false, confineToRoom = true, hideScreensharing = true,
                controlledAudioDevices = false)
            val settings = newVirtualElementCallWidget(VirtualElementCallWidgetProperties(
                elementCallUrl = CONFERENCE_ENTRY, widgetId = widgetId, encryption = EncryptionSystem.PerParticipantKeys,
            ), config)
            val rendered = generateWebviewUrl(settings, room, ClientProperties("com.vellivex.messenger", "en", "dark"))
            check(rendered.startsWith("$CONFERENCE_ENTRY#?"))
            val parts = rendered.substringAfter("#?").split('&')
            check(parts.count { it == "perParticipantE2EE=true" } == 1 && parts.none { it.startsWith("password=") })
            val intent = if (active) "join_existing" else "start_call"
            check("intent=$intent" in parts)
            // The pinned Rust enum lacks group-voice intent variants supported by the bundled Element Call.
            val fragment = parts.map { if (!video && it == "intent=$intent") "intent=${intent}_voice" else it }
            val url = "$CONFERENCE_ENTRY#?" + (fragment + "allowIceFallback=false").joinToString("&")
            return MessengerConferenceSession(url, service, client.userId(), room, client, settings, lease, protection,
                current, privateRoute, video)
        }
    }
}

internal fun conferenceKeyTargets(data: JSONObject): Set<Pair<String, String>>? = runCatching {
    require(data.getString("type") == CONFERENCE_MEDIA_KEY)
    val mapping = data.getJSONObject("messages")
    require(mapping.length() in 1..CONFERENCE_LIMIT)
    buildSet {
        for (user in mapping.keys()) {
            require(user.startsWith('@') && user.length in 2..255 && safeGroupValue(user, 255))
            val devices = mapping.getJSONObject(user)
            require(devices.length() in 1..CONFERENCE_LIMIT)
            for (device in devices.keys()) {
                require(device != "*" && safeGroupValue(device, 128) && devices.optJSONObject(device) != null)
                add(user to device)
            }
        }
        require(size in 1..CONFERENCE_LIMIT)
    }
}.getOrNull()
