package com.vellivex.messenger

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.cert.X509Certificate
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

internal data class NearbyDevice(val name: String, val address: String)

@SuppressLint("MissingPermission") // The UI requests the version-specific permission before Start.
internal class MessengerNearbyDirect(private val app: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager = app.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private var registered = false
    private var identity: NearbyIdentity? = null
    private var session = 0
    private var connectionRequest = 0
    private var link = 0
    private var route: Pair<String, Boolean>? = null
    private var task: Job? = null
    private val sockets = mutableSetOf<Closeable>()
    private val chat = NearbyConversation()
    private val relay = NearbyRelayWire()
    private var negotiated = false
    private var outbound: Channel<NearbyFrame>? = null

    var started by mutableStateOf(false); private set
    var status by mutableStateOf("Nearby is off in Messenger."); private set
    var devices by mutableStateOf(emptyList<NearbyDevice>()); private set
    var mine by mutableStateOf(""); private set
    var peer by mutableStateOf<String?>(null); private set
    var verified by mutableStateOf(false); private set
    var connected by mutableStateOf(false); private set
    var messages by mutableStateOf(emptyList<NearbyMessage>()); private set
    private var relayEnabledState by mutableStateOf(false)
    val relayEnabled get() = relayEnabledState
    var relayCapable by mutableStateOf(false); private set
    var relayReady by mutableStateOf(false); private set
    var relaySending by mutableStateOf(false); private set
    var relayOffer by mutableStateOf<NearbyRelayOffer?>(null); private set
    var relayReceipt by mutableStateOf<NearbyRelayReceipt?>(null); private set

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!started) return
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> peers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> connection()
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION ->
                    if (intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                        stop(); status = "Wi-Fi Direct is off in Android."
                    }
            }
        }
    }

    fun start() {
        if (started) return
        if (manager == null) { status = "Wi-Fi Direct is unavailable on this phone."; return }
        started = true
        val current = ++session
        status = "Preparing a private session…"
        scope.launch {
            try {
                // Ownership is handed back even when the screen closes while Android generates the key.
                val prepared = withContext(NonCancellable + Dispatchers.IO) { NearbyIdentity.create() }
                if (!started || current != session) { prepared.close(); return@launch }
                identity = prepared
                mine = prepared.fingerprint
                channel = manager.initialize(app, Looper.getMainLooper()) {
                    if (current == session) { stop(); status = "Android closed Wi-Fi Direct. Start again." }
                } ?: throw IOException("Wi-Fi Direct unavailable")
                val filter = IntentFilter().apply {
                    addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                    addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                    addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                }
                ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
                registered = true
                scan()
            } catch (error: Exception) {
                if (current == session) { stop(); status = "Could not start nearby. Check Wi-Fi and the nearby permission." }
            }
        }
    }

    private fun action(ok: String, failure: String): WifiP2pManager.ActionListener {
        val current = session
        return object : WifiP2pManager.ActionListener {
            override fun onSuccess() { if (started && current == session && route == null) status = ok }
            override fun onFailure(reason: Int) { if (started && current == session && route == null) status = failure }
        }
    }

    fun scan() {
        val ch = channel ?: return
        runCatching {
            manager?.discoverPeers(ch, action("Searching for nearby phones. Open Nearby text on both phones.",
                "Discovery unavailable. Check Wi-Fi and Android location settings, then search again."))
            peers(); connection()
        }.onFailure { status = "Nearby permissions or Wi-Fi are unavailable." }
    }

    private fun peers() {
        val ch = channel ?: return
        runCatching { manager?.requestPeers(ch) { found ->
            if (ch === channel) devices = found.deviceList.take(32).map { NearbyDevice(it.deviceName.orEmpty(), it.deviceAddress) }
        } }
    }

    fun connect(device: NearbyDevice) {
        val ch = channel ?: return
        if (devices.none { it.address == device.address }) return
        runCatching {
            val config = WifiP2pConfig().apply { deviceAddress = device.address }
            manager?.connect(ch, config, action("Waiting for Android to connect the phones…", "Android could not connect. Search again."))
        }.onFailure { status = "Android could not connect this phone." }
    }

    private fun connection() {
        val ch = channel ?: return
        val request = ++connectionRequest
        runCatching { manager?.requestConnectionInfo(ch) { info ->
            if (channel !== ch || request != connectionRequest) return@requestConnectionInfo
            val owner = info.groupOwnerAddress
            if (!info.groupFormed || owner == null) {
                if (route != null) lost("Out of range or disconnected. Open Nearby text on both phones and search again.")
                return@requestConnectionInfo
            }
            val directRoute = owner.hostAddress.orEmpty() to info.isGroupOwner
            if (directRoute == route) return@requestConnectionInfo
            manager?.requestGroupInfo(ch) { group ->
                if (channel !== ch || request != connectionRequest || directRoute == route || group == null) return@requestGroupInfo
                val iface = group.`interface` ?: return@requestGroupInfo
                val local = runCatching { NetworkInterface.getByName(iface)?.inetAddresses?.toList()?.firstOrNull {
                    !it.isLoopbackAddress && !it.isAnyLocalAddress && it.address.size == owner.address.size &&
                        (!info.isGroupOwner || it == owner)
                } }.getOrNull()
                if (local == null || owner.isLoopbackAddress || owner.isAnyLocalAddress) {
                    status = "Waiting for the Wi-Fi Direct interface. Search again."; return@requestGroupInfo
                }
                open(directRoute, local, owner, info.isGroupOwner)
            }
        } }
    }

    private fun open(target: Pair<String, Boolean>, local: InetAddress, owner: InetAddress, server: Boolean) {
        val id = identity ?: return
        lost("Connecting securely…")
        route = target
        val current = link
        task = scope.launch(Dispatchers.IO) {
            val writes = Channel<NearbyFrame>(256)
            try {
                val socket = if (server) {
                    val listener = id.context.serverSocketFactory.createServerSocket() as SSLServerSocket
                    track(current, listener)
                    listener.reuseAddress = true
                    listener.bind(InetSocketAddress(local, PORT), 1)
                    val inbound = listener.accept() as SSLSocket
                    track(current, inbound)
                    listener.close()
                    inbound
                } else dial(current, id, local, owner)
                val supportsRelay = secureNearbySocket(socket, server)
                val cert = socket.session.peerCertificates.single() as X509Certificate
                val fingerprint = nearbyFingerprint(cert)
                val input = DataInputStream(socket.inputStream)
                val output = DataOutputStream(socket.outputStream)
                withContext(Dispatchers.Main.immediate) {
                    check(current == link && started && fingerprint != mine)
                    val first = chat.connected(fingerprint)
                    outbound = writes
                    negotiated = supportsRelay
                    emit(first); refresh()
                }
                coroutineScope {
                    launch { try { for (frame in writes) writeNearbyFrame(output, frame, supportsRelay) } finally { socket.close() } }
                    try {
                        while (isActive) {
                            val frame = readNearbyFrame(input, supportsRelay)
                            withContext(Dispatchers.Main.immediate) {
                                check(current == link && started)
                                val response = if (frame is NearbyFrame.Relay) relay.receive(frame) else chat.receive(frame)
                                emit(response); refresh()
                            }
                        }
                    } finally { writes.close() }
                }
            } catch (_: Exception) {
                // Credentials, device addresses, fingerprints and messages stay out of logs.
            } finally {
                writes.close()
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (current == link) lost("Disconnected. Messages without a receipt stay queued here. Search again to reconnect.")
                }
            }
        }
    }

    private suspend fun dial(current: Int, id: NearbyIdentity, local: InetAddress, owner: InetAddress): SSLSocket {
        repeat(5) { attempt ->
            val socket = id.context.socketFactory.createSocket() as SSLSocket
            track(current, socket)
            try {
                socket.bind(InetSocketAddress(local, 0))
                socket.connect(InetSocketAddress(owner, PORT), 3000)
                return socket
            } catch (e: IOException) {
                socket.close()
                if (attempt == 4) throw e
                delay(700)
            }
        }
        throw IOException("Wi-Fi Direct unavailable")
    }

    @Synchronized private fun track(current: Int, socket: Closeable) {
        if (current != link) { socket.close(); throw IOException("Connection closed") }
        sockets.add(socket)
    }

    @Synchronized private fun lost(reason: String) {
        link++
        route = null
        outbound?.cancel(); outbound = null
        task?.cancel(); task = null
        sockets.forEach { runCatching { it.close() } }; sockets.clear()
        negotiated = false; relay.disconnected()
        chat.disconnected(); refresh(); status = reason
    }

    private fun emit(frames: List<NearbyFrame>) {
        for (frame in frames) check(outbound?.trySend(frame)?.isSuccess == true)
    }

    fun approve(displayed: String) {
        if (peer != displayed) return
        runCatching { emit(chat.approve(displayed)); refresh() }.onFailure { lost("Connection changed. Verify again.") }
    }

    fun send(text: String): Boolean {
        val frames = runCatching { chat.queue(text) }.getOrElse {
            status = "Use a shorter message or start a new session when this one is full."; return false
        }
        runCatching { emit(frames) }.onFailure { lost("Disconnected. Your text is queued here.") }
        refresh()
        return true
    }

    fun setRelayEnabled(enabled: Boolean) {
        if (!started) return
        runCatching { emit(relay.enable(enabled)); refresh() }.onFailure { lost("Nearby connection changed.") }
    }

    fun offerRelay(envelope: String): java.util.UUID? {
        val offer = relay.send(envelope) ?: return null
        return runCatching { emit(listOf(offer)); refresh(); offer.token }.getOrElse {
            lost("Disconnected before the next phone confirmed saving a copy."); null
        }
    }

    fun isCurrentRelayOffer(offer: NearbyRelayOffer) = relay.current(offer)

    fun answerRelay(offer: NearbyRelayOffer, accepted: Boolean): Boolean {
        val reply = relay.answer(offer, accepted) ?: return false
        return runCatching { emit(listOf(reply)); refresh(); true }.getOrElse {
            lost("Disconnected before the next-hop receipt was sent."); false
        }
    }

    private fun refresh() {
        emit(relay.verified(chat.peer.takeIf { chat.ready }, negotiated))
        relayEnabledState = relay.enabled
        relayCapable = relay.capable
        relayReady = relay.ready
        relaySending = relay.sending != null
        relayOffer = relay.offer
        relayReceipt = relay.receipt
        peer = chat.peer
        verified = chat.pinned != null
        connected = chat.ready
        messages = chat.messages()
        if (chat.peer != null) status = when {
            chat.ready -> "Both phones verified. Nearby text is connected."
            chat.pinned != null -> "Waiting for the other person to confirm the fingerprints."
            else -> "Compare both fingerprints in person before exchanging text."
        }
    }

    fun stop() {
        session++; connectionRequest++; started = false
        lost("Nearby is off in Messenger.")
        if (registered) { runCatching { app.unregisterReceiver(receiver) }; registered = false }
        channel?.let { ch ->
            runCatching { manager?.stopPeerDiscovery(ch, null) }
            runCatching { manager?.cancelConnect(ch, null) }
            if (Build.VERSION.SDK_INT >= 27) runCatching { ch.close() }
        }
        channel = null; devices = emptyList()
        identity?.close(); identity = null; mine = ""
        chat.clear(); relay.clear(); refresh()
    }

    fun dispose() { stop() }

    companion object { private const val PORT = 42583 }
}
