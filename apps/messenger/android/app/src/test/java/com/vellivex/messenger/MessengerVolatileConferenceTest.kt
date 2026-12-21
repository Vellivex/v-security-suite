package com.vellivex.messenger

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.matrix.rustcomponents.sdk.WidgetCapabilities
import org.matrix.rustcomponents.sdk.WidgetEventFilter

class MessengerVolatileConferenceTest {
    private val room = "!group:fixture.test"
    private val widget = "widget"
    private val sfu = "wss://conference.fixture.test"
    private val me = ConferenceDevice("@a:fixture.test", "A")
    private val peer = ConferenceDevice("@b:fixture.test", "B")
    private var time = 1_000_000L
    private val adapter = MessengerVolatileConference(widget, room, me, sfu, { time }, { time })
    private fun key(id: ConferenceDevice) = "_${id.user}_${id.device}_m.call"
    private fun member(id: ConferenceDevice) = "${id.user}:${id.device}"
    private fun request(action: String, data: JSONObject) = JSONObject().put("api", "fromWidget")
        .put("action", action).put("data", data).put("widgetId", widget).put("requestId", "123")

    // Element Call 0.28.2, compatibility mode: WidgetApi.sendStateEvent and MembershipManager.makeMyMembership.
    private fun join(id: ConferenceDevice = me) = JSONObject().put("device_id", id.device).put("membershipID", member(id))
        .put("application", "m.call").put("call_id", "").put("scope", "m.room").put("m.call.intent", "audio")
        .put("expires", 14_400_000).put("focus_active", JSONObject().put("type", "livekit").put("focus_selection", "multi_sfu"))
        .put("foci_preferred", JSONArray().put(JSONObject().put("type", "livekit").put("url", sfu)))

    private fun send(content: JSONObject = join()) = JSONObject().put("type", CONFERENCE_MEMBER_EVENT)
        .put("room_id", room).put("state_key", key(me)).put("content", content)

    private fun reply(data: JSONObject = send(), action: String = "send_event", issued: Boolean = true,
        leaving: Boolean = false): List<JSONObject> {
        assertFalse("This action must not reach the native Matrix driver", adapter.mayForward(action, data))
        return adapter.reply(request(action, data), issued, leaving)
    }

    private fun denied(messages: List<JSONObject>) {
        assertTrue(messages.single().getJSONObject("response").has("error"))
    }

    private fun state(update: JSONObject?): JSONArray {
        val frame = checkNotNull(update)
        assertEquals("toWidget", frame.getString("api"))
        assertEquals("update_state", frame.getString("action"))
        assertEquals(widget, frame.getString("widgetId"))
        assertTrue(frame.getString("requestId").startsWith("vx-members-"))
        return frame.getJSONObject("data").getJSONArray("state")
    }

    private fun read() = reply(JSONObject().put("type", CONFERENCE_MEMBER_EVENT)
        .put("room_ids", JSONArray().put(room)).put("state_key", true), "org.matrix.msc2876.read_events")
        .single().getJSONObject("response").getJSONArray("events")

    private fun roster(ids: List<ConferenceDevice> = listOf(me, peer), suffix: String = ""): ConferenceWidgetRoster {
        val seats = ids.associate { it.user to "PA-" + it.device + if (it == me) "" else suffix }
        return ConferenceWidgetRoster(room, ConferenceAudience("RM-1", "PA-A", seats), ids.toSet())
    }

    @Test fun driverGrantsOnlyRoomMetadataReadsAndRtcDiscoveryAndToken() {
        val members = WidgetEventFilter.StateWithType("m.room.member")
        val name = WidgetEventFilter.StateWithTypeAndStateKey("m.room.name", "")
        val filters = listOf(members, name, WidgetEventFilter.StateWithType(CONFERENCE_MEMBER_EVENT),
            WidgetEventFilter.StateWithTypeAndStateKey(CONFERENCE_MEMBER_EVENT, key(me)),
            WidgetEventFilter.ToDevice(CONFERENCE_MEDIA_KEY), WidgetEventFilter.MessageLikeWithType("org.matrix.msc4075.rtc.notification"))
        val all = WidgetCapabilities(filters, filters, true, true, true, true, true, true, true)
        val allowed = conferenceCapabilities(all, all, volatileMembership = true)
        assertEquals(listOf(members, name), allowed.read)
        assertTrue(allowed.send.isEmpty())
        assertTrue(allowed.rtcTransports && allowed.rtcLivekitGetToken)
        assertFalse(allowed.downloadFiles || allowed.updateDelayedEvent || allowed.sendDelayedEvent || allowed.rtcLivekitDelegateDelayedLeave)
        val restricted = conferenceCapabilities(all, all.copy(read = listOf(name), rtcLivekitGetToken = false), true)
        assertEquals(listOf(name), restricted.read)
        assertFalse(restricted.rtcLivekitGetToken)
        assertTrue(adapter.mayForward("org.matrix.msc4533.rtc_livekit_get_token", JSONObject().put("member_id", member(me))))
        denied(JSONObject().put("member_id", member(peer)).let { reply(it, "org.matrix.msc4533.rtc_livekit_get_token") })
        val token = request("org.matrix.msc4533.rtc_livekit_get_token", JSONObject())
        for (bad in listOf("", " ", true, JSONObject())) {
            assertFalse(conferenceAdmitted(token.put("response", JSONObject().put("jwt", bad)), widget))
        }
    }

