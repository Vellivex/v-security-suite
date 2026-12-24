package com.vellivex.messenger

import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ShieldState
import org.matrix.rustcomponents.sdk.ToDeviceMessage
import org.matrix.rustcomponents.sdk.ToDeviceMessageListener

internal const val CONFERENCE_MEDIA_KEY = "io.element.call.encryption_keys"
// Only the local widget uses Element's key event. Require the protected
// protocol for both device admission and key delivery, including on rejoin.
internal const val CONFERENCE_PROTECTED_KEY = "com.vellivex.conference.media.v2"
internal const val CONFERENCE_CHALLENGE = "com.vellivex.conference.challenge.v2"
internal const val CONFERENCE_RESPONSE = "com.vellivex.conference.response.v2"
internal const val CONFERENCE_BINDING = "com.vellivex.conference.binding.v1"
private val TYPES = listOf(CONFERENCE_CHALLENGE, CONFERENCE_RESPONSE, CONFERENCE_PROTECTED_KEY, CONFERENCE_GESTURE, PRIVATE_CALL_SETUP)
private const val MAX_TARGETS = CONFERENCE_LIMIT - 1
private const val MAX_WIRE_CHARS = 16_384
private const val MAX_PROTECTED_WIRE = 48 * 1024
private const val PROOF_LIFETIME_MS = 30_000L
private val random = SecureRandom()

internal data class ConferenceDevice(val user: String, val device: String) {
    fun valid() = user.startsWith("@") && value(user, 255) && value(device, 255) && device != "*"
}

private fun value(text: String, max: Int) = text.length in 1..max && text.none { it <= ' ' || it == '\u007f' }

private data class Seat(val id: ConferenceDevice, val incarnation: String, val member: String) {
    fun row(): JSONArray = JSONArray().put(id.user).put(id.device).put(incarnation).put(member)
    companion object {
        fun parse(row: JSONArray): Seat {
            require(row.length() == 4 && (0 until 4).all { row.get(it) is String })
            val seat = Seat(ConferenceDevice(row.getString(0), row.getString(1)), row.getString(2), row.getString(3))
            require(seat.id.valid() && value(seat.incarnation, 255) && value(seat.member, 512))
            return seat
        }
    }
}

private data class Roster(val epoch: String, val seats: Map<ConferenceDevice, Seat>) {
    companion object {
        fun parse(body: JSONObject): Roster {
            val epoch = body.getString("epoch")
            require(body.get("epoch") is String && value(epoch, 255))
            val rows = body.getJSONArray("devices")
            require(rows.length() in 1..CONFERENCE_LIMIT)
            val devices = (0 until rows.length()).map { Seat.parse(rows.getJSONArray(it)) }
            require(devices.map { it.id.user }.toSet().size == devices.size)
            require(devices.map { it.incarnation }.toSet().size == devices.size)
            return Roster(epoch, devices.associateBy { it.id })
        }
    }
}

private data class Pairing(val epoch: String, val from: Seat, val to: Seat) {
    fun inRoster(roster: Roster): Boolean =
        epoch == roster.epoch && roster.seats[from.id] == from && roster.seats[to.id] == to

    fun request(room: String, nonce: String): JSONObject = JSONObject().put("room_id", room)
        .put("epoch", epoch).put("from", from.row()).put("to", to.row()).put("nonce", nonce)

    companion object {
        fun parse(obj: JSONObject) = Pairing(obj.getString("epoch"), Seat.parse(obj.getJSONArray("from")),
            Seat.parse(obj.getJSONArray("to")))
    }
}

/** Uses the same device-bound automatic session as this room's messages.
 * A failed post never causes a clear key to be sent to the transport. */
internal interface ConferenceKeyProtection {
    fun acceptsFirstContact(peer: ConferenceDevice): Boolean = false
    suspend fun send(peer: ConferenceDevice, content: JSONObject, post: suspend (JSONObject) -> Boolean): Boolean
    suspend fun open(peer: ConferenceDevice, packet: JSONObject): JSONObject?
}

