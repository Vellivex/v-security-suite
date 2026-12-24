// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ApprovedVideo(val draft: MessengerMediaDraft, val effect: MessengerVoiceEffect)

internal fun MessengerMediaDraft.needsVideoReview(approval: ApprovedVideo?) =
    mime.startsWith("video/") && approval?.draft !== this

private fun canChangeVideoVoice(context: Context, owner: String) =
    MessengerErasure(context).permitsSessionAccess() && MessengerHardenedAccess(context).validUntil(owner) != null

/**
 * One gate for camera recordings, Android shares, compressed clips and private group uploads.
 * The caller can only send the exact approved draft. A failed effect has no sendable output.
 */
@Composable
internal fun VideoVoiceReview(owner: String, source: MessengerMediaDraft, discard: () -> Unit,
    accept: (ApprovedVideo) -> Boolean) = key(owner, source) {
    val context = LocalContext.current.applicationContext
    val approve by rememberUpdatedState(accept)
    var loading by remember { mutableStateOf(true) }
    var eligible by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<MessengerVoiceEffect?>(null) }
    var warning by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(source) {
        try {
            val (preferred, available, silent) = withContext(Dispatchers.IO) {
                val preference = MessengerVoiceSettings(context).read(owner, VoiceUse.Video)
                val access = canChangeVideoVoice(context, owner)
                val noAudio = if (!access && preference == MessengerVoiceEffect.Original) false
                    else try { silentVideo(source.bytes) } catch (_: Exception) { false }
                Triple(preference, access, noAudio)
            }
            eligible = available
            if (silent || !available && preferred == MessengerVoiceEffect.Original) {
                if (!approve(ApprovedVideo(source, MessengerVoiceEffect.Original)))
                    warning = "This video is no longer available. Close it and choose it again."
            } else if (available) selected = preferred
            else warning = "Your saved effect needs current Hardened access. Refresh access or explicitly choose Original to keep the unchanged soundtrack."
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { warning = "Couldn’t check your saved effect. Choose Original only if you want to keep the unchanged soundtrack." }
        finally { loading = false }
    }
    val effect = selected
    var changed by remember(effect, attempt) { mutableStateOf<MessengerMediaDraft?>(null) }
    var failed by remember(effect, attempt) { mutableStateOf<String?>(null) }
    DisposableEffect(effect, attempt) { onDispose { changed?.bytes?.fill(0) } }
    LaunchedEffect(effect, attempt) {
        if (effect == null || effect == MessengerVoiceEffect.Original) return@LaunchedEffect
        var next: MessengerMediaDraft? = null
        try {
            withContext(Dispatchers.IO) {
                if (!canChangeVideoVoice(context, owner)) throw MessengerFailure("Refresh Hardened access to use this effect.")
                next = transformVideoVoice(context, source, effect)
                if (!canChangeVideoVoice(context, owner)) throw MessengerFailure("Hardened access changed. Check it and try again.")
            }
            changed = checkNotNull(next)
            next = null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            failed = if (e is MessengerFailure) e.message ?: "Couldn’t change this soundtrack."
                else "Couldn’t change this soundtrack. Try an H.264 or HEVC video with one mono or stereo AAC track."
        } finally { next?.bytes?.fill(0) }
    }

    val ready = if (effect == MessengerVoiceEffect.Original) source else changed
    BackHandler(onBack = discard)
    Column(Modifier.fillMaxSize().testTag("video_voice_review").verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Video sound", style = MaterialTheme.typography.titleLarge)
        if (loading) {
            Text("Checking video sound…")
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            Text("Choose the sound for this video. Pitch changes affect the full soundtrack and cannot guarantee anonymity.")
            if (warning.isNotEmpty()) Text(warning, color = MaterialTheme.colorScheme.error)
            for (option in MessengerVoiceEffect.entries) {
                if (eligible || option == MessengerVoiceEffect.Original) FilterChip(
                    selected = option == selected, label = { Text(option.name) },
                    onClick = { if (option != selected) { selected = option; warning = "" } })
            }
            if (failed != null) {
                Text(requireNotNull(failed), color = MaterialTheme.colorScheme.error)
                Text("Nothing has been sent. You can retry, choose another sound or discard this video.")
                OutlinedButton(onClick = { attempt++ }) { Text("Retry effect") }
            } else if (effect != null && ready == null) {
                Text("Changing sound on this phone…")
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else if (ready != null && effect != null) {
                val original = effect == MessengerVoiceEffect.Original
                Text(if (original) "This copy keeps the original soundtrack." else "Play the changed copy to check it before continuing.")
                MessengerMediaPreview(attachmentMetadata(ready.name, ready.mime, ready.bytes.size.toLong(),
                    ready.voice, ready.durationMillis), ready.bytes)
                Button(onClick = {
                    if (effect == selected && (original || changed === ready)) {
                        if (approve(ApprovedVideo(ready, effect))) changed = null
                        else warning = "This video is no longer available. Close it and choose it again."
                    }
                }) { Text(if (original) "Use original sound" else "Use changed video") }
            }
        }
        TextButton(onClick = discard) { Text("Discard video") }
    }
}
