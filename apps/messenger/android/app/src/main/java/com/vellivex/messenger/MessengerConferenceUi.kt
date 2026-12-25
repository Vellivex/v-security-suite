package com.vellivex.messenger

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private data class ConferenceChoice(val service: ConferenceService, val video: Boolean, val review: ConferenceReview, val media: ConferenceMedia)
private const val REVIEW_CHANGED = "The group or account changed. Check the members again before joining."

@Composable
internal fun MessengerConferenceControls(state: MessengerState, repository: MatrixRepository,
    foreground: Boolean, onStatus: (String) -> Unit) {
    val room = state.selectedRoom ?: return
    if (!state.permitsConference(room.id)) return
    val owner = state.userId ?: return
    key(repository, owner, room.id) {
        ConferenceControls(owner, room, repository, foreground, onStatus)
    }
}

@Composable
private fun ConferenceControls(owner: String, room: MessengerRoom, repository: MatrixRepository,
    foreground: Boolean, onStatus: (String) -> Unit) {
    val context = LocalContext.current
    val calls = (context.applicationContext as MessengerApplication).calls
    val supported = remember { runCatching { conferenceWebViewSupported() }.getOrDefault(false) }
    if (!supported) {
        TextButton(onClick = { onStatus(CallOption.Unsupported.description) }) { Text("Conference unavailable") }
        return
    }
    var offer by remember { mutableStateOf<ConferenceAvailability?>(null) }
    var enable by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var asking by remember { mutableStateOf<ConferenceChoice?>(null) }
    var pending by remember { mutableStateOf<ConferenceChoice?>(null) }
    var approved by remember { mutableStateOf<ConferenceChoice?>(null) }
    var active by remember { mutableStateOf<ConferenceChoice?>(null) }
    val latestForeground by rememberUpdatedState(foreground)
    fun unlocked() = latestForeground && context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        context.getSystemService(PowerManager::class.java)?.isInteractive == true
    fun permissions(video: Boolean) = if (video) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        else arrayOf(Manifest.permission.RECORD_AUDIO)
    fun granted(video: Boolean) = permissions(video).all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val choice = pending
        pending = null
        when {
            choice == null -> Unit
            !repository.conferenceReviewCurrent(choice.review) -> onStatus(REVIEW_CHANGED)
            granted(choice.video) -> approved = choice
            else -> onStatus("Allow microphone access for a voice call and camera access for video.")
        }
    }
    var retry by remember { mutableStateOf(0) }
    var unavailable by remember(retry) { mutableStateOf(false) }
    LaunchedEffect(repository, room.id, room.canPublishConferenceMembership, room.hasConferenceCall, foreground, retry) {
        if (!foreground) return@LaunchedEffect
        unavailable = false
        offer = try {
            repository.conferenceAvailability(room.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        unavailable = offer == null
    }
    if (unavailable) TextButton(onClick = {
        onStatus("This group needs a conference service that keeps attendance out of chat history. Check your connection and try again.")
        retry++
    }) { Text("Conference unavailable · Retry") }
    val capability = offer ?: return
    val endpoint = capability.service
    if (capability.powerEvent != null) {
        if (capability.mayEnable) {
            TextButton(enabled = !checking, onClick = { enable = true }) { Text("Enable group calls") }
            if (enable) AlertDialog(onDismissRequest = { enable = false },
                title = { Text("Enable group calls?") }, text = { Text("Allow members of this group to join an encrypted conference.") },
                confirmButton = { Button(onClick = {
                    enable = false
                    if (unlocked()) scope.launch {
                        checking = true
                        try {
                            if (!repository.enableConference(room.id, capability)) onStatus("The group changed. Check its current permissions.")
                            repeat(6) {
                                val current = repository.conferenceAvailability(room.id)
                                offer = current
                                if (current?.powerEvent == null) return@launch
                                kotlinx.coroutines.delay(600)
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                          catch (_: Exception) { onStatus("The group permissions could not be updated.") }
                        finally { checking = false }
                    }
                }) { Text("Enable calls") } }, dismissButton = { TextButton(onClick = { enable = false }) { Text("Cancel") } })
        } else Text("The group creator can enable conference calls for this chat.")
        return
    }
    fun review(video: Boolean) {
        if (checking || pending != null || approved != null || !unlocked()) return
        val media = conferenceMedia(context,owner,video)
        if (media == null) {
            onStatus(CONFERENCE_VOICE_UNAVAILABLE)
            return
        }
        checking = true
        scope.launch {
            try {
                val selected = repository.reviewConference(owner, room)
                if (unlocked() && repository.conferenceReviewCurrent(selected) && offer?.service == endpoint)
                    asking = ConferenceChoice(endpoint, video, selected, media)
                else onStatus(REVIEW_CHANGED)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { onStatus("Couldn’t confirm the group members. Reconnect and check again.") }
            finally { checking = false }
        }
    }
    val ready = !checking && pending == null && approved == null
    Row {
        TextButton(enabled = ready, onClick = { review(false) }) {
            Text(if (!endpoint.volatileMembership && room.hasConferenceCall) "Join with voice" else "Group voice call")
        }
        TextButton(enabled = ready, onClick = { review(true) }) {
            Text(if (!endpoint.volatileMembership && room.hasConferenceCall) "Join with video" else "Group video call")
        }
    }
    // A changed room can remain eligible. Invalidate the old confirmation even
    // if it still contains the same number of verified members.
    LaunchedEffect(room.members, endpoint) {
        val choice = asking ?: pending ?: approved ?: return@LaunchedEffect
        if (choice.service != endpoint || !repository.conferenceReviewCurrent(choice.review)) {
            asking = null
            pending = null
            approved = null
            onStatus(REVIEW_CHANGED)
        }
    }
    asking?.takeIf { it.service == endpoint && repository.conferenceReviewCurrent(it.review) }?.let { choice ->
        val label = if (choice.video) "video" else "voice"
        val setup = rememberPreCall(owner, choice.video, choice, CallMediaChoice(choice.media.voice, choice.media.masked))
        AlertDialog(onDismissRequest = { asking = null }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("Join group $label call?") },
            text = {
                val attendance = if (choice.service.volatileMembership)
                    "People in the call can see who joins. Messenger keeps attendance out of the group’s chat history."
                else "This test server records call membership in the room."
                val reviewed = choice.review
                var expanded by remember(choice) { mutableStateOf(false) }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Up to $CONFERENCE_LIMIT members of ${room.title} can join. $attendance")
                    CallMediaSetup(setup, choice.video, conference = true)
                    if (room.members.size == 3) {
                        Text("This uses a separate conference server. Ask each person to choose Use a conference instead in this chat. Nobody is called automatically.")
                    }
                    if (choice.service.homeserver == "https://messenger.vellivex.com") {
                        Text(callTrialNotice(conference = true))
                    }
                    Text("${reviewed.joined} joined the chat · ${reviewed.invited} invited · ${reviewed.members.size} of $GROUP_MAX_MEMBERS group places used")
                    Text("A place in the call is checked when you join.")
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "Hide member IDs" else "Review member IDs")
                    }
                    if (expanded) for (member in reviewed.members) {
                        val status = when {
                            member.userId == owner -> "You"
                            member.membership == MessengerMembership.Invited -> "Invited"
                            else -> "Joined"
                        }
                        Text("$status · ${member.userId}")
                    }
                    Text("The messaging server sees members and invitations. Only joined members can enter. People can join or leave during the call.")
                    Text("The conference server at ${java.net.URI(choice.service.sfu).host} sees your IP address and forwards end-to-end encrypted media.\n\n" +
                        "Check your microphone and camera in the lobby. The screen stays on. Locking your phone or leaving Messenger ends the call for you.")
                }
            },
            confirmButton = { Button(enabled = setup.ready(choice.video) && !setup.editing, onClick = {
                asking = null
                if (choice.service != endpoint || !repository.conferenceReviewCurrent(choice.review)) onStatus(REVIEW_CHANGED)
                else if (!setup.allowed(context,choice.video)) onStatus(CONFERENCE_VOICE_UNAVAILABLE)
                else if (unlocked()) {
                    val reviewed = choice.copy(media = setup.conferenceChoice())
                    if (granted(choice.video)) approved = reviewed
                    else { pending = reviewed; launcher.launch(permissions(choice.video)) }
                }
            }) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { asking = null }) { Text("Cancel") } })
    }
    LaunchedEffect(approved, foreground) {
        val choice = approved ?: return@LaunchedEffect
        if (!foreground) return@LaunchedEffect
        approved = null
        if (choice.service != endpoint || !repository.conferenceReviewCurrent(choice.review)) onStatus(REVIEW_CHANGED)
        else if (!choice.media.allowed(context,owner,choice.video)) onStatus(CONFERENCE_VOICE_UNAVAILABLE)
        else if (unlocked() && granted(choice.video) && callPreviewGate.stopForCall() && calls.claimGroupCall()) active = choice
        else onStatus("Unlock Messenger and finish your current call before joining.")
    }
    active?.let { choice ->
        DisposableEffect(Unit) { onDispose { calls.releaseGroupCall() } }
        ConferenceCallWindow(room, choice.video, choice, choice.media,
            open = { repository.openConference(room.id, choice.service, choice.video, choice.review) },
            available = { unlocked() && granted(choice.video) }, recentsEnabled = true) { status ->
            active = null
            if (status != null) onStatus(status)
        }
    }
}