    @Test fun noTimelineStickyQueuedNoticeOrForeignActionCanReachMatrix() {
        for (type in listOf("m.room.message", "m.room.encrypted", "m.reaction", "m.rtc.member",
            "org.matrix.msc4143.rtc.member", "org.matrix.msc4143.rtc.slot", "org.matrix.msc4075.call.notify",
            "org.matrix.msc4075.rtc.notification", CONFERENCE_MEDIA_KEY, CONFERENCE_GESTURE)) {
            denied(reply(send().put("type", type)))
        }
        denied(reply(send().put("sticky_duration_ms", 5_000)))
        denied(reply(send().put("parent_delay_id", "other")))
        denied(reply(send(), "org.matrix.msc4533.rtc_livekit_delegate_delayed_leave"))
        denied(reply(send(), "unknown.send_event"))
        denied(reply(send(), "get_openid"))
        denied(reply(send(), "org.matrix.msc2876.read_events"))
        assertEquals(0, read().length())
    }

    @Test fun nativeStateCannotReintroduceOldMembershipEvenAtInitialSync() {
        val old = send(join(peer))
        val allowed = send().put("type", "m.room.name")
        val foreign = send().put("type", "m.room.member").put("room_id", "!foreign:fixture.test")
        val state = JSONArray().put(old).put(allowed).put(foreign)
        val update = JSONObject().put("action", "update_state").put("data", JSONObject().put("state", state))
        adapter.filterDriver(update)
        assertEquals(1, update.getJSONObject("data").getJSONArray("state").length())
        assertFalse(update.toString().contains(CONFERENCE_MEMBER_EVENT))
        val result = JSONObject().put("action", "org.matrix.msc2876.read_events")
            .put("response", JSONObject().put("events", JSONArray().put(old)))
        adapter.filterDriver(result)
        assertEquals(0, result.getJSONObject("response").getJSONArray("events").length())
    }

    @Test fun localEchoCannotForgeALeaseAndIsBoundToTheExactRoomDeviceAndTransport() {
        denied(reply(issued = false))
        denied(reply(leaving = true))
        denied(reply(send().put("state_key", key(peer))))
        denied(reply(send().put("room_id", "!foreign:fixture.test")))
        denied(reply(send(join(peer))))
        denied(reply(send(join().put("membershipID", member(peer)))))
        denied(reply(send(join().put("call_id", "foreign"))))
        denied(reply(send(join().put("expires", "0"))))
        val redirect = join()
        redirect.getJSONArray("foci_preferred").getJSONObject(0).put("url", "wss://foreign.fixture.test")
        denied(reply(send(redirect)))
        assertNull(adapter.refresh(roster()))
        val frames = reply(send(join().put("unrecognised", "discard")))
        assertEquals(2, frames.size)
        val state = state(frames.last()).getJSONObject(0)
        assertEquals(frames.first().getJSONObject("response").getString("event_id"), state.getString("event_id"))
        assertEquals(me.user, state.getString("sender"))
        assertFalse(state.getJSONObject("content").has("unrecognised"))
        assertEquals(1, read().length())
        assertNull(adapter.refresh(null))
        assertEquals(1, read().length())
        denied(adapter.reply(request("send_event", send()).put("widgetId", "other"), true, false))
    }

