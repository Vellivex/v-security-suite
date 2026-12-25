package com.vellivex.messenger

import android.Manifest
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.util.Base64
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.ClientException

/** Dedicated disposable TLS fixture. The two real widgets enter a four-user
 * encrypted group via the same repository, MatrixRTC driver and SFU as Messenger. */
@RunWith(AndroidJUnit4::class)
class MessengerConferenceMediaTest {
    @get:Rule val mediaPermissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA,
    )

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.TIRAMISU)
    fun twoVerifiedMembersExchangeEncryptedMediaAndReleaseTheirCapture() = runBlocking<Unit> {
        report("conference_bootstrap_stage", 1)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val origin = requireNotNull(args.getString("messengerConferenceHomeserver"))
        val sfu = requireNotNull(args.getString("messengerConferenceSfu"))
        val volatileMembership = requireNotNull(args.getString("messengerVolatileMembership")).toBooleanStrict()
        check(origin == "https://localhost:8448" && sfu == "wss://localhost:8449") {
            "Requires the isolated TLS homeserver and conference service."
        }
        report("conference_bootstrap_stage", 2)
        // Only mailbox/recovery helpers are reused. Native sign-in, SDK sync,
        // discovery and subsequent group requests all use the TLS origin above.
        val mailbox = LocalSynapseFixture("http://127.0.0.1:8008", "http://127.0.0.1:8025",
            requireNotNull(args.getString("messengerMailboxKey")))
        report("conference_bootstrap_stage", 3)
        val context = instrumentation.targetContext
        val resource = context.resources.getIdentifier("messenger_conference_fixture_ca", "raw", context.packageName)
        check(resource != 0) { "Build the private debug APK with this run's localhost certificate." }
        val fixtureCa = context.resources.openRawResource(resource).use { it.readBytes() }
        report("conference_bootstrap_stage", 4)
        val suppliedCa = Base64.decode(requireNotNull(args.getString("messengerConferenceCa")), Base64.DEFAULT)
        assertTrue("Fixture and Android trust roots differ", fixtureCa.contentEquals(suppliedCa))
        report("conference_bootstrap_stage", 5)
        val label = UUID.randomUUID().toString().take(12)
        val peer = args.getString("messengerConferenceRole")?.let { role ->
            ConferenceDevicePeer(role, requireNotNull(args.getString("messengerCoordinatorKey")), mailbox) {
                report("conference_peer_stage", it)
            }
        }
        val indices = when (peer?.role) {
            "A" -> listOf(0, 2, 3)
            "B" -> listOf(1)
            else -> (0 until 4).toList()
        }
        val namespaces = indices.map { "conference-$label-$it" }
        val newFixtureClient = {
            // Android's native HTTP client cannot merge custom and system roots.
            // This isolated run trusts only its generated conference CA.
            ClientBuilder().use { builder ->
                builder.addRootCertificates(listOf(fixtureCa)).use { it.disableBuiltInRootCertificates() }
            }
        }
        val clients = namespaces.map { namespace ->
            MatrixRepository(context, namespace, newFixtureClient, allowLegacyConferenceFixture = !volatileMembership)
        }
        report("conference_bootstrap_stage", 6)
        try {
            withTimeout(12 * 60_000L) {
                for ((index, repository) in clients.withIndex()) {
                    report("conference_signin_stage", 1)
                    report("conference_signin_stage", 2)
                    val challenge = checkNotNull(repository.requestCode(origin, "${namespaces[index]}@example.test"))
                    report("conference_signin_stage", 3)
                    val code = mailbox.mailboxCode(challenge)
                    report("conference_signin_stage", 4)
                    val signedIn = repository.verifyCode(code)
                    if (!signedIn) {
                        val state = repository.state.value
                        val store = MessengerSessionStore(context, namespaces[index])
                        val saved = runCatching { store.read() }.getOrNull()
                        try {
                            report("conference_session_saved", if (state.hasSavedSession) 1 else 0)
                            report("conference_session_readable", if (saved != null) 1 else 0)
                            report("conference_crypto_store", if (saved != null && store.hasSdkStore(saved)) 1 else 0)
                            val identityFailed = state.error ==
                                "Could not finish encryption setup. Your session is saved. Reconnect and restore it."
                            report("conference_identity_setup_failed", if (identityFailed) 1 else 0)
                        } finally {
                            saved?.storeKey?.fill(0)
                        }
                        checkNativeTransport(origin, newFixtureClient)
                    }
                    assertTrue("Isolated native device sign-in failed", signedIn)
                    report("conference_signin_stage", 5)
                    mailbox.createRecoveryFor(repository).fill('\u0000')
                    report("conference_signin_stage", 6)
                    repository.state.first { it.recovery == MessengerRecovery.Ready }
                    report("conference_signed_in_devices", index + 1)
                }
                val roomId = peer?.joinGroup(clients) ?: joinAutomaticGroup(clients)
                val callers = if (peer == null) clients.take(2) else clients.take(1)
                val caller = callers.first()
                val service = awaitService(caller, roomId)
                assertEquals(origin, service.service.homeserver)
                assertEquals(sfu, service.service.sfu)
                assertEquals("An incompatible conference protocol was offered", volatileMembership, service.service.volatileMembership)
                if (volatileMembership) {
                    assertNull(service.powerEvent)
                    assertFalse(service.mayEnable)
                    assertFalse(caller.enableConference(roomId, service.copy(powerEvent = "\$stale", mayEnable = true)))
                    val review = reviewedGroup(caller, roomId)
                    val downgraded = try {
                        caller.openConference(roomId, service.service.copy(volatileMembership = false), video = true, review = review)
                    } catch (_: IllegalArgumentException) { null }
                    downgraded?.close()
                    assertNull("A stale Matrix membership choice must not open the widget", downgraded)
                    checkPrivateRoomPowers(context, namespaces.first(), roomId)
                }
                if (service.powerEvent != null && peer?.role != "B") {
                    assertTrue("Creator could not enable group calls", service.mayEnable && caller.enableConference(roomId, service))
                }
                peer?.barrier("service-enabled")
                val enabled = ConferenceAvailability(service.service, null, false)
                for (client in callers) {
                    withTimeout(35_000) {
                        while (client.conferenceAvailability(roomId) != enabled) delay(250)
                    }
                }
                report("conference_service_discovered", callers.size)
                exerciseWidgets(context, callers, namespaces.first(), roomId, enabled.service, peer)
                if (volatileMembership) {
                    checkPrivateRoomPowers(context, namespaces.first(), roomId)
                    report("conference_volatile_membership", callers.size)
                    assertTrue(enabled.service.permitsPrivateCalls())
                    peer?.barrier("matrix-call-ended")
                    // The original room relinquishes the single server slot
                    // after LiveKit's departure grace period and the next sweep.
                    val earliest = android.os.SystemClock.elapsedRealtime() + 20_000L
                    // Preserve the verified Matrix case above, then make a new
                    // account on A. It has one ordinary direct chat with the
                    // host and has never shared a room or compared keys with B.
                    val freshNamespace = "conference-$label-4"
                    val fresh = if (peer?.role == "A") MatrixRepository(context,freshNamespace,newFixtureClient) else null
                    try {
                        // The two-device phase explicitly compared contact codes.
                        // Follow the UI's Done action only after a successful result.
                        // Never dismiss a pending, failed or mismatched comparison.
                        clients.forEach { client ->
                            client.state.value.verification?.let { result ->
                                assertEquals(MessengerVerificationStage.Done, result.stage)
                                client.cancelVerification(result)
                            }
                            client.closeRoom()
                            assertNull(client.state.value.selectedRoomId)
                            assertNull(client.state.value.verification)
                        }
                        if (fresh != null) {
                            val challenge = checkNotNull(fresh.requestCode(origin,"$freshNamespace@example.test"))
                            assertTrue(fresh.verifyCode(mailbox.mailboxCode(challenge)))
                            mailbox.createRecoveryFor(fresh).fill('\u0000')
                            fresh.state.first { it.recovery == MessengerRecovery.Ready && it.connection == MessengerConnection.Synced }
                            directRoom(caller,fresh)
                            caller.closeRoom()
                            fresh.closeRoom()
                        }
                        val invited = if (fresh == null) clients else listOf(caller,clients[1],fresh)
                        val participants = if (fresh == null) callers else listOf(fresh)
                        val actor = participants.first()
                        val account = if (fresh == null) namespaces.first() else freshNamespace
                        val prior = invited.associateWith { client -> client.state.value.rooms.map { it.id }.toSet() }
                        fun sameRooms() = prior.all { (client,rooms) ->
                            client.state.value.rooms.map { it.id }.toSet() == rooms &&
                                client.state.value.selectedRoomId == null && client.state.value.verification == null
                        }
                        report("conference_private_stage",1)
                        val (privateId, invitation) = privateInvitation(invited,peer)
                        assertTrue(sameRooms())
                        if (peer != null) {
                            peer.privateCaller(actor)
                            val other = peer.otherCaller
                            check(other in checkNotNull(actor.currentPrivateRoster(privateId)).members)
                            assertTrue(actor.state.value.rooms.none { room ->
                                room.peerId == other || room.members.any { it.userId == other }
                            })
                            report("conference_private_noncontacts",1)
                        }
                        peer?.barrier("invite-confirmed")
                        delay((earliest - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                        report("conference_private_stage",5)
                        exerciseWidgets(context,participants,account,privateId,enabled.service,peer,invitation)
                        assertTrue(sameRooms())
                        report("conference_private_widgets",participants.size)
                    } finally {
                        if (fresh != null) withContext(NonCancellable) {
                            try { fresh.close() } finally { MessengerSessionStore(context,freshNamespace).clear() }
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            runCatching { peer?.failed() }
            throw error
        } finally {
            withContext(NonCancellable) {
                for ((index, client) in clients.withIndex()) {
                    try { client.close() } finally { MessengerSessionStore(context, namespaces[index]).clear() }
                }
            }
        }
    }

    // Inspect the fixture's actual room state independently of the UI's
    // projected permission flags, both before any calls and after hangup.
    private suspend fun checkPrivateRoomPowers(context: Context, namespace: String, room: String) = withContext(Dispatchers.IO) {
        val record = checkNotNull(MessengerSessionStore(context, namespace).read())
        record.storeKey.fill(0)
        check(record.session.homeserverUrl.removeSuffix("/") == "https://localhost:8448")
        val url = URL("https://localhost:8448/_matrix/client/v3/rooms/${Uri.encode(room)}/state/m.room.power_levels")
        val request = url.openConnection() as HttpsURLConnection
        try {
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.connectTimeout = 5_000
            request.readTimeout = 10_000
            request.setRequestProperty("Authorization", "Bearer ${record.session.accessToken}")
            assertEquals(200, request.responseCode)
            val power = request.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            assertFalse("Room creation granted call membership writes", ordinaryMembersCanCall(power))
        } finally { request.disconnect() }
    }

    private suspend fun joinAutomaticGroup(clients: List<MatrixRepository>): String {
        val alice = clients.first()
        // No SAS pairing. The creator has ordinary direct chats with the
        // invitees. Only the first two people will open a media session.
        for ((index, guest) in clients.drop(1).withIndex()) {
            val dm = directRoom(alice, guest)
            assertTrue(alice.openRoom(dm))
            assertTrue(guest.openRoom(dm))
            awaitAutomaticContact(alice, dm)
            awaitAutomaticContact(guest, dm)
            report("conference_automatic_contacts", index + 1)
        }
        val targets = clients.drop(1).map { checkNotNull(it.state.value.userId) }
        val room = checkNotNull(alice.createGroup("Conference device fixture", targets))
        for (participant in clients.drop(1)) {
            withTimeout(45_000) {
                participant.state.first { state -> state.rooms.any { it.id == room && it.membership == MessengerMembership.Invited } }
            }
            assertTrue("Could not join the isolated encrypted group", participant.joinRoom(room))
        }
        for (participant in clients) assertTrue(participant.openRoom(room))
        for (participant in clients) {
            awaitAutomaticContact(participant, room)
            val state = participant.state.value
            assertTrue(state.permitsConference(room))
            assertEquals(4, state.selectedRoom?.members?.count { it.membership == MessengerMembership.Joined })
            assertNull(state.verification)
        }
        report("conference_joined_room_members", clients.size)
        return room
    }

    private suspend fun privateInvitation(clients: List<MatrixRepository>, peer: ConferenceDevicePeer?):
        Pair<String,PrivateCallInvite> = withTimeout(150_000L) {
        val caller = clients.first()
        val owner = checkNotNull(caller.state.value.userId)
        val host = peer?.role != "B"
        val target = peer?.otherCaller ?: checkNotNull(clients[1].state.value.userId)
        val others = clients.drop(1).map { checkNotNull(it.state.value.userId) }.toSet() + target
        // Private groups open from the inbox. Keep every direct chat closed
        // throughout invitation, delivery and the call, just as in that UI.
        withTimeout(85_000L) {
            for (client in clients) {
                val required = if (client === caller) others else setOf(owner)
                while (true) {
                    client.refreshRooms()
                    val screen = client.state.value
                    check(screen.selectedRoomId == null && screen.verification == null)
                    if (required.all { user -> screen.rooms.any {
                            it.matchesVerifiedDirect(it.id,user) && it.canPost && it.automaticReady && it.contactKeyRevision != null
                        } }) break
                    delay(1_000L)
                }
            }
        }
        report("conference_private_stage",2)
        peer?.barrier("private-ready")
        report("conference_private_stage",21)
        val creator = if (host) owner else target
        val title = "Private conference fixture"
        // Use the inbox's authenticated roster, as in the private-roster integration
        // test. Reading it also lets pending protected copies resume after sync.
        // The coordinator never supplies an invitation, group ID or member list.
        suspend fun awaitRoster(client: MatrixRepository, condition: (PrivateRoster) -> Boolean): PrivateRoster {
            while (true) {
                val screen = client.state.value
                assertNull(screen.selectedRoomId)
                assertNull(screen.verification)
                val found = client.privateGroups().filter(condition)
                check(found.size <= 1)
                val group = found.singleOrNull()
                if (group != null) {
                    check(group.direct && group.creator == creator && group.title == title)
                    check(!group.paused && !group.keyConflict)
                    return group
                }
                delay(500L)
            }
        }
        suspend fun receive(client: MatrixRepository, expected: String? = null): String {
            val group = awaitRoster(client) { it.status == PrivateRosterStatus.Invited }
            if (expected != null) assertEquals(expected, group.id)
            assertTrue(client.acceptPrivateGroup(group.id))
            return group.id
        }
        val id = if (host) {
            val contacts = groupInviteContacts(caller.state.value).filter { it.id in others }
            assertEquals(3,contacts.size)
            val created = checkNotNull(caller.createPrivateGroup(title,contacts))
            report("conference_private_stage",22)
            // Every acceptance changes the revision and supersedes the creator's
            // pending state announcement. Let B accept first, then admit one local
            // account at a time. Never treat a queued acceptance as membership.
            suspend fun accepted(user: String) {
                awaitRoster(caller) {
                    it.id == created && it.status == PrivateRosterStatus.Joined && user in it.members
                }
            }
            if (peer != null) {
                accepted(target)
                report("conference_private_stage",23)
            }
            for ((index,other) in clients.drop(1).withIndex()) {
                assertEquals(created,receive(other,created))
                accepted(checkNotNull(other.state.value.userId))
                report("conference_private_stage",24 + index)
            }
            created
        } else receive(caller)
        report("conference_private_stage",27)
        suspend fun joined(client: MatrixRepository): PrivateRoster = awaitRoster(client) {
            it.id == id && it.status == PrivateRosterStatus.Joined && it.members.size == 4
        }
        val roster = joined(caller)
        assertTrue(roster.members.containsAll(others + owner))
        for (other in clients.drop(1)) {
            val local = joined(other)
            assertEquals(roster.revision,local.revision)
            assertEquals(roster.members,local.members)
        }
        // Wait for the real four-person roster on both Android installations
        // before posting the time-limited invitation. Keep the original deadline.
        report("conference_private_stage",28)
        peer?.barrier("private-joined")
        report("conference_private_stage",3)
        if (host) {
            val offer = PrivateCallInvite.create(privateCallScope(id,owner,roster.members,roster.revision),true)
            assertTrue(caller.postPrivateGroup(id,offer.content(),offer.expires,roster.revision))
        }
        suspend fun confirmed(client: MatrixRepository): PrivateCallInvite {
            val joined = awaitRoster(client) { it.id == id && it.revision == roster.revision &&
                it.members == roster.members && it.messages.any { row ->
                    row.confirmed && PrivateCallInvite.parse(row.content) != null
                }
            }
            val invite = joined.messages.mapNotNull { PrivateCallInvite.parse(it.content) }.single()
            assertTrue(invite.fits(joined,checkNotNull(client.state.value.userId)))
            return invite
        }
        val invite = confirmed(caller)
        for (other in clients.drop(1)) check(confirmed(other).proofId == invite.proofId)
        report("conference_private_stage",4)
        id to invite
    }

    private suspend fun awaitService(repository: MatrixRepository, room: String): ConferenceAvailability = withTimeout(45_000) {
        var available = repository.conferenceAvailability(room)
        while (available == null) {
            delay(300)
            available = repository.conferenceAvailability(room)
        }
        available
    }

    private suspend fun reviewedGroup(client: MatrixRepository, room: String): ConferenceReview {
        val screen = client.state.value
        val selected = checkNotNull(screen.selectedRoom)
        assertEquals(room, selected.id)
        val review = client.reviewConference(checkNotNull(screen.userId), selected)
        assertTrue(client.conferenceReviewCurrent(review))
        assertEquals(4, review.joined)
        assertEquals(0, review.invited)
        return review
    }

    private suspend fun exerciseWidgets(
        context: Context, members: List<MatrixRepository>, senderNamespace: String, room: String, service: ConferenceService,
        peer: ConferenceDevicePeer?, privateInvite: PrivateCallInvite? = null,
    ) = coroutineScope {
        val phase = if (privateInvite == null) "" else "private-"
        val activity = ActivityScenario.launch(ComponentActivity::class.java)
        val sessions = mutableListOf<MessengerConferenceSession>()
        val probes = mutableListOf<MessengerConferenceWidgetProbe>()
        try {
            lateinit var layout: LinearLayout
            activity.onActivity { host ->
                layout = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
                host.setContentView(layout)
            }
            try {
                if (peer?.role == "B") peer.awaitArrival(phase + "first-caller")
                for (client in members) {
                    val session = if (privateInvite == null) {
                        val review = reviewedGroup(client, room)
                        assertTrue(members.none { it !== client && it.conferenceReviewCurrent(review) })
                        client.openConference(room, service, video = true, review = review)
                    } else client.openPrivateConference(checkNotNull(client.state.value.userId),
                        room,privateInvite,service,video = true)
                    sessions.add(session)
                    if (service.volatileMembership) {
                        assertEquals(listOf("intent=start_call"),
                            session.url.substringAfter("#?").split('&').filter { it.startsWith("intent=") })
                    }
                    assertEquals("The packaged widget must route the call through WebView audio devices",
                        listOf("controlledAudioDevices=false"),
                        session.url.substringAfter("#?").split('&').filter { it.startsWith("controlledAudioDevices=") })
                    val probe = MessengerConferenceWidgetProbe(session, this, peer?.role)
                    probes.add(probe)
                    probe.attach(layout)
                    probe.join()
                    report("conference_widget_join_gestures", probes.size)
                    if (peer?.role == "A") peer.arrive(phase + "first-caller")
                }
                withTimeout(110_000) { probes.map { probe -> async { probe.awaitMedia() } }.awaitAll() }
            } finally {
                withContext(NonCancellable) {
                    val progress = probes.map { it.mediaProgress() }
                    for (stage in listOf("observed", "join_clicked", "token_requested", "token_denied", "admitted",
                        "capture_audio", "capture_video", "peer_created", "connected", "key_requested",
                        "received_key", "protected_tracks", "input_audio_energy", "sent_audio_packets",
                        "received_audio_packets", "audio_meter_available", "received_audio_samples", "attached_audio",
                        "playing_audio", "source_marker", "remote_marker", "audio_sender_enabled", "audio_receiver_enabled",
                        "received_audio_concealment", "audio_samples_available", "audio_jitter_emitted",
                        "audio_bytes_growing", "decoded_audio", "decoded_video", "playing_video")) {
                        val prefix = if (privateInvite == null) "conference_media_" else "conference_private_media_"
                        report(prefix + stage, progress.count { it.optBoolean(stage) })
                    }
                }
            }
            peer?.barrier(phase + "received-media")
            val actor = checkNotNull(members.first().state.value.userId)
            val roster = MessengerCallHttp(context, actor, senderNamespace, group = true).conferenceDevices(privateInvite?.slot ?: room)
            val seats = roster.getJSONArray("devices")
            assertEquals("The SFU should admit only the two participating chat members", 2, seats.length())
            val activeUsers = (0 until seats.length()).map { seats.getJSONArray(it).getString(0) }.toSet()
            val expectedUsers = if (peer == null) members.map { it.state.value.userId }.toSet() else setOf(actor, peer.otherCaller)
            assertTrue("The active seats did not match the two callers", expectedUsers == activeUsers)
            report("conference_audio_directions", probes.size)
            report("conference_video_directions", probes.size)
            report("conference_verified_widgets", probes.size)
            peer?.barrier(phase + "checked-roster")
            withTimeout(40_000) { probes.map { probe -> async { probe.hangUp() } }.awaitAll() }
            report("conference_hangups", probes.size)
        } finally {
            withContext(NonCancellable) {
                try { for (probe in probes.asReversed()) probe.close() }
                finally {
                    try { for (session in sessions.asReversed()) session.close() }
                    finally { activity.close() }
                }
            }
        }
    }

    private suspend fun checkNativeTransport(origin: String, newFixtureClient: () -> ClientBuilder) {
        // This independent native request uses the same disposable root and no account or session.
        val connected = try {
            withTimeout(20_000) {
                MessengerProductionHttpsTest().fetchNativeVersions(origin, newFixtureClient)
            }
            true
        } catch (_: TimeoutCancellationException) {
            report("conference_native_versions_timeout", 1)
            false
        } catch (error: CancellationException) {
            throw error
        } catch (error: ClientException.Generic) {
            val detail = error.msg + " " + error.details.orEmpty()
            val tls = Regex("certificate|certpath|unknown.?issuer|unknown.?ca|trust anchor", RegexOption.IGNORE_CASE)
            report("conference_native_tls_rejected", if (tls.containsMatchIn(detail)) 1 else 0)
            false
        } catch (_: Exception) {
            false
        }
        report("conference_native_versions_ok", if (connected) 1 else 0)
    }

    private fun report(name: String, value: Int) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString(name, value.toString()) })
    }
}
