package com.vellivex.messenger

import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal const val CONFERENCE_GESTURE = "com.vellivex.conference.gesture.v1"
internal const val CONFERENCE_DEVICE_MUTE = "io.element.device_mute"
private const val REACTION_MS = 3_000L
private const val HAND_MS = 45_000L
private const val MAX_AGE_MS = 12_000L

internal data class ConferenceAudience(val epoch: String, val localSeat: String, val seats: Map<String, String>)

internal data class ConferenceGesture(val code: String, val sequence: Int, val sentAt: Long) {
    fun valid(wallTime: Long) = sequence > 0 && (code in callEmoji || code == "up" || code == "down") &&
        sentAt in (wallTime - MAX_AGE_MS)..(wallTime + 5_000L)

    fun body(room: String): JSONObject = JSONObject().put("room_id", room).put("code", code)
        .put("sequence", sequence).put("sent_at", sentAt)

    companion object {
        fun parse(body: JSONObject, wallTime: Long): ConferenceGesture? {
            // Only an allowlisted verb and sequencing metadata may cross this channel.
            // The other two fields are room_id and the authenticated seat binding.
            if (body.length() != 5 || body.opt("room_id") !is String) return null
            val binding = body.optJSONObject(CONFERENCE_BINDING) ?: return null
            if (binding.length() != 3 || binding.opt("epoch") !is String ||
                binding.optJSONArray("from") == null || binding.optJSONArray("to") == null) return null
            val code = body.opt("code") as? String ?: return null
            val sequence = body.opt("sequence") as? Int ?: return null
            val sentAt = when (val v = body.opt("sent_at")) {
                is Int -> v.toLong()
                is Long -> v
                else -> return null
            }
            return ConferenceGesture(code, sequence, sentAt).takeIf { it.valid(wallTime) }
        }
    }
}

internal class ConferenceJoinTimeout : IllegalStateException()
internal class ConferenceAdmissionTimeout : IllegalStateException()
internal class ConferenceAdmissionDenied : IllegalStateException()
internal class ConferenceRosterLost : IllegalStateException()

internal data class ConferenceAttendance(
    val participants: List<String> = emptyList(),
    val hands: List<String> = emptyList(),
    val reactions: Map<String, String> = emptyMap(),
    val busy: Boolean = false,
    val notice: String? = null,
    val checkingSeat: Boolean = false,
    val showReactions: Boolean = true,
    val checkingAdmission: Boolean = false,
)

internal data class ConferenceCommand(val audience: ConferenceAudience, val gesture: ConferenceGesture)

