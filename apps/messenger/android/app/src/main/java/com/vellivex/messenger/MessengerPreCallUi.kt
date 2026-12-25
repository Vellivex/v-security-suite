// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*

/** A review never survives a new invitation, account change or lock. */
internal class PreCallReview(val owner: String, val video: Boolean, val baseline: CallMediaChoice?) {
    var media by mutableStateOf(baseline)
    val pending = baseline?.let { mutableStateOf(it) }
    var editing by mutableStateOf(false)
    var previewBusy by mutableStateOf(false)
    var hardened by mutableStateOf(false)
    fun ready(camera: Boolean, choice: CallMediaChoice? = media): Boolean =
        choice != null && baseline != null && !previewBusy &&
            callMediaMatches(video, camera, choice.forCamera(camera), baseline, baseline, hardened)

    fun allowed(context: Context, camera: Boolean, choice: CallMediaChoice? = media): Boolean =
        ready(camera, choice) && reviewedCallMediaAllowed(context, owner, video, camera,
            checkNotNull(choice).forCamera(camera), checkNotNull(baseline))

    fun conferenceChoice(): ConferenceMedia {
        val selected = checkNotNull(media).forCamera(video)
        return ConferenceMedia(selected.voice, selected.blur, checkNotNull(baseline))
    }
}

@Composable
internal fun rememberPreCall(owner: String, video: Boolean, invite: Any,
    initial: CallMediaChoice? = null): PreCallReview {
    val context = LocalContext.current.applicationContext
    val review = remember(owner, video, invite) {
        PreCallReview(owner, video, initial ?: savedCallMedia(context, owner, video))
    }
    LaunchedEffect(review) {
        val expiry = withContext(Dispatchers.IO) { MessengerHardenedAccess(context).validUntil(owner) }
        while (expiry != null && expiry > System.currentTimeMillis() / 1000) {
            review.hardened = true
            delay(1_000)
        }
        review.hardened = false
    }
    return review
}

@Composable
internal fun CallMediaSetup(review: PreCallReview, camera: Boolean, conference: Boolean = false) {
    val choice = review.media
    if (choice == null) {
        Text("Check voice and camera settings before calling.", color = CallColors.coral)
        return
    }
    val summary = "Voice · " + choice.voice.name + when {
        !review.video -> ""
        !camera -> "   ·   Camera off"
        choice.blur -> "   ·   Full blur"
        else -> "   ·   Clear picture"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (conference) Text(review.conferenceChoice().notice(camera), style = MaterialTheme.typography.titleSmall)
        else Text(summary, style = MaterialTheme.typography.titleSmall)
        OutlinedButton(onClick = { review.pending?.value = choice; review.editing = true }, enabled = !review.previewBusy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pre_call_setup")) {
            Text(when {
                review.hardened && camera -> "Preview voice and blur"
                review.hardened -> "Preview voice effects"
                camera -> "Preview voice and camera"
                else -> "Preview voice"
            })
        }
        if (!review.previewBusy && !review.ready(camera)) Text(
            "Your saved effects need Hardened access. Check access or update your settings before calling.",
            color = CallColors.coral, style = MaterialTheme.typography.bodySmall)
    }
    if (review.editing) key(review) { PreviewDialog(review, camera, conference) }
}

private enum class PreviewSound { Recording, Playing }

/** Stop both hardware routes on pause. A permission result never starts capture or answers a call. */
private class PreviewSession {
    var stage by mutableStateOf<PreviewSound?>(null)
    var sample by mutableStateOf<ShortArray?>(null)
    var camera by mutableStateOf<PreCallCamera?>(null)
    var frame by mutableStateOf<LocalCallFrame?>(null)
    var notice by mutableStateOf<String?>(null)
    var job: Job? = null

