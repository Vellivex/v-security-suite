package com.vellivex.messenger

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

class MessengerGroupAdminHttpTest {
    @Test fun roomScopedWritesRequireAnUnchangedPowerEventAndCurrentMembership() {
        val owner = "@creator:example.test"
        val member = "@ordinary:example.test"
        val room = "!group:example.test"
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5_000 }
        val base = "http://127.0.0.1:${server.localPort}"
        val session = Session("fictional", null, owner, "test", base, null, SlidingSyncVersion.NATIVE)
        val members = listOf(owner, member).map { MessengerGroupMember(it, MessengerMembership.Joined, true) }
        val power = JSONObject().put("state_default", 100).put("invite", 100)
        val details = GroupDetails(room, owner, GroupPermissions(power, setOf(owner)), "revision", "", members)
        val path = "/_matrix/client/v3/rooms/%21group%3Aexample.test/"
        val writes = CopyOnWriteArrayList<Pair<String, String>>()
        val changed = AtomicBoolean(false)
        val left = AtomicBoolean(false)
        val fixture = FutureTask<Unit> {
            var requests = 0
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: SocketException) {
                    if (server.isClosed) break else throw e
                }
                socket.use {
                    check(++requests <= 12)
                    it.soTimeout = 2_000
                    val request = readRequest(it)
                    val route = request.route
                    var status = 200
                    val payload = when {
                        request.authorization != "Bearer fictional" -> { status = 401; "{}" }
                        !route.startsWith(path) -> { status = 404; "{}" }
                        request.method in setOf("POST", "PUT") -> {
                            writes.add(route to request.body)
                            "{}"
                        }
                        route == path + "state/m.room.power_levels" -> if (changed.get()) "{}" else power.toString()
                        route == path + "state/m.room.member/%40ordinary%3Aexample.test" ->
                            JSONObject().put("membership", if (left.get()) "leave" else "join").toString()
                        else -> { status = 404; "{}" }
                    }.encodeToByteArray()
                    val headers = "HTTP/1.1 $status Response\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                    it.getOutputStream().apply {
                        write(headers.encodeToByteArray())
                        write(payload)
                        flush()
                    }
                }
            }
            assertEquals("Expected membership and permission checks before writes", 9, requests)
        }
        Thread(fixture, "loopback-group-admin").apply { isDaemon = true; start() }
        try {
            val http = GroupAdminHttp(base, session, room)
            for (edit in listOf(GroupEdit.Title, GroupEdit.Description)) {
                assertTrue(runCatching { http.apply(details, GroupChange(edit, text = "private"), power) }.isFailure)
            }
            assertTrue("There is no HTTP fallback for a private profile", writes.isEmpty())
            http.apply(details, GroupChange(GroupEdit.Promote, member), power)
            assertEquals(path + "state/m.room.power_levels", writes.first().first)
            assertEquals(50, JSONObject(writes.first().second).getJSONObject("users").getInt(member))
            http.apply(details, GroupChange(GroupEdit.Remove, member), power)
            assertEquals(path + "kick", writes.last().first)
            assertEquals(member, JSONObject(writes.last().second).getString("user_id"))
            left.set(true)
            assertTrue(runCatching { http.apply(details, GroupChange(GroupEdit.Promote, member), power) }.isFailure)
            changed.set(true)
            assertTrue(runCatching { http.apply(details, GroupChange(GroupEdit.AdminPosting), power) }.isFailure)
            assertEquals(2, writes.size)
        } finally {
            server.close()
            fixture.get(3, TimeUnit.SECONDS)
        }
    }

    private data class Request(val method: String, val route: String, val authorization: String?, val body: String)

    // The production client sends fixed-length JSON. Keep the HTTP header and body separately bounded.
    private fun readRequest(socket: Socket): Request {
        val input = DataInputStream(socket.getInputStream().buffered())
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            check(header.length < 8_192)
            header.append(input.readUnsignedByte().toChar())
        }
        val lines = header.toString().trimEnd().split("\r\n")
        val (method, route) = lines.first().split(' ')
        val fields = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        assertTrue("Use a generic user agent on each read and write",
            lines.count { it.startsWith("User-Agent:", ignoreCase = true) } == 1 &&
                fields["user-agent"] == "Vellivex-Android")
        val length = fields["content-length"]?.toInt() ?: 0
        check(length in 0..16_384)
        val body = ByteArray(length)
        input.readFully(body)
        return Request(method, route, fields["authorization"], body.decodeToString())
    }
}
