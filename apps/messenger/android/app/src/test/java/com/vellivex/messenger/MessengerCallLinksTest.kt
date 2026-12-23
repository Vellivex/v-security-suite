package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class MessengerCallLinksTest {
    private val now = 1_800_000_000_000L
    private val direct = MessengerRoom("!room:example.test", "Personal title", "@contact:example.test",
        MessengerMembership.Joined, encrypted = true, peerVerified = true)
    private val members = listOf("one", "two", "three").map {
        MessengerGroupMember("@$it:example.test", MessengerMembership.Joined, true, "$" + it)
    }
    private val group = direct.copy(id = "!group:example.test", isGroup = true, peerId = null,
        canReadHistory = true, members = members)

    @Test fun privateLinkHasNoBearerOrContactDetailsAndOnlyWorksForTheIntendedConversation() {
        val url = MessengerCallLink.create(direct, now)
        assertNotEquals(url, MessengerCallLink.create(direct, now))
        assertFalse(url.contains(direct.id))
        assertFalse(url.contains(requireNotNull(direct.peerId)))
        assertFalse(url.contains(direct.title))
        assertNull(vellivexInvitationContact(url))
        val link = requireNotNull(MessengerCallLink.parse(url))
        assertEquals(direct, link.resolve(listOf(group, direct), now))
        assertNull(link.resolve(listOf(group), now))
        assertNull(link.resolve(listOf(direct.copy(encrypted = false)), now))
        assertNull(link.resolve(listOf(direct.copy(peerVerified = false)), now))
        assertNull(link.resolve(listOf(direct.copy(membership = MessengerMembership.Invited)), now))
        assertNull(link.resolve(listOf(direct), now + CALL_LINK_LIFETIME))
        assertNull(link.resolve(listOf(direct), now - 60_001))
        assertFalse(link.toString().contains(url.substringAfter('#')))
    }

    @Test fun modifiedOrLookalikeLinksDoNotMatch() {
        val url = MessengerCallLink.create(group, now)
        val later = url.replace((now + CALL_LINK_LIFETIME).toString(), (now + CALL_LINK_LIFETIME + 10).toString())
        assertNull(requireNotNull(MessengerCallLink.parse(later)).resolve(listOf(group), now))
        for (bad in listOf(url + "x", url + "?redirect", url.removeSuffix(url.takeLast(2)), url.replace("https:", "http:"),
            url.replace(".com/", ".com.other.test/"), url.replace("#", "?"), url.replace(".com/", ".com:443/"),
            url.replace("#", "#/"), vellivexInvitation("@a:example.test"), "x".repeat(2000))) {
            assertNull(MessengerCallLink.parse(bad))
        }
    }

    @Test fun membershipAndVerificationAreRecheckedIncludingRejoins() {
        val link = requireNotNull(MessengerCallLink.parse(MessengerCallLink.create(group, now)))
        val reordered = group.copy(members = members.reversed(), title = "Renamed")
        assertEquals(reordered, link.resolve(listOf(reordered), now))
        for (other in listOf(group.copy(canReadHistory = false), group.copy(members = members.drop(1)),
            group.copy(members = members + members.first()), group.copy(peerVerified = false),
            group.copy(members = members.dropLast(1) + members.last().copy(verified = false)),
            group.copy(members = members.dropLast(1) + members.last().copy(membershipEvent = "$" + "rejoined")),
            group.copy(members = members.dropLast(1) + members.last().copy(membership = MessengerMembership.Invited)))) {
            assertNull(link.resolve(listOf(other), now))
        }
    }

    @Test fun shortLinksExpireAtTheExactChosenBoundary() {
        for ((duration, lifetime) in mapOf(CallLinkDuration.Short to 900_000L,
            CallLinkDuration.Hour to 3_600_000L, CallLinkDuration.Day to 86_400_000L)) {
            val link = requireNotNull(MessengerCallLink.parse(MessengerCallLink.create(group, now, duration)))
            assertEquals(now + lifetime, link.expiry)
            assertEquals(group, link.resolve(listOf(group), now + lifetime - 1))
            assertNull(link.resolve(listOf(group), now + lifetime))
        }
        assertThrows(IllegalArgumentException::class.java) { MessengerCallLink.create(group, Long.MAX_VALUE) }
        assertFalse(direct.copy(contactKeyChanged = true).permitsCallLink())
        assertFalse(direct.copy(selfNotes = true).permitsCallLink())
    }

    @Test fun eachLinkFitsTheCameraLimitAndRoundTripsThroughTheQrCodec() {
        // Nonces change the module pattern. Check several real outputs for each duration.
        repeat(8) {
            for (duration in CallLinkDuration.entries) {
                val url = MessengerCallLink.create(group, now, duration)
                val bits = com.google.zxing.qrcode.QRCodeWriter().encode(url, com.google.zxing.BarcodeFormat.QR_CODE, 512, 512)
                val pixels = IntArray(bits.width * bits.height) { i ->
                    if (bits[i % bits.width, i / bits.width]) 0xff000000.toInt() else 0xffffffff.toInt()
                }
                val source = com.google.zxing.RGBLuminanceSource(bits.width, bits.height, pixels)
                val bitmap = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))
                val captured = requireNotNull(readContactQrImage(bitmap, 128))
                assertTrue(captured.length <= 128)
                assertEquals(url, captured)
                assertEquals(group, MessengerCallLink.parse(captured)?.resolve(listOf(group), now))
                assertNull(readContactQrImage(bitmap, captured.length - 1))
            }
        }
    }

    @Test fun groupLinksRequireUniqueMembershipEventsAndFailAfterARejoin() {
        val fourth = MessengerGroupMember("@four:example.test", MessengerMembership.Joined, true, "$" + "four")
        val larger = group.copy(members = members + fourth)
        val link = requireNotNull(MessengerCallLink.parse(MessengerCallLink.create(larger, now)))
        assertEquals(larger, link.resolve(listOf(larger), now))
        for (revision in listOf(null, "", "malformed", members.first().membershipEvent, "$" + "new")) {
            val changed = larger.copy(members = members + fourth.copy(membershipEvent = revision))
            assertNull(link.resolve(listOf(changed), now))
            if (revision != "$" + "new") assertFalse(changed.permitsCallLink())
        }
    }

    @Test fun serviceCheckWillNotOfferAnUnconfiguredOrInsecureConference() {
        val origin = "https://example.test"
        val response = JSONObject().put("version", 1).put("maxMembers", 3)
        assertEquals(CallServices.Three, CallServices.advertised(response, origin))
        val conference = JSONObject().put("protocol", "matrixrtc").put("serviceUrl", origin)
            .put("sfuUrl", "wss://voice.example.test").put("maxParticipants", 20)
        response.put("conference", conference)
        assertEquals(CallServices.Three, CallServices.advertised(response, origin))
        conference.put("protocol", "matrixrtc-volatile-v1")
        assertEquals(CallServices.Both, CallServices.advertised(response, origin))
        assertEquals(CallServices.Three, CallServices.advertised(response, "https://other.test"))
        conference.put("maxParticipants", 21)
        assertEquals(CallServices.Three, CallServices.advertised(response, origin))
        conference.put("maxParticipants", 20).put("sfuUrl", "ws://voice.example.test")
        assertEquals(CallServices.Three, CallServices.advertised(response, origin))
        assertEquals(CallServices.Unreachable, CallServices.advertised(response.put("maxMembers", "3"), origin))
    }

    @Test fun theDirectoryUsesAuthenticatedMatrixDiscoveryBeforeOfferingAConference() = kotlinx.coroutines.runBlocking<Unit> {
        val home = "https://messenger.example.test"
        val sfu = "wss://conference.example.test:8443"
        val result = JSONObject().put("version", 1).put("maxMembers", 3)
        fun noLookup(): Nothing = throw AssertionError("Do not ask for a route without a valid advertisement")
        assertEquals(CallServices.Three, checkedCallServices(result, home) { noLookup() }.available)
        assertEquals(CallServices.Unreachable, checkedCallServices(JSONObject(), home) { noLookup() }.available)
        val ad = JSONObject().put("protocol", "matrixrtc-volatile-v1").put("serviceUrl", home)
            .put("maxParticipants", 20).put("sfuUrl", sfu)
        result.put("conference", ad)
        val confirmed = checkedCallServices(result, home) { ConferenceTransport(sfu, null) }
        assertEquals(CallServices.Both, confirmed.available)
        assertEquals(ConferenceService(home, sfu), confirmed.conference)
        val larger = group.copy(members = members + MessengerGroupMember("@four:example.test",
            MessengerMembership.Joined, true, "\$four"))
        for (mismatch in listOf(null, ConferenceTransport(null, null), ConferenceTransport(sfu, home),
            ConferenceTransport("wss://other.example.test", null), ConferenceTransport("wss://conference.example.test", null))) {
            val checked = checkedCallServices(result, home) { mismatch }
            assertEquals(CallServices.Unconfirmed, checked.available)
            assertNull(checked.conference)
            assertEquals(CallOption.Unconfirmed, callOption(larger, true, checked.available, true, false, null))
            assertEquals(CallOption.Three, callOption(group, true, checked.available, true, false, null))
            assertEquals(CallOption.RelayUnavailable, callOption(group, true, checked.available, true, true, false))
        }
        assertEquals(CallServices.Unconfirmed, checkedCallServices(result, home) { throw java.io.IOException() }.available)
        try {
            checkedCallServices(result, home) { throw kotlinx.coroutines.CancellationException("dismissed") }
            fail("A cancelled disclosure check must stay cancelled")
        } catch (_: kotlinx.coroutines.CancellationException) { }
        for (bad in listOf("ws://other.example.test", "$sfu/elsewhere", "$sfu?a=b", "$sfu#token")) {
            ad.put("sfuUrl", bad)
            assertEquals(CallServices.Unconfirmed, checkedCallServices(result, home) { noLookup() }.available)
        }
        ad.put("sfuUrl", sfu).put("protocol", "matrixrtc")
        assertEquals(CallServices.Unconfirmed, checkedCallServices(result, home) { noLookup() }.available)
    }

    @Test fun conferenceRequiresVolatileProtocolAndCannotDowngradeOnRefresh() {
        val home = "https://messenger.example.test"
        val endpoint = "wss://conference.example.test"
        fun discover(protocol: String, server: String = home, sfu: String = endpoint, fixture: Boolean = false) =
            ConferenceService.parse(JSONObject().put("protocol", protocol).put("serviceUrl", server)
                .put("maxParticipants", 20).put("sfuUrl", sfu), server, legacyFixture = fixture)
        val service = requireNotNull(discover("matrixrtc-volatile-v1"))
        assertTrue(service.volatileMembership && service.permittedForSession())
        assertFalse(service.copy(volatileMembership = false).permittedForSession())
        for (protocol in listOf("", "matrixrtc", "matrixrtc-volatile", "matrixrtc-volatile-v2", "matrixrtc-volatile-v1 ")) {
            assertNull(discover(protocol))
        }
        val local = "https://localhost:8448"
        val loopbackSfu = "wss://localhost:8449"
        assertNull(discover("matrixrtc", local, loopbackSfu))
        assertNull(discover("matrixrtc", home, loopbackSfu, fixture = true))
        assertNull(discover("matrixrtc", local, endpoint, fixture = true))
        assertNull(discover("matrixrtc", local, "$loopbackSfu/path", fixture = true))
        assertNull(discover("matrixrtc-volatile-v1", local, loopbackSfu, fixture = true))
        val volatileService = requireNotNull(discover("matrixrtc-volatile-v1", local, loopbackSfu))
        val legacy = discover("matrixrtc", local, loopbackSfu, fixture = true)
        assertNotEquals(volatileService, legacy)
        if (BuildConfig.DEBUG) {
            val fixtureService = requireNotNull(legacy)
            assertFalse(fixtureService.volatileMembership)
            assertTrue(fixtureService.permittedForSession())
        } else assertNull(legacy)
    }

    @Test fun optionsRespectTheRelayPreferenceOfflineStateAndCurrentGroupSize() {
        fun check(room: MessengerRoom, service: CallServices? = CallServices.Three, web: Boolean = true,
            required: Boolean = false, offered: Boolean? = null, online: Boolean = true) =
            callOption(room, online, service, web, required, offered)
        val larger = group.copy(members = members + MessengerGroupMember("@four:example.test",
            MessengerMembership.Joined, true, "$" + "four"))
        assertEquals(CallOption.Offline, check(direct, online = false))
        assertEquals(CallOption.Private, check(direct, CallServices.Unreachable))
        assertEquals(CallOption.NotAllowed, check(group.copy(canPost = false)))
        assertEquals(CallOption.Checking, check(group, null))
        assertEquals(CallOption.NoService, check(group, CallServices.Unreachable))
        assertEquals(CallOption.Three, check(group))
        for (room in listOf(direct, group)) {
            assertFalse(check(room, required = true).mayShare)
            assertEquals(CallOption.RelayUnavailable, check(room, required = true, offered = false))
            assertTrue(check(room, required = true, offered = true).mayShare)
        }
        assertEquals(CallOption.NoConference, check(larger))
        assertEquals(CallOption.NoConference, check(group.copy(hasConferenceCall = true)))
        assertEquals(CallOption.Unsupported, check(larger, CallServices.Both, web = false))
        assertEquals(CallOption.Group, check(larger, CallServices.Both, required = true, offered = false))
        assertEquals(20, CONFERENCE_LIMIT)
    }

    @Test fun aThreePersonChatCanReviewASeparateConferenceButMustNotSwitchOrShareAutomatically() {
        fun route(room: MessengerRoom, services: CallServices? = CallServices.Both, supported: Boolean = true) =
            callOption(room, true, services, supported, relayOnly = true, relayOffered = false)
        assertEquals(CallOption.ReviewConference, route(group))
        assertFalse(route(group).mayShare)
        assertTrue(group.mayReviewSeparateConference(CallServices.Both, true))
        assertEquals(CallOption.Three, callOption(group, true, CallServices.Both, true, true, true))
        assertEquals(CallOption.Checking, callOption(group, true, CallServices.Both, true, true, null))
        assertEquals(CallOption.RelayUnavailable, route(direct))
        assertEquals(CallOption.RelayUnavailable, route(group, CallServices.Unconfirmed))
        assertEquals(CallOption.RelayUnavailable, route(group, supported = false))
        for (service in listOf(null, CallServices.Three, CallServices.Unconfirmed, CallServices.Unreachable)) {
            assertFalse(group.mayReviewSeparateConference(service, true))
        }
        for (room in listOf(direct, group.copy(hasConferenceCall = true), group.copy(canPost = false),
            group.copy(canReadHistory = false), group.copy(peerVerified = false), group.copy(contactKeyChanged = true),
            group.copy(members = members + members.first()), group.copy(members = members.dropLast(1)),
            group.copy(members = members.dropLast(1) + members.last().copy(verified = false)),
            group.copy(members = members.dropLast(1) + members.last().copy(membership = MessengerMembership.Invited)))) {
            assertFalse(room.mayReviewSeparateConference(CallServices.Both, true))
            assertNotEquals(CallOption.ReviewConference, route(room))
        }
    }

    @Test fun elapsedTimeUsesTheOriginalConnectionAndDoesNotWrapAtOneHour() {
        assertEquals("0:00", callTimeLabel(1000, 900))
        assertEquals("0:09", callTimeLabel(1000, 10_999))
        assertEquals("1:00", callTimeLabel(1000, 61_000))
        assertEquals("60:01", callTimeLabel(1000, 3_602_000))
    }

    @Test fun recentShortcutsAreOptInBoundedAndResetOnLock() {
        val recent = MessengerCallRecents()
        recent.connected("a", "r1")
        assertTrue(recent.recent("a").isEmpty())
        recent.setEnabled("a", true)
        repeat(15) { recent.connected("a", "r$it") }
        assertEquals(8, recent.recent("a").size)
        assertTrue(recent.recent("b").isEmpty())
        recent.connected("a", "r10")
        assertEquals("r10", recent.recent("a").first())
        assertEquals(8, recent.recent("a").size)
        recent.clear()
        assertTrue(recent.recent("a").isEmpty())
        assertFalse(recent.enabled("a"))
    }

    @Test fun callGesturesOnlyUseVerifiedSeatsAndExpireIndependently() {
        val events = MessengerLiveCallEvents()
        events.receive(0, "up")
        events.receive(8, "ready")
        assertTrue(events.ready.isEmpty())
        assertTrue(events.hands.isEmpty())
        events.receive(0, "ready")
        events.receive(0, "up")
        assertEquals(setOf(0), events.hands)
        val sent = mutableListOf<String>()
        events.react("arbitrary text") { sent += it }
        events.react("yes") { sent += it }
        assertEquals(listOf("yes"), sent)
        events.receive(0, "clap")
        val first = events.feedback.getValue(0).first
        events.receive(0, "laugh")
        events.clear(0, first)
        assertEquals("😂", events.feedback.getValue(0).second)
        events.receive(0, "left")
        assertTrue(events.hands.isEmpty())
        assertFalse(events.feedback.containsKey(0))
    }
}
