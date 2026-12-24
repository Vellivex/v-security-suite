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
    @Test fun consentPinsEveryIdentityAndJoinEvenWhenTheGroupExceedsTheCallLimit() {
        val token = Any()
        val people = (0 until GROUP_MAX_MEMBERS).map { i ->
            MessengerGroupMember("@member$i:fixture.test", MessengerMembership.Joined, true, "\$join$i")
        }
        val owner = people.first().userId
        val group = MessengerRoom(room, "Fixture", null, MessengerMembership.Joined, true, true,
            isGroup = true, members = people, canReadHistory = true)
        val state = MessengerState(userId = owner, connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready,
            rooms = listOf(group), selectedRoomId = room)
        val revisions = people.associate { it.userId to requireNotNull(it.membershipEvent) }
        val review = checkNotNull(ConferenceReview.capture(token, owner, group, revisions))
        assertEquals(100, review.joined)
        assertEquals(0, review.invited)
        assertEquals(20, CONFERENCE_LIMIT)
        assertFalse(review.toString().contains(owner))
        assertTrue(review.current(token, state))
        assertFalse(review.current(Any(), state))
        assertFalse(review.current(token, state.copy(userId = people.last().userId)))
        assertFalse(review.current(token, state.copy(selectedRoomId = null)))
        assertFalse(review.current(token, state.copy(recovery = MessengerRecovery.Checking)))
        assertFalse(review.current(token, state.copy(connection = MessengerConnection.Offline)))
        val display = group.copy(members = people.reversed().map { it.copy(label = "Updated") })
        assertTrue(review.confirmed(display, revisions))
        assertTrue(review.current(token, state.copy(rooms = listOf(display))))
        val last = people.last()
        for (replacement in listOf(last.copy(userId = "@different:fixture.test"),
            last.copy(membership = MessengerMembership.Invited), last.copy(verified = false),
            last.copy(membershipEvent = "\$rejoined"))) {
            val next = group.copy(members = people.dropLast(1) + replacement)
            assertFalse(review.current(token, state.copy(rooms = listOf(next))))
            assertFalse(review.confirmed(next, revisions))
        }
        val blocked = MessengerSafetyPolicy(phoneUsers = setOf(last.userId))
        assertFalse(review.current(token, state.copy(rooms = listOfNotNull(blocked.visibleRoom(group)))))
        assertNull(ConferenceReview.capture(token, owner, group, revisions - last.userId))
        assertNull(ConferenceReview.capture(token, owner, group, revisions + (last.userId to "\$join0")))
        assertNull(ConferenceReview.capture(token, owner, group.copy(members = people + last), revisions))
        assertNull(ConferenceReview.capture(token, "@absent:fixture.test", group, revisions))
    }

    @Test fun pendingMembersRequireCurrentRevisionsButDoNotTakeCallSeats() {
        val token = Any()
        val people = listOf(MessengerGroupMember(me.user, MessengerMembership.Joined, true),
            MessengerGroupMember(peer.user, MessengerMembership.Joined, true),
            MessengerGroupMember("@c:fixture.test", MessengerMembership.Invited, true),
            MessengerGroupMember("@d:fixture.test", MessengerMembership.Invited, true))
        val group = MessengerRoom(room, "Fixture", null, MessengerMembership.Joined, true, true,
            isGroup = true, members = people, canReadHistory = true)
        val events = people.mapIndexed { i, member -> member.userId to "\$state$i" }.toMap()
        val reviewed = checkNotNull(ConferenceReview.capture(token, me.user, group, events))
        assertEquals(2, reviewed.joined)
        assertEquals(2, reviewed.invited)
        assertTrue(reviewed.confirmed(group, events))
        assertFalse(reviewed.confirmed(group, events + (peer.user to "\$rejoined")))
        assertFalse(reviewed.confirmed(group, events + (people.last().userId to "\$newInvite")))
        assertNull(ConferenceReview.capture(token, people.last().userId, group, events))
        assertNull(ConferenceReview.capture(token, me.user, group, events + (peer.user to "")))
    }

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

    @Test fun privateCallProjectsOnlyTheCurrentVerifiedSeatsOverTheDirectRenderingContext() {
        val projection = MessengerVolatileConference(widget,room,me,sfu,{time},{time},privateCall = true)
        val outsider = "@direct:fixture.test"
        val anchor = JSONObject().put("room_id",room).put("type","m.room.member")
            .put("state_key",outsider).put("sender",outsider)
            .put("content",JSONObject().put("membership","join"))
        val event = JSONObject().put("action","update_state").put("data",JSONObject().put("state",JSONArray().put(anchor)))
        projection.filterDriver(event)
        assertEquals(0,event.getJSONObject("data").getJSONArray("state").length())
        projection.reply(request("send_event",send()),issued = true,leaving = false)
        val addition = state(projection.refresh(roster()))
        assertEquals(2,addition.length())
        assertEquals(peer.user,addition.getJSONObject(0).getString("state_key"))
        assertEquals("join",addition.getJSONObject(0).getJSONObject("content").getString("membership"))
        assertEquals(CONFERENCE_MEMBER_EVENT,addition.getJSONObject(1).getString("type"))
        assertFalse(projection.mayForward("send_event",send()))
        val removal = state(projection.refresh(roster(listOf(me))))
        assertEquals(2,removal.length())
        assertEquals(0,removal.getJSONObject(0).getJSONObject("content").length())
        assertEquals("leave",removal.getJSONObject(1).getJSONObject("content").getString("membership"))
        projection.close()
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

    @Test fun bothDriverPathsKeepMembershipButOmitCurrentAndPreviousProfileData() {
        fun entry(type: String, content: JSONObject, key: String = "") = JSONObject()
            .put("type", type).put("room_id", room).put("sender", peer.user).put("state_key", key)
            .put("event_id", "\$event").put("origin_server_ts", 123L)
            .put("unsigned", JSONObject().put("prev_content", JSONObject().put("displayname", "private-before")))
            .put("content", content.put("unknown", "private-extra"))
        val member = entry("m.room.member", JSONObject().put("membership", "join")
            .put("displayname", "private-label").put("avatar_url", "mxc://private-avatar")
            .put("reason", "private-reason").put("invite_room_state", JSONArray().put("private-invite")), peer.user)
        val original = JSONArray().put(member)
            .put(entry("m.room.name", JSONObject().put("name", "private-title")))
            .put(entry("m.room.encryption", JSONObject().put("algorithm", "m.megolm.v1.aes-sha2")))
            .put(entry("m.room.create", JSONObject().put("room_version", "11").put("creator", peer.user)
                .put("predecessor", JSONObject().put("room_id", "private-predecessor"))))
            .put(entry("m.room.member", JSONObject().put("membership", JSONObject().put("bad", "private")), peer.user))
        for (push in listOf(true, false)) {
            val field = if (push) "state" else "events"
            val data = JSONObject().put(field, original)
            val envelope = if (push) JSONObject().put("action", "update_state").put("data", data)
                else JSONObject().put("action", "org.matrix.msc2876.read_events").put("response", data)
            adapter.filterDriver(envelope)
            val rows = data.getJSONArray(field)
            assertEquals(4, rows.length())
            assertFalse(envelope.toString().contains("private"))
            val row = rows.getJSONObject(0)
            assertEquals(peer.user, row.getString("state_key"))
            assertEquals(peer.user, row.getString("sender"))
            assertEquals("\$event", row.getString("event_id"))
            assertEquals(123L, row.getLong("origin_server_ts"))
            assertEquals(1, row.getJSONObject("content").length())
            assertEquals("join", row.getJSONObject("content").getString("membership"))
            assertEquals(PRIVATE_GROUP_NAME, rows.getJSONObject(1).getJSONObject("content").getString("name"))
            assertEquals("m.megolm.v1.aes-sha2", rows.getJSONObject(2).getJSONObject("content").getString("algorithm"))
            assertEquals("11", rows.getJSONObject(3).getJSONObject("content").getString("room_version"))
            assertEquals(peer.user, rows.getJSONObject(3).getJSONObject("content").getString("creator"))
            assertTrue(member.has("unsigned"))
            assertEquals("private-label", member.getJSONObject("content").getString("displayname"))
        }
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
        }, this, object : ConferenceKeyProtection {
            override suspend fun send(peer: ConferenceDevice, content: JSONObject, post: suspend (JSONObject) -> Boolean): Boolean =
                error("Projecting the roster must not emit a key")
            override suspend fun open(peer: ConferenceDevice, packet: JSONObject): JSONObject? =
                error("Projecting the roster must not open a key")
        }, now = { time }, permitted = { permitted }).use { proof ->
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