internal interface ConferenceProofTransport {
    val local: ConferenceDevice
    fun listen(receive: (String, ConferenceDevice, String) -> Unit): AutoCloseable
    suspend fun send(type: String, recipients: Set<ConferenceDevice>, content: JSONObject): Set<ConferenceDevice>
}

// Olm supplies device metadata separately from the body. Its to-device events
// do not carry a Megolm room-session ID. A first-use shield is eligible only
// for the precise device already admitted to this room's automatic session.
internal fun attestedConferenceSender(message: ToDeviceMessage,
    acceptsFirstContact: (ConferenceDevice) -> Boolean = { false }): ConferenceDevice? {
    val info = message.encryptionInfo ?: return null
    val device = info.senderDeviceId ?: return null
    val peer = ConferenceDevice(info.senderId, device)
    if (info.senderId != message.senderId || !peer.valid() || info.senderCurve25519Key.isNullOrBlank()) return null
    val first = info.shieldStateStrict != ShieldState.None && acceptsFirstContact(peer)
    return peer.takeIf { automaticShields(info.shieldStateStrict, info.shieldState, first) }
}

private class SdkConferenceTransport(private val client: Client, private val protection: ConferenceKeyProtection) : ConferenceProofTransport {
    override val local = ConferenceDevice(client.userId(), client.deviceId())
    override fun listen(receive: (String, ConferenceDevice, String) -> Unit): AutoCloseable {
        val handle = client.subscribeToCustomToDeviceMessages(TYPES, object : ToDeviceMessageListener {
            override fun onMessage(message: ToDeviceMessage) {
                val sender = attestedConferenceSender(message, protection::acceptsFirstContact) ?: return
                receive(message.eventType, sender, message.content)
            }
        })
        return AutoCloseable { handle.cancel(); handle.close() }
    }

    override suspend fun send(type: String, recipients: Set<ConferenceDevice>, content: JSONObject): Set<ConferenceDevice> {
        require(recipients.isNotEmpty() && recipients.all { it.valid() && it != local })
        val devices = recipients.groupBy({ it.user }, { it.device })
        val failures = client.sendEncryptedToDeviceMessage(type, devices, content.toString()).failures
        return failures.flatMap { (user, devices) -> devices.map { ConferenceDevice(user, it) } }.toSet()
    }
}

private suspend inline fun <T> checked(block: () -> T): T? = try {
    block()
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: Exception) {
    null
}