@Composable
internal fun ConferenceCallWindow(room: MessengerRoom, video: Boolean, choice: Any, media: ConferenceMedia,
    open: suspend () -> MessengerConferenceSession, available: () -> Boolean, recentsEnabled: Boolean, finish: (String?) -> Unit) {
    val roomId = room.id
    val recents = (LocalContext.current.applicationContext as MessengerApplication).calls.recents
    var session by remember { mutableStateOf<MessengerConferenceSession?>(null) }
    val latestAvailable by rememberUpdatedState(available)
    val latestFinish by rememberUpdatedState(finish)
    LaunchedEffect(roomId, choice) {
        try {
            session = open()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            latestFinish("This conference is no longer available.")
        }
    }
    DisposableEffect(session) {
        val opened = session
        onDispose { opened?.close() }
    }
    var leave by remember { mutableStateOf(false) }
    fun leaveNow() {
        session?.requestLeave()
        leave = true
    }
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose {
            // Withdraw the key and reaction permissions before the next composition.
            session?.requestLeave()
            latestFinish(null)
        }
    }
    val opened = session
    LaunchedEffect(leave, opened) {
        if (leave) {
            opened?.requestLeave()
            kotlinx.coroutines.delay(1_500)
            latestFinish(null)
        }
    }
    Dialog(onDismissRequest = { leaveNow() },
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                val current = session
                if (current != null) {
                    val page = remember(current) {
                        MessengerConferencePage(current, video, { !leave && latestAvailable() },
                            { latestFinish("The group call could not continue.") }, media)
                    }
                    DisposableEffect(page) { onDispose { page.close() } }
                    AndroidView(factory = { context -> page.create(context).also { page.open() } }, modifier = Modifier.fillMaxWidth().weight(1f))
                    if (!leave) ConferenceTools(current, room, video, { latestAvailable() }) {
                        if (recentsEnabled) recents.connected(current.ownId, roomId)
                    }
                    LaunchedEffect(page) {
                        try {
                            current.run(page::send) { latestFinish(null) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: ConferenceAdmissionTimeout) {
                            latestFinish("The conference service did not answer. Check call services in Calls and try again.")
                        } catch (_: ConferenceAdmissionDenied) {
                            latestFinish("Couldn’t get a conference place. Check the group members and try again when a place is free.")
                        } catch (_: ConferenceJoinTimeout) {
                            latestFinish("The conference did not connect. Check your network and try joining again.")
                        } catch (_: ConferenceRosterLost) {
                            latestFinish("Lost confirmation of who’s in the call. Reconnect and join again.")
                        } catch (_: Exception) {
                            latestFinish("The group call could not continue.")
                        }
                    }
                } else Text("Opening group call…")
                TextButton(enabled = !leave, onClick = { leaveNow() }) { Text("Leave group call") }
            }
        }
    }
}
