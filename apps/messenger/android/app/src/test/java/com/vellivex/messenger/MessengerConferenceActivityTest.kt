package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerConferenceActivityTest {
    private val owner = "@me:fixture.test"
    private val peer = "@peer:fixture.test"
    private val room = "!group:fixture.test"
    private val seats = ConferenceAudience("epoch", "local", mapOf(owner to "local", peer to "remote"))
    private var time = 10_000L
    private val wall = 1_500_000_000_000L
    private fun signal(code: String, counter: Int) = ConferenceGesture(code, counter, wall + time)
    private fun panel() = ConferenceActivity(owner, now = { time }, wall = { wall + time })

    @Test fun controlsOnlyActivateForACurrentAudienceAndExpireOnLeave() {
        panel().use { ui ->
            assertFalse(ui.request("up"))
            ui.update(seats.copy(seats = mapOf(owner to "local")))
            assertFalse(ui.request("up"))
            ui.update(seats)
            assertFalse(ui.request("untrusted text"))
            assertTrue(ui.request("up"))
            assertFalse(ui.request("heart"))
            val first = ui.outgoing.tryReceive().getOrThrow()
            ui.complete(first, 1)
            assertEquals(listOf(owner), ui.state.value.hands)
            assertFalse(ui.request("down"))
            time += 1_000
            assertTrue(ui.request("down"))
            ui.complete(ui.outgoing.tryReceive().getOrThrow(), 1)
            assertTrue(ui.state.value.hands.isEmpty())
            time += 1_000
            assertTrue(ui.request("heart"))
            ui.complete(ui.outgoing.tryReceive().getOrThrow(), 0)
            assertTrue(ui.state.value.reactions.isEmpty())
            assertNotNull(ui.state.value.notice)
            ui.close()
            assertEquals(ConferenceAttendance(), ui.state.value)
            assertFalse(ui.request("up"))
        }
    }

    @Test fun theLobbyHasNoDeadlineButAnUnansweredTicketRequestIsBounded() {
        panel().use { ui ->
            time += 180_000
            assertFalse(ui.admissionTimedOut())
            assertFalse(ui.state.value.checkingAdmission)
            ui.ticketRequested()
            assertTrue(ui.state.value.checkingAdmission)
            assertFalse(ui.state.value.checkingSeat)
            assertFalse(ui.request("up"))
            time += 19_999
            ui.ticketRequested()
            assertFalse(ui.admissionTimedOut())
            time++
            assertTrue(ui.admissionTimedOut())
            ui.close()
            assertFalse(ui.admissionTimedOut())
            assertEquals(ConferenceAttendance(), ui.state.value)
        }
        panel().use { ui ->
            ui.ticketRequested()
            time += 18_000
            ui.ticketIssued()
            ui.ticketRequested()
            assertFalse(ui.state.value.checkingAdmission)
            assertTrue(ui.state.value.checkingSeat)
            time += 29_999
            assertFalse(ui.admissionTimedOut())
            assertFalse(ui.joinTimedOut())
            ui.update(seats)
            time += 90_000
            assertFalse(ui.admissionTimedOut())
            assertFalse(ui.joinTimedOut())
        }
    }

    @Test fun onlyTheFirstTicketStartsAJoinDeadlineAndSuccessfulAdmissionClearsIt() {
        panel().use { ui ->
            time += 90_000
            assertFalse(ui.state.value.checkingSeat)
            assertFalse(ui.joinTimedOut())
            ui.ticketIssued()
            assertTrue(ui.state.value.checkingSeat)
            time += 29_999
            ui.update(null)
            ui.ticketIssued()
            assertFalse(ui.joinTimedOut())
            time++
            assertTrue(ui.joinTimedOut())
            ui.close()
            assertFalse(ui.joinTimedOut())
            assertEquals(ConferenceAttendance(), ui.state.value)
        }
        panel().use { ui ->
            ui.ticketIssued()
            ui.update(seats)
            assertFalse(ui.state.value.checkingSeat)
            ui.ticketIssued()
            time += 45_000
            ui.update(null)
            assertTrue(ui.state.value.checkingSeat)
            assertFalse(ui.joinTimedOut())
            ui.update(seats)
            assertFalse(ui.state.value.checkingSeat)
        }
    }

    @Test fun hidingReactionsIsLocalAndDoesNotSuppressHandsOrAllowDelayedReplay() {
        panel().use { ui ->
            ui.update(seats)
            fun send(code: String, seq: Int) = ui.receive("epoch", "local", peer, "remote", signal(code, seq))
            send("clap", 1)
            assertEquals("👏", ui.state.value.reactions[peer])
            ui.showReactions(false)
            send("up", 2)
            send("clap", 3)
            assertEquals(listOf(peer), ui.state.value.hands)
            assertTrue(ui.state.value.reactions.isEmpty())
            assertTrue(ui.outgoing.tryReceive().isFailure)
            ui.update(null)
            ui.update(seats)
            assertFalse(ui.state.value.showReactions)
            ui.showReactions(true)
            send("clap", 3)
            assertTrue(ui.state.value.reactions.isEmpty())
            send("clap", 4)
            assertEquals("👏", ui.state.value.reactions[peer])
            ui.close()
            assertEquals(ConferenceAttendance(), ui.state.value)
        }
    }

    @Test fun signalIsStrictlyBoundToSeatEpochTimeAndSequence() {
        panel().use { ui ->
            ui.update(seats)
            fun send(event: ConferenceGesture) = ui.receive("epoch", "local", peer, "remote", event)
            val valid = signal("up", 1)
            ui.receive("epoch", "replacement", peer, "remote", valid)
            ui.receive("other", "local", peer, "remote", valid)
            ui.receive("epoch", "local", peer, "old", valid)
            ui.receive("epoch", "local", owner, "local", valid)
            send(valid.copy(sentAt = valid.sentAt - 12_001))
            send(valid.copy(sentAt = valid.sentAt + 5_001))
            send(valid.copy(code = "chat"))
            assertEquals(emptyList<String>(), ui.state.value.hands)
            send(valid)
            assertEquals(listOf(peer), ui.state.value.hands)
            send(signal("down", 2))
            send(valid)
            assertTrue(ui.state.value.hands.isEmpty())
            send(signal("clap", 3))
            assertEquals("👏", ui.state.value.reactions[peer])
            time += 3_001
            ui.tick()
            assertTrue(ui.state.value.reactions.isEmpty())
            ui.update(null)
            ui.update(seats)
            send(signal("clap", 3))
            assertTrue(ui.state.value.reactions.isEmpty())
            send(signal("up", 4))
            time += 45_001
            ui.tick()
            assertTrue(ui.state.value.hands.isEmpty())
            send(signal("up", 5))
            ui.update(seats.copy(seats = seats.seats + (peer to "replacement")))
            assertTrue(ui.state.value.hands.isEmpty())
            ui.receive("epoch", "local", peer, "replacement", signal("up", 1))
            assertEquals(listOf(peer), ui.state.value.hands)
        }
    }

    @Test fun parserRefusesArbitraryMessagesAndDeniesTheTimelineFallback() {
        val signal = signal("heart", 1)
        fun body() = signal.body(room).put(CONFERENCE_BINDING, JSONObject().put("epoch", "epoch").put("from", org.json.JSONArray()).put("to", org.json.JSONArray()))
        fun parse(body: JSONObject) = ConferenceGesture.parse(body, signal.sentAt)
        assertEquals(signal, parse(body()))
        assertNull(parse(body().put("extra", "message")))
        assertNull(parse(body().put("code", "hello")))
        assertNull(parse(body().put("sequence", "2")))
        assertNull(parse(body().put("sent_at", "1234")))
        assertNull(parse(body().put("sequence", 0)))
        assertTrue(conferenceDeniedRoomEvents.containsAll(setOf(CONFERENCE_MEDIA_KEY, CONFERENCE_GESTURE,
            "m.reaction", "io.element.call.reaction")))
    }

    @Test fun anInvitationAnErrorAndAnUnrelatedWidgetCannotOpenTheDeviceChannel() {
        val response = JSONObject().put("api", "fromWidget").put("widgetId", "active")
            .put("action", "org.matrix.msc4533.rtc_livekit_get_token")
        assertFalse(conferenceTicketReply(response, "active"))
        assertFalse(conferenceAdmitted(response, "active"))
        response.put("response", JSONObject().put("error", JSONObject()))
        assertTrue(conferenceTicketReply(response, "active"))
        assertFalse(conferenceTicketReply(response, "other"))
        assertFalse(conferenceAdmitted(response, "active"))
        response.put("response", JSONObject().put("jwt", "synthetic-credential"))
        assertFalse(conferenceAdmitted(response, "other"))
        assertTrue(conferenceAdmitted(response, "active"))
        response.put("api", "toWidget")
        assertFalse(conferenceTicketReply(response, "active"))
        assertFalse(conferenceAdmitted(response, "active"))
    }

    @Test fun widgetCaptureChangesArePartialAndAcknowledgeTheActualState() {
        fun update(audio: Boolean, video: Boolean) =
            JSONObject().put("audio_enabled", audio).put("video_enabled", video)
        ConferenceMediaControls(videoAllowed = true).use { controls ->
            controls.toggle(camera = false)
            assertTrue(controls.outgoing.tryReceive().isFailure)
            controls.observe(update(true, true))
            controls.toggle(camera = false)
            val mute = controls.outgoing.tryReceive().getOrThrow()
            assertEquals("io.element.device_mute", mute.getString("action"))
            assertEquals("toWidget", mute.getString("api"))
            assertEquals(1, mute.getJSONObject("data").length())
            assertFalse(mute.getJSONObject("data").getBoolean("audio_enabled"))
            assertTrue(controls.state.value!!.pending)
            controls.observe(update(false, false), "other")
            assertEquals(ConferenceCapture(true, true, true), controls.state.value)
            controls.observe(update(false, true), mute.getString("requestId"))
            assertEquals(ConferenceCapture(false, true), controls.state.value)
            controls.toggle(camera = true)
            val camera = controls.outgoing.tryReceive().getOrThrow()
            assertEquals(1, camera.getJSONObject("data").length())
            assertFalse(camera.getJSONObject("data").getBoolean("video_enabled"))
            controls.timeout(camera.getString("requestId"))
            assertNull(controls.state.value)
            controls.observe(update(true, true), camera.getString("requestId"))
            assertNull(controls.state.value)
        }
        ConferenceMediaControls(videoAllowed = false).use { controls ->
            controls.observe(update(true, true))
            assertEquals(ConferenceCapture(true, false), controls.state.value)
            controls.toggle(camera = true)
            assertTrue(controls.outgoing.tryReceive().isFailure)
        }
    }
}