internal class MessengerConferenceProof internal constructor(
    private val transport: ConferenceProofTransport,
    private val roomId: String,
    private val lease: suspend () -> JSONObject,
    parent: CoroutineScope,
    private val protection: ConferenceKeyProtection,
    private val attemptMs: Long = 2_000L,
    private val rosterRetryMs: Long = 500L,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val permitted: () -> Boolean = { true },
) : AutoCloseable {
    constructor(client: Client, roomId: String, lease: suspend () -> JSONObject, scope: CoroutineScope,
        protection: ConferenceKeyProtection, permitted: () -> Boolean = { true }) :
        this(SdkConferenceTransport(client, protection), roomId, lease, scope, protection, permitted = permitted)

    private data class Pending(val nonce: String, val result: CompletableDeferred<Boolean>)
    private data class Event(val sender: ConferenceDevice, val body: JSONObject)
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val lock = Any()
    private val leaseLock = Mutex()
    private var cachedRoster: Roster? = null
    private var fetchedAt: Long? = null
    private val pending = mutableMapOf<Pairing, Pending>()
    private val verified = mutableMapOf<Pairing, Long>()
    private val challenges = Channel<Event>(96)
    private val keys = Channel<Event>(64)
    private val setups = Channel<Event>(64)
    private val gestures = Channel<Event>(CONFERENCE_LIMIT * 2)
    private val queued = mutableMapOf<Pair<String, ConferenceDevice>, Int>()
    private var subscription: AutoCloseable? = null
    @Volatile private var active = false

    fun start(activity: ConferenceActivity? = null, onKey: (String, String, JSONObject) -> Unit) {
        synchronized(lock) {
            check(!active && subscription == null && scope.coroutineContext[Job]?.isActive == true)
            active = true
            try { subscription = transport.listen(::receive) }
            catch (error: Throwable) { active = false; throw error }
        }
        // Reactions cannot fill either of the key exchange queues or arrive via the room timeline.
        if (activity == null) gestures.cancel()
        else scope.launch {
            for (event in gestures) {
                try { checked { deliverGesture(event, activity) } }
                finally { dequeued(CONFERENCE_GESTURE, event.sender) }
            }
        }
        if (protection is PrivateConferenceKeys) scope.launch(kotlinx.coroutines.Dispatchers.Default) {
            for (event in setups) {
                try {
                    if (active && permitted()) checked { protection.acceptSetup(event.sender, event.body) }
                } finally { dequeued(PRIVATE_CALL_SETUP, event.sender) }
            }
        }
        repeat(3) {
            scope.launch {
                for (event in challenges) {
                    try { checked { answer(event) } } finally { dequeued(CONFERENCE_CHALLENGE, event.sender) }
                }
            }
            scope.launch {
                for (event in keys) {
                    try { checked { deliver(event, onKey) } } finally { dequeued(CONFERENCE_PROTECTED_KEY, event.sender) }
                }
            }
        }
    }

    private fun receive(type: String, sender: ConferenceDevice, raw: String) {
        if (!active || type !in TYPES || sender == transport.local || !sender.valid()) return
        if (type == PRIVATE_CALL_SETUP && protection !is PrivateConferenceKeys) return
        val limit = if (type == CONFERENCE_PROTECTED_KEY || type == PRIVATE_CALL_SETUP) MAX_PROTECTED_WIRE else MAX_WIRE_CHARS
        if (raw.length > limit || raw.encodeToByteArray().size > limit) return
        val body = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (body.opt("room_id") != roomId) return
        if (type == CONFERENCE_PROTECTED_KEY && (body.length() != 2 || body.optJSONObject("packet") == null)) return
        if (type == CONFERENCE_RESPONSE) {
            // Resolve only an in-flight nonce. No request, media or call state can be created by a reply.
            val pair = runCatching { Pairing.parse(body) }.getOrNull() ?: return
            if (pair.from.id != transport.local || pair.to.id != sender) return
            synchronized(lock) { pending[pair]?.takeIf { it.nonce == body.opt("nonce") }?.result?.complete(true) }
            return
        }
        val channel = when (type) {
            PRIVATE_CALL_SETUP -> setups
            CONFERENCE_CHALLENGE -> challenges
            CONFERENCE_GESTURE -> gestures
            else -> keys
        }
        synchronized(lock) {
            val token = type to sender
            val count = queued[token] ?: 0
            val limit = if (type == CONFERENCE_GESTURE) 2 else 5
            if (active && count < limit && channel.trySend(Event(sender, body)).isSuccess) queued[token] = count + 1
        }
    }

    private fun dequeued(type: String, sender: ConferenceDevice) = synchronized(lock) {
        val token = type to sender
        val count = queued[token] ?: return@synchronized
        if (count <= 1) queued.remove(token) else queued[token] = count - 1
    }

    private suspend fun roster(): Roster? = leaseLock.withLock {
        if (!active || !permitted()) return@withLock null
        val timestamp = now()
        if (fetchedAt?.let { timestamp - it in 0 until 500L } == true) return@withLock cachedRoster
        // Coalesce a rush of participant proofs into one authenticated membership
        // read. Both failures and successes are cached for at most half a second.
        // A short network handoff can lose one read. A fresh read must still
        // fit inside the original two-second window. Do not reuse the old seats.
        cachedRoster = checked {
            val result = readCallRoute(mayRetry = {
                active && permitted() && now() - timestamp in 0L..1_000L
            }) { lease() }
            Roster.parse(result)
        }?.takeIf { it.seats.containsKey(transport.local) && active && permitted() && now() - timestamp in 0..2_000L }
        fetchedAt = timestamp
        cachedRoster
    }

    private fun Roster.audience() = ConferenceAudience(epoch, seats.getValue(transport.local).incarnation,
        seats.values.associate { it.id.user to it.incarnation })

    suspend fun audience(): ConferenceAudience? = roster()?.audience()

    // One authenticated ACTIVE snapshot for both the attendance UI and the local
    // widget. The compatibility widget identifies a member by this exact pair.
    // A row from another membership protocol cannot be projected into it.
    suspend fun widgetRoster(): ConferenceWidgetRoster? = roster()?.let { current ->
        if (current.seats.values.any { it.member != "${it.id.user}:${it.id.device}" }) return@let null
        val snapshot = ConferenceWidgetRoster(roomId, current.audience(), current.seats.keys.toSet())
        if (protection !is PrivateConferenceKeys) return@let snapshot
        val prepared = protection.prepare(snapshot) { peer, wire ->
            active && permitted() && roster() == current &&
                transport.send(PRIVATE_CALL_SETUP, setOf(peer), wire).isEmpty()
        }
        // Directory lookups and the authenticated setup can outlive the lease.
        // A departure or replacement must never project the previous key session.
        prepared.takeIf { active && permitted() && roster() == current }
    }

    private suspend fun answer(event: Event) {
        val body = event.body
        val pair = Pairing.parse(body)
        val nonce = body.opt("nonce") as? String ?: return
        if (nonce.length != 32 || nonce.any { it !in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_" } ||
            pair.to.id != transport.local || pair.from.id != event.sender) return
        val roster = roster() ?: return
        // The responder can post its libsignal acknowledgement just before
        // the initiator decrypts it. Let the challenge retry instead of
        // claiming readiness for an unreadable first frame key.
        if (protection is PrivateConferenceKeys && !protection.ready(event.sender)) return
        if (pair.inRoster(roster) && active && permitted()) transport.send(CONFERENCE_RESPONSE, setOf(event.sender), pair.request(roomId, nonce))
    }

    private suspend fun proof(pair: Pairing): Boolean {
        val (entry, created) = synchronized(lock) {
            if (!active) return false
            val timestamp = now()
            verified.entries.removeAll { timestamp - it.value !in 0 until PROOF_LIFETIME_MS }
            if (verified.containsKey(pair)) return true
            val existing = pending[pair]
            if (existing != null) existing to false else {
                if (pending.size >= 40) return false
                val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also(random::nextBytes))
                val next = Pending(nonce, CompletableDeferred())
                pending[pair] = next
                next to true
            }
        }
        if (!created) return withTimeoutOrNull(attemptMs * 4) { entry.result.await() } == true
        try {
            repeat(3) { attempt ->
                if (!active || !permitted()) return false
                val result = withTimeoutOrNull(attemptMs) {
                    if (checked { transport.send(CONFERENCE_CHALLENGE, setOf(pair.to.id), pair.request(roomId, entry.nonce)).isEmpty() } != true) false
                    else entry.result.await()
                }
                // An Olm session may still be forming. Avoid burning all attempts in one burst.
                if (result == false && attempt < 2) delay(minOf(rosterRetryMs, 250L))
                if (result == true && active) {
                    synchronized(lock) {
                        if (!active) return false
                        if (verified.size >= 80) verified.clear()
                        verified[pair] = now()
                    }
                    return true
                }
            }
            return false
        } finally {
            synchronized(lock) { if (pending[pair] === entry) pending.remove(pair); entry.result.complete(false) }
        }
    }

    private suspend fun pairFor(peer: ConferenceDevice, waitForJoin: Boolean): Pairing? {
        // MatrixRTC may announce membership before the SFU confirms the connection.
        val attempts = if (waitForJoin) 15 else 1
        repeat(attempts) { index ->
            if (!active) return null
            val current = roster()
            val endpoint = current?.seats?.get(peer)
            if (current != null && endpoint != null) {
                val pair = Pairing(current.epoch, current.seats.getValue(transport.local), endpoint)
                return pair.takeIf { proof(it) }
            }
            if (index + 1 < attempts) delay(rosterRetryMs)
        }
        return null
    }

    private fun devices(targets: Set<Pair<String, String>>): Set<ConferenceDevice>? {
        if (targets.size !in 1..MAX_TARGETS) return null
        return targets.map { ConferenceDevice(it.first, it.second) }.toSet()
            .takeIf { peers -> peers.all { it.valid() && it != transport.local } }
    }

    suspend fun authorize(targets: Set<Pair<String, String>>): Boolean {
        val peers = devices(targets) ?: return false
        val pairs = coroutineScope { peers.map { async { pairFor(it, false) } }.awaitAll() }
        val current = roster() ?: return false
        return active && pairs.all { it?.inRoster(current) == true }
    }

    suspend fun sendKeys(targets: Set<Pair<String, String>>, content: JSONObject): Boolean =
        targets.isNotEmpty() && sendKeysWithFailures(targets, content).isEmpty()

    suspend fun sendKeysWithFailures(targets: Set<Pair<String, String>>, content: JSONObject): Set<Pair<String, String>> {
        val peers = devices(targets) ?: return targets
        if (content.has(CONFERENCE_BINDING) || content.toString().encodeToByteArray().size > 4096 || content.opt("room_id") != roomId) return targets
        val initial = roster()
        val (ready, connecting) = peers.partition { initial?.seats?.containsKey(it) == true }
        // Promptly serve admitted peers. Unreachable or still-connecting devices never
        // receive the key and do not hold up those already in the conference.
        val sent = coroutineScope {
            listOf(async { distribute(ready, content, false) }, async { distribute(connecting, content, true) })
                .awaitAll().flatten().toSet()
        }
        return (peers - sent).map { it.user to it.device }.toSet()
    }

    private suspend fun distribute(peers: List<ConferenceDevice>, content: JSONObject, waitForJoin: Boolean): Set<ConferenceDevice> {
        if (peers.isEmpty()) return emptySet()
        val pairs = coroutineScope { peers.map { async { pairFor(it, waitForJoin) } }.awaitAll().filterNotNull() }
        val current = roster() ?: return emptySet()
        val own = current.seats.getValue(transport.local)
        if (!keyFor(content, own)) return emptySet()
        val admitted = pairs.filter { it.inRoster(current) }
        if (admitted.isEmpty() || !active) return emptySet()
        // Never broadcast a common wrapper. Each verified device has its own
        // libsignal session, binding, counter and delivery acknowledgement.
        return coroutineScope {
            admitted.map { pair -> async {
                val peer = pair.to.id
                val body = bound(current, own, listOf(pair), content)
                val sent = checked {
                    protection.send(peer, body) { packet ->
                        if (!active || !permitted() || roster()?.let(pair::inRoster) != true) return@send false
                        val wire = JSONObject().put("room_id", roomId).put("packet", packet)
                        if (wire.toString().encodeToByteArray().size > MAX_PROTECTED_WIRE) return@send false
                        transport.send(CONFERENCE_PROTECTED_KEY, setOf(peer), wire).isEmpty()
                    }
                }
                peer.takeIf { sent == true }
            } }.awaitAll().filterNotNull().toSet()
        }
    }

    suspend fun sendGesture(command: ConferenceCommand): Int {
        val event = command.gesture
        if (!active || !event.valid(System.currentTimeMillis())) return 0
        val initial = roster()?.takeIf { it.audience() == command.audience } ?: return 0
        val peers = initial.seats.keys.filter { it != transport.local }
        if (peers.isEmpty()) return 0
        val pairs = coroutineScope { peers.map { async { pairFor(it, false) } }.awaitAll().filterNotNull() }
        val current = roster() ?: return 0
        if (!active || current.audience() != command.audience || !event.valid(System.currentTimeMillis())) return 0
        val admitted = pairs.filter { it.inRoster(current) }
        if (admitted.isEmpty()) return 0
        if (!permitted()) return 0
        val enclosed = bound(current, current.seats.getValue(transport.local), admitted, event.body(roomId))
        val recipients = admitted.map { it.to.id }.toSet()
        val failed = checked { transport.send(CONFERENCE_GESTURE, recipients, enclosed) } ?: return 0
        return (recipients - failed).size
    }

    private fun bound(current: Roster, own: Seat, admitted: List<Pairing>, content: JSONObject): JSONObject {
        val binding = JSONObject().put("epoch", current.epoch).put("from", own.row())
            .put("to", JSONArray().apply { admitted.forEach { put(it.to.row()) } })
        return JSONObject(content.toString()).put(CONFERENCE_BINDING, binding)
    }

    private fun keyFor(content: JSONObject, seat: Seat): Boolean {
        val member = content.optJSONObject("member") ?: return false
        val key = content.optJSONObject("media_key") ?: return false
        val encoded = key.opt("key") as? String ?: return false
        // Element Call encodes a random 128-bit sender key; validate without
        // logging or retaining the decoded bytes.
        if (encoded.length !in 22..24 || runCatching { Base64.getDecoder().decode(encoded).size }.getOrNull() != 16) return false
        return content.opt("room_id") == roomId && content.opt("member_id") == seat.member &&
            member.opt("claimed_device_id") == seat.id.device && (!member.has("id") || member.opt("id") == seat.member) &&
            key.opt("index") is Int && key.getInt("index") in 0..255 &&
            (!content.has("keys") || content.optJSONObject("keys")?.let {
                it.opt("key") == key.opt("key") && it.opt("index") == key.opt("index")
            } == true)
    }

    private suspend fun deliverGesture(event: Event, activity: ConferenceActivity) {
        val signal = ConferenceGesture.parse(event.body, System.currentTimeMillis()) ?: return
        val pair = authenticate(event, media = false) ?: return
        if (active && permitted()) activity.receive(pair.epoch, pair.from.incarnation, event.sender.user, pair.to.incarnation, signal)
    }

    private suspend fun authenticate(event: Event, media: Boolean): Pairing? {
        val binding = event.body.getJSONObject(CONFERENCE_BINDING)
        val from = Seat.parse(binding.getJSONArray("from"))
        if (from.id != event.sender || media && !keyFor(event.body, from)) return null
        val recipients = binding.getJSONArray("to")
        if (recipients.length() !in 1..MAX_TARGETS || media && recipients.length() != 1) return null
        val rows = (0 until recipients.length()).map { Seat.parse(recipients.getJSONArray(it)) }
        if (rows.map { it.id }.distinct().size != rows.size || rows.any { it.id == from.id }) return null
        val mine = rows.singleOrNull { it.id == transport.local } ?: return null
        val outgoing = Pairing(binding.getString("epoch"), mine, from)
        if (roster()?.let(outgoing::inRoster) != true || !proof(outgoing) ||
            roster()?.let(outgoing::inRoster) != true || !active) return null
        return outgoing
    }

    private suspend fun deliver(event: Event, onKey: (String, String, JSONObject) -> Unit) {
        if (roster()?.seats?.containsKey(event.sender) != true || !active || !permitted()) return
        val body = protection.open(event.sender, event.body.getJSONObject("packet")) ?: return
        authenticate(Event(event.sender, body), media = true) ?: return
        val upstream = JSONObject(body.toString()).apply { remove(CONFERENCE_BINDING) }
        synchronized(lock) { if (active && permitted()) onKey(event.sender.user, event.sender.device, upstream) }
    }

    override fun close() {
        val handle = synchronized(lock) {
            active = false
            pending.values.forEach { it.result.complete(false) }
            pending.clear()
            verified.clear()
            queued.clear()
            subscription.also { subscription = null }
        }
        scope.cancel()
        setups.close()
        (protection as? PrivateConferenceKeys)?.close()
        challenges.close()
        keys.close()
        gestures.cancel()
        handle?.close()
    }
}