    fun stopCamera() {
        val active = camera ?: return
        camera = null
        frame = null
        active.close()
        callPreviewGate.release(this)
    }
    fun reserve(): Boolean {
        if (callPreviewGate.acquire(this, ::clear)) return true
        notice = "Another preview is active. Stop it before starting a new one."
        return false
    }
    fun clear() {
        stopCamera()
        job?.cancel()
        sample?.fill(0)
        sample = null
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PreviewDialog(review: PreCallReview, camera: Boolean, conference: Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext as MessengerApplication
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val local = remember { PreviewSession() }
    var choice by checkNotNull(review.pending)
    val busy = review.previewBusy
    val safe = review.ready(camera, choice)
    val grant = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        local.notice = if (allowed) "Permission granted. Tap preview again when ready."
            else "Permission denied. You can close the preview without starting a call."
    }
    LifecycleResumeEffect(local) { onPauseOrDispose { local.clear() } }
    fun live(): Boolean = lifecycle.currentState == Lifecycle.State.RESUMED &&
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        app.repository.state.value.userId == review.owner && !app.emergency.phase().blocksMessenger &&
        app.calls.current == null && !app.calls.groupCallActive
    fun allowed(permission: String): Boolean {
        local.notice = null
        if (!live() || !review.allowed(context, camera, choice)) {
            local.notice = "Check your account and settings before previewing."
            return false
        }
        if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) return true
        grant.launch(permission)
        return false
    }
    fun sound(record: Boolean) {
        if (review.previewBusy || !allowed(Manifest.permission.RECORD_AUDIO)) return
        local.stopCamera()
        val pcm = if (record) ShortArray(PREVIEW_SAMPLE_COUNT) else local.sample ?: return
        if (!local.reserve()) return
        if (record) { local.sample?.fill(0); local.sample = null }
        val voice = choice.voice
        review.previewBusy = true
        local.stage = if (record) PreviewSound.Recording else PreviewSound.Playing
        local.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (record) {
                    recordCallSample(pcm)
                    ensureActive()
                    if (live()) local.sample = pcm
                } else playCallSample(pcm,voice)
            } catch (_: TimeoutCancellationException) { local.notice = "Preview timed out. Try again." }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { local.notice = "Couldn’t preview this voice. No call was started." }
            finally {
                if (record && local.sample !== pcm) pcm.fill(0)
                callPreviewGate.release(local)
                local.stage = null
                review.previewBusy = false
            }
        }
    }
    fun toggleCamera() {
        if (local.camera != null) { local.stopCamera(); return }
        if (review.previewBusy || !allowed(Manifest.permission.CAMERA)) return
        val preview = PreCallCamera(view.display?.rotation ?: 0, choice.blur, app.alertPreferences.reduceCallVideo,
            frame = { local.frame = it }, failed = {
                local.stopCamera()
                local.notice = "Couldn’t preview the front camera. Check camera access and try again."
            })
        if (!local.reserve()) return
        local.camera = preview
        preview.start()
    }
    fun finish(apply: Boolean) {
        if (apply && !review.ready(camera, choice)) return
        local.clear()
        if (apply) review.media = choice
        review.editing = false
    }
    LaunchedEffect(review.hardened) {
        if (!review.hardened && choice.needsHardened(camera)) local.clear()
    }
    CallStage(title = if (camera) "Voice and camera" else "Voice preview", video = camera,
        onDismiss = { finish(false) }, modifier = Modifier.testTag("pre_call_editor"), controls = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { finish(false) }) { Text("Cancel") }
                Button(enabled = safe, onClick = { finish(true) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pre_call_apply")) {
                    Text("Use for this call")
                }
            }
        }) {
        Text("Only on this phone. Previewing won’t call or answer anyone. Your usual settings stay the same.",
            style = MaterialTheme.typography.bodyMedium, color = CallColors.muted)
        if (camera) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(CallColors.panel).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Front camera", Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold)
            if (review.hardened) {
                FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (blur in listOf(false,true)) {
                        PreviewChoice(if (blur) "Full blur" else "Clear picture", blur == choice.blur, !busy) {
                            if (choice.blur != blur) { local.stopCamera(); choice = choice.copy(blur = blur) }
                        }
                    }
                }
                Text(if (conference) "The whole picture stays blurred if you choose Full blur."
                    else "Full blur covers the whole picture first. Adjust the mask during the call.",
                    style = MaterialTheme.typography.bodySmall)
            } else Text(if (choice.blur) "Your saved blur needs Hardened." else "Clear picture. Hardened adds blur.")
            val picture = local.frame
            if (picture != null) Image(picture.image.asImageBitmap(),
                if (choice.blur) "Blurred local camera preview" else "Local camera preview",
                Modifier.heightIn(max = 200.dp).widthIn(max = 300.dp).aspectRatio(picture.aspect)
                    .testTag("pre_call_frame"),
                contentScale = ContentScale.FillBounds, filterQuality = FilterQuality.Medium)
            if (picture != null) Text("Framing can vary with the camera and connection.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = ::toggleCamera, enabled = safe || local.camera != null,
                modifier = Modifier.fillMaxWidth().testTag("pre_call_camera")) {
                Text(if (local.camera != null) "Stop camera preview" else "Preview camera")
            }
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(CallColors.panel).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Voice", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (review.hardened) {
                FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (effect in MessengerVoiceEffect.entries) {
                        PreviewChoice(effect.name, effect == choice.voice, !busy) { choice = choice.copy(voice = effect) }
                    }
                }
                Text("Effects change pitch. People may still recognise your voice.", style = MaterialTheme.typography.bodySmall)
            } else Text(if (choice.voice == MessengerVoiceEffect.Original)
                "Original voice. Hardened adds voice effects." else "Your saved voice needs Hardened.")
            val stage = local.stage
            if (stage != null) {
                Text(if (stage == PreviewSound.Recording) "Recording a sample…" else "Playing your sample…",
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                TextButton(onClick = { local.job?.cancel() }) { Text("Stop preview") }
            } else {
                OutlinedButton(enabled = safe, onClick = { sound(true) },
                    modifier = Modifier.fillMaxWidth().testTag("pre_call_record")) {
                    Text(if (local.sample == null) "Record 3 seconds" else "Record again")
                }
                if (local.sample != null) {
                    Text("Plays through your current audio output. Use headphones for privacy.",
                        style = MaterialTheme.typography.bodySmall)
                    Button(enabled = safe, onClick = { sound(false) },
                        modifier = Modifier.fillMaxWidth().testTag("pre_call_play")) { Text("Play sample") }
                }
            }
        }
        if (!safe && !busy) Text("Check the selected effects and Hardened access before continuing.", color = CallColors.coral)
        local.notice?.let { Text(it, color = CallColors.sky, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun PreviewChoice(label: String, selected: Boolean, enabled: Boolean, action: () -> Unit) {
    Row(Modifier.heightIn(min = 48.dp).selectable(selected, enabled, Role.RadioButton, onClick = action)
        .padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, enabled = enabled, onClick = null)
        Text(label, Modifier.padding(start = 6.dp))
    }
}
