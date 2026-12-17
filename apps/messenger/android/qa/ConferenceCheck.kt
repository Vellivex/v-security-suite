package com.vellivex.messenger

import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Test only. All payloads and transport identities are generated afresh for this process. */
private const val room = "!group:example.test"
private val devices = (0..20).map { ConferenceDevice("@synthetic$it:example.test", "D$it") }
private fun target(id: Int) = devices[id].let { it.user to it.device }
private fun member(id: Int) = "member-$id"
private fun media(id: Int, round: Int, key: String): JSONObject {
    val data = JSONObject().put("key", key).put("index", round)
    return JSONObject().put("room_id", room).put("member_id", member(id))
        .put("member", JSONObject().put("id", member(id)).put("claimed_device_id", devices[id].device))
        .put("media_key", data).put("keys", data)
}

private class Check(val scope: CoroutineScope, python:String, private val replacement: Int) : AutoCloseable {
    private val process = ProcessBuilder(python,"-B","pair_service.py").redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val reader = process.inputStream.bufferedReader()
    private val writer = process.outputStream.bufferedWriter()
    private val random = SecureRandom()
    private val listen = mutableMapOf<Int, (String,ConferenceDevice,String)->Unit>()
    private val departing = if (replacement == 20) 19 else 20
    private var seats = devices.indices.toSet() - replacement
    private val inbox = mutableMapOf<Triple<Int, Int, Int>, String>()
    private var generation=1
    private var active=true
    private val sent = mutableSetOf<Triple<Int,Int,Int>>()
    private val received = mutableSetOf<Triple<Int,Int,Int>>()
    private val secrets = mutableMapOf<Pair<Int,Int>,String>()
    private val errors=mutableListOf<String>()
    private var envelopes=0
    private val clients = devices.indices.map { index ->
        val bus = object : ConferenceProofTransport {
            override val local = devices[index]
            override fun listen(receive:(String,ConferenceDevice,String)->Unit): AutoCloseable {
                listen[index] = receive
                return AutoCloseable { listen.remove(index) }
            }
            override suspend fun send(type:String,recipients:Set<ConferenceDevice>, content:JSONObject):Set<ConferenceDevice> {
                for(recipient in recipients) {
                    val to = devices.indexOf(recipient)
                    if(to !in seats || index !in seats || index == to || !active) errors.add("out-of-roster send")
                    val raw=JSONArray().put(index).put(to).put(type).put(content.toString()).toString()
                    writer.write(raw);writer.newLine();writer.flush()
                    val result=JSONArray(reader.readLine() ?: error("transport closed"))
                    val from=result.getInt(0)
                    check(from==index && result.getInt(1)==to && result.getString(2)==type)
                    val decoded=result.getString(3)
                    check(decoded==content.toString())
                    envelopes++
                    if(type==CONFERENCE_MEDIA_KEY) {
                        val message=Triple(content.getJSONObject("media_key").getInt("index"), index, to)
                        if(!sent.add(message))errors.add("duplicate send")
                    }
                    listen.getValue(to)(type, devices[from], decoded)
                }
                return emptySet()
            }
        }
        MessengerConferenceProof(bus,room, {
            check(active)
            JSONObject().put("epoch","generation-$generation").put("devices",JSONArray().also { list ->
                seats.forEach { i->list.put(JSONArray().put(devices[i].user).put(devices[i].device)
                    .put("seat-$generation-$i").put(member(i))) }
            })
        },scope).also { check ->
            check.start { user,device,json ->
                val from=devices.indexOf(ConferenceDevice(user,device))
                val key=json.getJSONObject("media_key")
                val n=key.getInt("index")
                if(json.has(CONFERENCE_BINDING) || json.getString("room_id")!=room ||
                    secrets[n to from]!=key.getString("key") || from !in seats || index !in seats ||
                    !received.add(Triple(n,from,index))) errors.add("invalid delivery")
                else inbox[Triple(n, from, index)] = key.getString("key")
            }
        }
    }
    private fun fresh():String=Base64.getEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes))
    private suspend fun round(n:Int)=coroutineScope {
        val expected=seats.flatMap { source -> (seats-source).map { Triple(n,source,it) } }.toSet()
        check(expected.size==380)
        for(i in seats) secrets[n to i]=fresh()
        check(secrets.values.toSet().size==secrets.size)
        val results=seats.map { source->async {
            val targets=(seats-source).map(::target).toSet()
            clients[source].sendKeys(targets,media(source,n,secrets.getValue(n to source)))
        }}.awaitAll()
        check(results.all { it }) { "incomplete sends" }
        withTimeout(12000) { while(!received.containsAll(expected)) delay(5) }
        check(received.filter { it.first==n }.toSet()==expected && sent.filter { it.first==n }.toSet()==expected)
        check(errors.isEmpty())
        System.err.println("PASS round $n. All 20 senders reached the other 19 with a new sender key. 380 distinct deliveries.")
    }
    suspend fun exercise() {
        check(reader.readLine()=="ready")
        round(1)
        check(!clients[0].authorize((1..20).map(::target).toSet()))
        check(!clients[0].authorize(setOf(target(replacement))))
        check(!clients[replacement].authorize(setOf(target(0))))
        round(2)
        generation++
        seats=(seats-departing)+replacement
        delay(600)
        check(!clients[departing].authorize(setOf(target(0))))
        check(!clients[0].authorize(setOf(target(departing))))
        round(3)
        val last=sent.toSet()
        active=false
        delay(600)
        check(!clients[0].sendKeys(setOf(target(1)),media(0,4,fresh())))
        repeat(40) { yield() }
        check(sent==last && received==last && sent.size==1140 && errors.isEmpty())
        System.err.println("PASS spectator excluded, seat replaced, former member excluded, unavailable roster stopped release.")
        System.err.println("PASS 1140 verified sender-key deliveries through local Olm sessions. $envelopes encrypted test envelopes.")
        // Use the local key only for the sender's own track. Every other entry comes
        // from the recipient callback after the release code validated the binding.
        val rings = JSONObject()
        for (to in seats) {
            val ring = JSONObject()
            for (from in seats) {
                val key = if (from == to) secrets.getValue(3 to from) else inbox.getValue(Triple(3, from, to))
                ring.put(member(from), key)
            }
            check(ring.length() == 20 && !ring.has(member(departing)))
            rings.put(member(to), ring)
        }
        check(inbox.size == 1140 && !rings.has(member(departing)))
        // This is a pipe into the disposable test driver. Never emit it in a report.
        check(System.console() == null && System.getenv("VELLIVEX_MEDIA_PIPE") == "synthetic")
        System.out.write(rings.toString().encodeToByteArray())
        System.out.flush()
    }
    override fun close(){
        clients.forEach {it.close()}
        writer.close();reader.close()
        process.destroy()
    }
}

fun main(args:Array<String>)=runBlocking {
    val replacement = args[1].toInt()
    require(replacement == 19 || replacement == 20)
    Check(this, args[0], replacement).use { fixture -> withTimeout(75000) { fixture.exercise() } }
}