    @Test fun twentySeatsAppearOnlyWhenAdmittedAndAreWithdrawnOnLeaseLoss() {
        val ids = listOf(me) + (1..19).map { ConferenceDevice("@u$it:fixture.test", "D$it") }
        val snapshot = roster(ids)
        reply()
        val update = state(adapter.refresh(snapshot))
        assertEquals(19, update.length())
        assertEquals(20, read().length())
        assertNull(adapter.refresh(snapshot))
        val first = update.getJSONObject(0).getJSONObject("content")
        assertEquals(member(ids[1]), first.getString("membershipID"))
        assertEquals(sfu, first.getJSONArray("foci_preferred").getJSONObject(0).getString("url"))
        assertFalse(update.toString().contains("PA-"))
        time += 16_000
        val renewal = state(adapter.refresh(snapshot)).getJSONObject(0).getJSONObject("content")
        assertEquals(first.getLong("created_ts"), renewal.getLong("created_ts"))
        assertTrue(renewal.getLong("expires") > first.getLong("expires"))
        val empty = state(adapter.refresh(null))
        assertEquals(19, empty.length())
        for (i in 0 until empty.length()) assertEquals(0, empty.getJSONObject(i).getJSONObject("content").length())
        assertEquals(1, read().length())
        assertThrows(IllegalStateException::class.java) { adapter.refresh(roster(ids + peer)) }
        assertThrows(IllegalStateException::class.java) { adapter.refresh(roster(listOf(peer))) }
        assertThrows(IllegalStateException::class.java) { adapter.refresh(snapshot.copy(room = "!other:fixture.test")) }
        assertThrows(IllegalStateException::class.java) { adapter.refresh(snapshot.copy(audience = snapshot.audience.copy(epoch = "RM-2"))) }
    }

    @Test fun replacementAnnouncesDepartureBeforeRejoinAndLocalLeaveIsFinal() {
        reply()
        val previous = state(adapter.refresh(roster())).getJSONObject(0)
        time += 2_000
        val replacement = roster(suffix = "-2")
        val departure = state(adapter.refresh(replacement)).getJSONObject(0)
        assertEquals(previous.getString("state_key"), departure.getString("state_key"))
        assertEquals(0, departure.getJSONObject("content").length())
        assertEquals(1, read().length())
        val next = state(adapter.refresh(replacement)).getJSONObject(0)
        assertNotEquals(previous.getString("event_id"), next.getString("event_id"))
        assertEquals(2, state(reply(send(JSONObject()), leaving = true).last()).length())
        assertTrue(adapter.left)
        assertEquals(0, read().length())
        assertNull(adapter.refresh(roster()))
        denied(reply())
    }

    private fun schedule() = reply(send(JSONObject()).put("delay", 18_000)).single()
        .getJSONObject("response").getString("delay_id")
    private fun delayed(id: String, command: String) = reply(JSONObject().put("delay_id", id).put("action", command),
        "org.matrix.msc4157.update_delayed_event")

    @Test fun localDelayedLeaveIsBoundToOneCallAndCannotBeReplayed() {
        denied(reply(send().put("delay", 18_000)))
        val first = schedule()
        denied(delayed("foreign", "send"))
        assertFalse(delayed(first, "cancel").single().getJSONObject("response").has("error"))
        val id = schedule()
        assertNotEquals(first, id)
        denied(delayed(first, "send"))
        reply()
        time += 15_000
        assertFalse(delayed(id, "restart").single().getJSONObject("response").has("error"))
        time += 15_000
        adapter.checkAlive()
        val leave = state(delayed(id, "send").last())
        assertEquals(0, leave.getJSONObject(0).getJSONObject("content").length())
        denied(delayed(id, "restart"))
        assertTrue(adapter.left)
    }

    @Test fun delayedTimeoutFailsClosedAndDisposalForgetsState() {
        val id = schedule()
        reply()
        adapter.refresh(roster())
        time += 18_000
        assertThrows(IllegalStateException::class.java) { adapter.checkAlive() }
        assertThrows(IllegalStateException::class.java) { delayed(id, "restart") }
        adapter.close()
        assertEquals(0, read().length())
    }

    @Test fun widgetReceivesOnlyTheProofChannelsAuthenticatedCurrentRoster() = runBlocking {
        val transport = object : ConferenceProofTransport {
            override val local = me
            override fun listen(receive: (String, ConferenceDevice, String) -> Unit) = AutoCloseable {}
            override suspend fun send(type: String, recipients: Set<ConferenceDevice>, content: JSONObject): Set<ConferenceDevice> =
                error("Projecting the active roster must not send anything")
        }
        var permitted = false
        fun row(id: ConferenceDevice) = JSONArray().put(id.user).put(id.device).put("PA-" + id.device).put(member(id))
        val rows = JSONArray().put(row(me)).put(row(peer))
        MessengerConferenceProof(transport, room, {
            JSONObject().put("epoch", "RM-1").put("devices", rows)
        }, this, now = { time }, permitted = { permitted }).use { proof ->
            proof.start { _, _, _ -> fail("No keys requested") }
            assertNull(proof.widgetRoster())
            permitted = true
            assertEquals(roster(), proof.widgetRoster())
            rows.getJSONArray(1).put(3, member(me))
            time += 600
            assertNull(proof.widgetRoster())
            rows.remove(0)
            time += 600
            assertNull(proof.widgetRoster())
        }
    }
}
