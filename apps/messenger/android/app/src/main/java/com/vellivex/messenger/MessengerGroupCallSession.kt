package com.vellivex.messenger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** A running call owns one native authenticated device seat and two independently encrypted media links. */
internal suspend fun runMessengerGroupCall(
    self: String,
    roomId: String,
    incoming: MessengerGroupCallEvent?,
    video: Boolean,
    allowStun: Boolean,
    repository: MatrixRepository,
    relay: MessengerGroupCallTransport,
    browser: MessengerGroupCallWebView,
    relayOnly: Boolean = false,
    startMuted: Boolean = false,
    onAccepted: (Int) -> Unit,
) {
    require(video || !browser.video)
    withTimeout(10_000) { browser.ready.await() }
    val room = requireNotNull(repository.checkedGroupCallRoom(roomId))
    val device = withContext(Dispatchers.IO) { relay.deviceId() }
    val id = incoming?.call?.id ?: MessengerGroupCall.newId()
    if (incoming != null) {
        require(incoming.isInvitation && incoming.call.binding.matches(room) && incoming.call.current() &&
            incoming.call.video == video && incoming.sender == incoming.call.caller && incoming.sender != self)
    }
    try {
        val mediaRelay = if (allowStun || relayOnly) withContext(Dispatchers.IO) { relay.mediaRelay() } else null
        if (relayOnly && mediaRelay == null) throw MissingGroupRelay()
        val invitation = incoming ?: run {
            val binding = withContext(Dispatchers.IO) { relay.create(roomId, room.members.map { it.userId }, id) }
            require(binding.matches(room))
            MessengerGroupCallEvent(MessengerGroupCall.new(id, binding, self, video), self).also {
                check(repository.sendGroupCallEvent(it))
            }
        }
        val call = invitation.call
        val identities = room.members.associate { it.userId to it.contactRevision }
        // The invitation identifies the call type. The WebView's own grant controls local capture.
        val consent = JSONObject().put("microphone", true).put("camera", browser.video)
            .put("receiveOnly", video && !browser.video).put("muted", startMuted).put("stun", allowStun && !relayOnly)
        browser.command("accept", JSONObject().put("invite", invitation.verifiedEnvelope())
            .put("room", call.binding.snapshot(room)).put("self", self).put("device", device).put("consent", consent)
            .put("mediaRelay", mediaRelay).put("relayOnly", relayOnly))
        val contribution = withTimeout(10_000) { browser.contribution.await() }
        val own = checkedGroupCallContribution(call, self, device, contribution)
        check(call.current())
        withContext(Dispatchers.IO) { relay.accept(own) }
        // A phone waking to a cached invitation must receive all three acceptances live.
        // Register public seats first. The lease only schedules the send, never authenticates
        // an acceptance or supplies a media key. Keep every observed seat fixed for this call.
        var registered = emptyMap<String, GroupCallDevice>()
        var published = false
        val accepted = mutableMapOf<String, GroupCallDevice>()
        val media = mutableMapOf<String, String>()
        val received = mutableSetOf<String>()
        var started = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val freshRoom = requireNotNull(repository.checkedGroupCallRoom(roomId))
            require(repository.state.value.selectedRoomId == roomId && call.binding.matches(freshRoom))
            require(freshRoom.members.all { it.contactRevision == identities[it.userId] })
            val snapshot = call.binding.snapshot(freshRoom)
            val lease = withContext(Dispatchers.IO) { relay.lease(call) }
            require(lease.devices[self] == GroupCallDevice(self, device, requireNotNull(own.publicKey)))
            require(registered.all { (user, seat) -> lease.devices[user] == seat })
            registered = lease.devices
            browser.command("lease", JSONObject().put("room", snapshot))
            if (!started) {
                check(call.current())
                if (!published) {
                    if (registered.size < 3) {
                        onAccepted(0)
                        delay(1400L)
                    } else {
                        // Recheck membership and lease after sending, before processing SDK echoes.
                        check(repository.sendGroupCallEvent(own))
                        published = true
                    }
                    continue
                }
                for (message in repository.state.value.messages) {
                    val event = message.groupCallEvent ?: continue
                    if (event.isInvitation || event.call != call) continue
                    val bound = lease.devices[event.sender] ?: continue
                    require(event.deviceId == bound.device && event.publicKey == bound.publicKey)
                    val key = requireNotNull(event.mediaKey)
                    require(event.sender != self || key == own.mediaKey)
                    require(media[event.sender]?.let { it == key } ?: (key !in media.values))
                    media[event.sender] = key
                    if (accepted.put(event.sender, bound) == null) {
                        browser.command("event", JSONObject().put("event", event.verifiedEnvelope())
                            .put("device", bound.json(id)).put("room", snapshot).put("media", key))
                        onAccepted(accepted.size)
                    }
                }
                if (accepted.size == 3 && browser.verified.isCompleted) {
                    browser.allowCapture()
                    started = true
                }
            }
            if (started) {
                while (true) {
                    val box = browser.outgoing.tryReceive().getOrNull() ?: break
                    withContext(Dispatchers.IO) { relay.send(call, box) }
                }
                if (browser.linksReady.isCompleted) {
                    for (member in call.members) {
                        if (member.userId == self || member.userId in received) continue
                        // The non-trickle pilot exchanges exactly one complete SDP per direction on each link.
                        val signal = withContext(Dispatchers.IO) { relay.poll(call, member.userId, 0) } ?: continue
                        received.add(member.userId)
                        browser.command("receive", JSONObject().put("box", signal.second))
                    }
                }
            }
            delay(if (started && received.size < 2) 850L else 1400L)
        }
    } finally {
        browser.close()
        withContext(NonCancellable + Dispatchers.IO) { runCatching { relay.end(id) } }
    }
}

internal fun checkedGroupCallContribution(call: MessengerGroupCall, self: String, device: String,
    contribution: JSONObject): MessengerGroupCallEvent {
    require(contribution.length() == 2 && MessengerGroupCall.fromContext(contribution.getJSONArray("context")) == call)
    val seat = contribution.getJSONArray("seat")
    val key = seat.getString(2)
    require(seat.length() == 3 && seat.getString(0) == self && seat.getString(1) == device && validGroupBase64(key, 65))
    return MessengerGroupCallEvent(call, self, device, key)
}

internal class MissingGroupRelay : Exception()
