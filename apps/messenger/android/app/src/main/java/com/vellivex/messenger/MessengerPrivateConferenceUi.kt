// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private class PrivateConferenceChoice(val invite: PrivateCallInvite, val video: Boolean,
    val service: ConferenceService, val send: Boolean, val media: ConferenceMedia) {
    override fun toString() = "PrivateConferenceChoice(redacted)"
}

@Composable
internal fun PrivateConferenceControls(state: MessengerState, repository: MatrixRepository,
    thread: PrivateRoster, onStatus: (String) -> Unit) {
    val owner = state.userId ?: return
    if (thread.paused || thread.keyConflict || thread.status != PrivateRosterStatus.Joined || owner !in thread.members ||
        thread.members.size !in 2..GROUP_MAX_MEMBERS) return
    // Losing the reviewed membership tears down the whole call, even when
    // another eligible roster of the same size replaces it.
    key(repository,owner,thread.id,thread.revision) {
        PrivateCallButtons(state,owner,repository,thread,onStatus)
    }
}

@Composable
private fun PrivateCallButtons(state: MessengerState, owner: String, repository: MatrixRepository,
    thread: PrivateRoster, onStatus: (String) -> Unit) {
    val context = LocalContext.current
    val calls = (context.applicationContext as MessengerApplication).calls
    val tasks = rememberCoroutineScope()
    val scope = remember { privateCallScope(thread.id,thread.creator,thread.members,thread.revision) }
    var checking by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<PrivateConferenceChoice?>(null) }
    var pending by remember { mutableStateOf<PrivateConferenceChoice?>(null) }
    var approved by remember { mutableStateOf<PrivateConferenceChoice?>(null) }
    var active by remember { mutableStateOf<PrivateConferenceChoice?>(null) }
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            now = System.currentTimeMillis()
        }
    }
    val existing = remember(thread.messages,now) {
        thread.messages.asReversed().asSequence().filter { it.confirmed && it.expires > now }
            .mapNotNull { PrivateCallInvite.parse(it.content) }.firstOrNull { it.fits(thread,owner,now) }
    }
    val sending = thread.messages.any { !it.confirmed && it.sender == owner && it.expires > now &&
        PrivateCallInvite.parse(it.content)?.scope == scope }
    fun unlocked() = resumed && context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        context.getSystemService(PowerManager::class.java)?.isInteractive == true
    fun permissions(video: Boolean) = if (video) arrayOf(Manifest.permission.RECORD_AUDIO,Manifest.permission.CAMERA)
        else arrayOf(Manifest.permission.RECORD_AUDIO)
    fun granted(video: Boolean) = permissions(video).all {
        ContextCompat.checkSelfPermission(context,it) == PackageManager.PERMISSION_GRANTED
    }
    fun allowed(choice: PrivateConferenceChoice): Boolean {
        val latest = repository.currentPrivateRoster(thread.id) ?: return false
        if (latest.keyConflict || latest.status != PrivateRosterStatus.Joined || latest.members != thread.members ||
            latest.revision != thread.revision || !choice.invite.current() || owner !in latest.members) return false
        return if (choice.send) owner !in latest.readOnly else choice.invite.fits(latest,owner)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val choice = pending
        pending = null
        when {
            choice == null -> Unit
            !granted(choice.video) -> onStatus("Allow microphone access for voice and camera access for video.")
            !allowed(choice) -> onStatus("The call invitation or group changed. Review the group again.")
            else -> approved = choice
        }
    }
    val online = state.connection == MessengerConnection.Synced && state.recovery == MessengerRecovery.Ready
    val ready = online && !checking && asking == null && pending == null && approved == null && active == null &&
        !sending && (existing != null || owner !in thread.readOnly)
    fun review(video: Boolean) {
        if (!ready || !unlocked()) return
        val media = conferenceMedia(context,owner,video)
        if (media == null) {
            onStatus(CONFERENCE_VOICE_UNAVAILABLE)
            return
        }
        if (!runCatching { conferenceWebViewSupported() }.getOrDefault(false)) {
            onStatus(CallOption.Unsupported.description)
            return
        }
        checking = true
        tasks.launch {
            try {
                val service = repository.privateConferenceService(owner)
                if (service == null) {
                    onStatus("Private calls are unavailable on this server. Your group remains private.")
                    return@launch
                }
                val choice = PrivateConferenceChoice(existing ?: PrivateCallInvite.create(scope,video),video,service,existing == null,media)
                if (unlocked() && allowed(choice)) asking = choice
                else onStatus("Check the group and call invitation again.")
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { onStatus("Could not check the private call service. Try again.") }
            finally { checking = false }
        }
    }
    if (sending) Text(if (thread.direct) "Sending encrypted call invitations to group members."
        else "Waiting for the host to pass on the call invitation.")
    else if (existing != null || owner !in thread.readOnly) {
        Row {
            TextButton(onClick = { review(false) },enabled = ready) {
                Text(if (existing == null) "Group voice call" else "Join with voice")
            }
            TextButton(onClick = { review(true) },enabled = ready) {
                Text(if (existing == null) "Group video call" else "Join with video")
            }
        }
        if (checking) Text("Checking private call…")
    }
    asking?.let { choice ->
        val kind = if (choice.video) "video" else "voice"
        val setup = rememberPreCall(owner, choice.video, choice, CallMediaChoice(choice.media.voice, choice.media.masked))
        AlertDialog(onDismissRequest = { asking = null }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(if (choice.send) "Invite the group to a $kind call?" else "Join by $kind?") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(thread.title + " · " + thread.members.size + " joined")
                CallMediaSetup(setup, choice.video, conference = true)
                if (choice.send) Text(if (thread.direct)
                    "Invitations use your encrypted direct chats with joined members. Check any pending connections in Members."
                    else "Only joined members receive the encrypted invitation. Delivery may wait for the host phone.")
                Text("Up to $CONFERENCE_LIMIT people can join. The invitation and call expire one hour after creation. Anyone joining checks their microphone and camera in the lobby.")
                Text("The call service sees who requests a place and their IP addresses. It receives a random call ID. The group name and membership list stay on the phones.")
                Text("Keep Messenger open and the phone unlocked. A change to group membership or permissions ends this call on your phone.")
                if (choice.service.homeserver == "https://messenger.vellivex.com") Text(callTrialNotice(conference = true))
                var expanded by remember { mutableStateOf(false) }
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide members" else "Review members") }
                if (expanded) thread.members.forEach { Text(if (it == owner) "You" else it) }
            } },
            dismissButton = { TextButton(onClick = { asking = null }) { Text("Cancel") } },
            confirmButton = { Button(enabled = setup.ready(choice.video) && !setup.editing, onClick = {
                asking = null
                if (!unlocked() || !allowed(choice)) onStatus("Check the current group before calling.")
                else if (!setup.allowed(context, choice.video)) onStatus(CONFERENCE_VOICE_UNAVAILABLE)
                else {
                    val reviewed = PrivateConferenceChoice(choice.invite, choice.video, choice.service,
                        choice.send, setup.conferenceChoice())
                    if (granted(choice.video)) approved = reviewed
                    else { pending = reviewed; launcher.launch(permissions(choice.video)) }
                }
            }) { Text(if (choice.send) "Invite and join" else "Continue") } })
    }
    // An Android permission result may arrive before the activity resumes.
    // Claim immediately before publishing. Always release on cancellation.
    LaunchedEffect(approved,resumed) {
        val choice = approved ?: return@LaunchedEffect
        if (!resumed) return@LaunchedEffect
        if (!choice.media.allowed(context,owner,choice.video)) {
            approved = null
            onStatus(CONFERENCE_VOICE_UNAVAILABLE)
            return@LaunchedEffect
        }
        if (!allowed(choice) || !unlocked() || !granted(choice.video) ||
            !callPreviewGate.stopForCall() || !calls.claimGroupCall()) {
            approved = null
            onStatus("Check the invitation, unlock Messenger and finish your current call.")
            return@LaunchedEffect
        }
        try {
            if (choice.send) {
                if (!repository.postPrivateGroup(thread.id,choice.invite.content(),choice.invite.expires,thread.revision)) {
                    onStatus("Unable to invite this group. Check its members and try again.")
                    return@LaunchedEffect
                }
                val sent = withTimeoutOrNull(8_000L) {
                    while (repository.currentPrivateRoster(thread.id)?.let { choice.invite.fits(it,owner) } != true)
                        delay(200L)
                    true
                }
                if (sent != true) {
                    onStatus("Join once the group host has confirmed your invitation.")
                    return@LaunchedEffect
                }
            }
            val latest = repository.currentPrivateRoster(thread.id)
            if (!choice.media.allowed(context,owner,choice.video)) onStatus(CONFERENCE_VOICE_UNAVAILABLE)
            else if (unlocked() && granted(choice.video) && latest != null && choice.invite.fits(latest,owner)) active = choice
            else onStatus("The group changed or the invitation expired.")
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { onStatus("This call could not be started.") }
        finally {
            if (active == null) calls.releaseGroupCall()
            approved = null
        }
    }
    active?.let { choice ->
        DisposableEffect(choice) { onDispose { calls.releaseGroupCall() } }
        // The common panel uses this local record for labels only. Keep it
        // separate from Matrix room state, call history and shared links.
        val labels = remember {
            MessengerRoom(thread.id,thread.title,null,MessengerMembership.Joined,true,true,isGroup = true,
                members = thread.members.map { MessengerGroupMember(it,MessengerMembership.Joined,false) })
        }
        ConferenceCallWindow(labels,choice.video,choice,choice.media,
            open = { repository.openPrivateConference(owner,thread.id,choice.invite,choice.service,choice.video) },
            available = { unlocked() && granted(choice.video) && choice.invite.current() }, recentsEnabled = false) { message ->
            active = null
            if (message != null) onStatus(message)
        }
    }
}