/** One foreground call. No room messages, saved state or playback after a caller reconnects. */
internal class ConferenceActivity(
    private val own: String,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wall: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val mutable = MutableStateFlow(ConferenceAttendance())
    val state = mutable.asStateFlow()
    val outgoing = Channel<ConferenceCommand>(1)
    private var audience: ConferenceAudience? = null
    private var previous: ConferenceAudience? = null
    private val hands = linkedMapOf<String, Long>()
    private val reactions = linkedMapOf<String, Pair<String, Long>>()
    // Bind counters to a connection, including a short gap in the active roster. A departed
    // seat's opaque counter is needed only for the remainder of the replay window.
    private val received = mutableMapOf<String, Pair<Int, Long>>()
    private var counter = 0
    private var inFlight: ConferenceCommand? = null
    private var cooldown = 0L
    private var closed = false
    private var notice: Pair<String, Long>? = null
    private var showReactions = true
    private var admissionDeadline: Long? = null
    private var joinDeadline: Long? = null

    // The lobby may stay open while the caller checks their mic and camera.
    // Start the admission clock only for a valid, forwarded ticket request.
    @Synchronized fun ticketRequested() {
        if (closed || previous != null || joinDeadline != null || admissionDeadline != null) return
        admissionDeadline = now() + 20_000L
        tick()
    }

    @Synchronized fun admissionTimedOut() = !closed && admissionDeadline?.let { now() >= it } == true

    // The signed ticket has a 30-second join window. Time in the lobby does not count.
    @Synchronized fun ticketIssued() {
        if (closed || previous != null || joinDeadline != null) return
        admissionDeadline = null
        joinDeadline = now() + 30_000L
        tick()
    }

    @Synchronized fun joinTimedOut() = !closed && joinDeadline?.let { now() >= it } == true

    @Synchronized fun showReactions(enabled: Boolean) {
        if (closed || audience == null) return
        showReactions = enabled
        if (!enabled) reactions.clear()
        tick()
    }

    @Synchronized fun update(next: ConferenceAudience?) {
        if (closed) return
        val old = previous
        val same = next != null && old != null && next.epoch == old.epoch && next.localSeat == old.localSeat
        fun stillHere(user: String) = same && user in next.seats && old.seats[user] == next.seats[user]
        if (next != null) {
            if (!same) received.clear()
            admissionDeadline = null
            joinDeadline = null
            previous = next
        }
        hands.keys.removeAll { !stillHere(it) }
        reactions.keys.removeAll { !stillHere(it) }
        if (!same) notice = null
        audience = next
        tick()
    }

    @Synchronized fun tick() {
        if (closed) return
        val clock = now()
        received.entries.removeAll { it.value.second <= clock && it.key !in audience?.seats?.values.orEmpty() }
        hands.entries.removeAll { it.value <= clock }
        reactions.entries.removeAll { it.value.second <= clock }
        if ((notice?.second ?: 0L) <= clock) notice = null
        mutable.value = ConferenceAttendance(audience?.seats?.keys?.sorted().orEmpty(), hands.keys.toList(),
            reactions.mapValues { it.value.first }, inFlight != null || clock < cooldown, notice?.first,
            checkingSeat = audience == null && (joinDeadline != null || previous != null),
            showReactions = showReactions, checkingAdmission = admissionDeadline != null)
    }

    @Synchronized fun request(code: String): Boolean {
        val current = audience ?: return false
        if (closed || inFlight != null || now() < cooldown || current.seats.size < 2) return false
        val command = ConferenceCommand(current, ConferenceGesture(code, ++counter, wall()))
        if (!command.gesture.valid(wall()) || !outgoing.trySend(command).isSuccess) return false
        inFlight = command
        cooldown = now() + 900
        tick()
        return true
    }

    @Synchronized fun complete(command: ConferenceCommand, delivered: Int) {
        if (closed || command != inFlight) return
        inFlight = null
        if (command.audience == audience) {
            if (delivered > 0) display(own, command.gesture.code)
            if (delivered < command.audience.seats.size - 1) {
                notice = (if (delivered == 0) "Could not send to the current callers."
                    else "Some callers could not receive this.") to (now() + REACTION_MS)
            }
        }
        tick()
    }

    @Synchronized fun receive(epoch: String, localSeat: String, user: String, senderSeat: String, event: ConferenceGesture) {
        val current = audience ?: return
        if (closed || user == own || current.epoch != epoch || current.localSeat != localSeat ||
            current.seats[user] != senderSeat || !event.valid(wall()) || event.sequence <= (received[senderSeat]?.first ?: 0)) return
        if (senderSeat !in received && received.size >= CONFERENCE_LIMIT * 3) return
        received[senderSeat] = event.sequence to (now() + MAX_AGE_MS + 5_000L)
        display(user, event.code)
        tick()
    }

    private fun display(user: String, code: String) {
        when (code) {
            "up" -> hands[user] = now() + HAND_MS
            "down" -> hands.remove(user)
            else -> if (showReactions) reactions[user] = callEmoji.getValue(code) to (now() + REACTION_MS)
        }
    }

    @Synchronized override fun close() {
        closed = true
        audience = null
        previous = null
        admissionDeadline = null
        joinDeadline = null
        inFlight = null
        notice = null
        outgoing.cancel()
        received.clear()
        hands.clear()
        reactions.clear()
        mutable.value = ConferenceAttendance()
    }
}

internal data class ConferenceCapture(val audio: Boolean, val video: Boolean, val pending: Boolean = false)

/** Element Call's supported DeviceMute request is a partial update. Never toggle the other device. */
internal class ConferenceMediaControls(private val videoAllowed: Boolean) : AutoCloseable {
    private val mutable = MutableStateFlow<ConferenceCapture?>(null)
    val state = mutable.asStateFlow()
    val outgoing = Channel<JSONObject>(1)
    private var waiting: String? = null
    private var closed = false

    @Synchronized fun observe(data: JSONObject?, responseTo: String? = null) {
        if (closed || responseTo != null && responseTo != waiting) return
        val audio = data?.opt("audio_enabled") as? Boolean ?: return
        val video = data.opt("video_enabled") as? Boolean ?: return
        waiting = null
        mutable.value = ConferenceCapture(audio, videoAllowed && video)
    }

    @Synchronized fun toggle(camera: Boolean) {
        val current = mutable.value ?: return
        if (closed || waiting != null || camera && !videoAllowed) return
        val id = "vx-mute-" + UUID.randomUUID()
        val update = if (camera) JSONObject().put("video_enabled", !current.video)
            else JSONObject().put("audio_enabled", !current.audio)
        val request = JSONObject().put("api", "toWidget").put("action", CONFERENCE_DEVICE_MUTE)
            .put("requestId", id).put("data", update)
        if (outgoing.trySend(request).isSuccess) {
            waiting = id
            mutable.value = current.copy(pending = true)
        }
    }

    @Synchronized fun pending(id: String) = !closed && id == waiting

    @Synchronized fun timeout(id: String) {
        if (!pending(id)) return
        // An unacknowledged change is unknown. The widget remains available to the user.
        waiting = null
        mutable.value = null
    }

    @Synchronized override fun close() {
        closed = true
        waiting = null
        outgoing.cancel()
        mutable.value = null
    }
}
