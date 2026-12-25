package com.vellivex.messenger

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val MAX_RECORDED_VOICE_MILLIS = 590_000

// The recorder's media duration excludes paused intervals. Use only elapsed
// realtime here so changing the phone's clock cannot extend a recording.
internal class VoiceTimeline(private var mark: Long) {
    private var recorded = 0L
    var paused = false
        private set
    fun duration(now: Long) = recorded + if (paused) 0L else (now - mark).coerceAtLeast(0L)
    fun pause(now: Long) {
        check(!paused)
        recorded = duration(now)
        paused = true
    }
    fun resume(now: Long) {
        check(paused)
        mark = now
        paused = false
    }
}

// Keep the encoder's descriptor open but unlink its file immediately. Android can reclaim
// it even if the process is killed before the recorder gets a lifecycle callback.
private class VoiceCapture(private val context: Context, val effect: MessengerVoiceEffect) {
    private var recorder: MediaRecorder? = null
    private var stream: RandomAccessFile? = null
    private lateinit var clock: VoiceTimeline
    fun elapsed() = clock.duration(SystemClock.elapsedRealtime())
    fun togglePause(): Boolean {
        val active = checkNotNull(recorder)
        if (clock.paused) {
            active.resume()
            clock.resume(SystemClock.elapsedRealtime())
        } else {
            active.pause()
            clock.pause(SystemClock.elapsedRealtime())
        }
        return clock.paused
    }

    fun start() {
        val dir = File(context.cacheDir, "messenger-voice-drafts")
        check(dir.isDirectory || dir.mkdirs())
        val temp = File.createTempFile("capture-", ".m4a", dir)
        try {
            stream = RandomAccessFile(temp, "rw")
            check(temp.delete())
            @Suppress("DEPRECATION") val active = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
            recorder = active
            active.setAudioSource(MediaRecorder.AudioSource.MIC)
            if (Build.VERSION.SDK_INT >= 30) active.setPrivacySensitive(true)
            active.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            active.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            active.setAudioChannels(1)
            active.setAudioSamplingRate(24_000)
            active.setAudioEncodingBitRate(48_000)
            active.setMaxDuration(MAX_RECORDED_VOICE_MILLIS)
            active.setMaxFileSize(MAX_ATTACHMENT_BYTES.toLong())
            active.setOutputFile(checkNotNull(stream).fd)
            active.prepare()
            active.start()
            clock = VoiceTimeline(SystemClock.elapsedRealtime())
        } catch (e: Exception) { close(); throw e } finally { if (temp.exists()) temp.delete() }
    }

    fun finish(): MessengerMediaDraft {
        val active = checkNotNull(recorder)
        val source = checkNotNull(stream)
        val elapsed = elapsed()
        try {
            try { active.stop() } catch (e: RuntimeException) { if (elapsed < MAX_RECORDED_VOICE_MILLIS) throw e }
            val size = source.length()
            if (elapsed < 350 || size !in 1L..MAX_ATTACHMENT_BYTES.toLong()) throw MessengerFailure("Record a longer voice note and try again.")
            source.seek(0)
            val bytes = ByteArray(size.toInt())
            try { source.readFully(bytes) } catch (e: Exception) { bytes.fill(0); throw e }
            return MessengerMediaDraft("Voice note.m4a", "audio/mp4", bytes, voice = true,
                durationMillis = elapsed.coerceIn(1L, MAX_RECORDED_VOICE_MILLIS.toLong()))
        } finally { close() }
    }

    fun close() {
        val active = recorder
        recorder = null
        try { active?.release() } catch (_: RuntimeException) { }
        try { stream?.close() } catch (_: java.io.IOException) { }
        stream = null
    }
}

@Composable
internal fun MessengerVoiceRecorder(owner: String, current: () -> Boolean,
    onDraft: (MessengerMediaDraft) -> Unit, close: () -> Unit,
    requestPermission: () -> Unit, permissionDenied: Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var recording by remember { mutableStateOf<VoiceCapture?>(null) }
    var task by remember { mutableStateOf<Job?>(null) }
    var paused by remember(recording) { mutableStateOf(false) }
    var seconds by remember { mutableLongStateOf(0L) }
    var selected by remember(owner) { mutableStateOf<MessengerVoiceEffect?>(null) }
    var loaded by remember(owner) { mutableStateOf(false) }
    var validUntil by remember(owner) { mutableLongStateOf(0L) }
    fun allowedNow() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val allowed = allowedNow()
    fun canRecord() = lifecycle.currentState == Lifecycle.State.RESUMED && current() && allowedNow()
    fun access(): Long = try {
        val erasure = MessengerErasure(context)
        if (erasure.permitsSessionAccess()) erasure.hardenedUntil(owner) ?: 0L else 0L
    } catch (_: Exception) { 0L }
    LaunchedEffect(owner) {
        val (effect, expiry) = withContext(Dispatchers.IO) {
            val stored = try { MessengerVoiceSettings(context).read(owner, VoiceUse.Note) }
            catch (_: Exception) { null }
            stored to access()
        }
        selected = effect
        validUntil = expiry
        loaded = true
    }
    LaunchedEffect(validUntil) {
        while (validUntil > System.currentTimeMillis() / 1000L) delay(1_000)
        validUntil = 0L
    }
    var error by remember { mutableStateOf<String?>(if (permissionDenied && !allowed) "Allow microphone access in Android to record a voice note." else null) }
    fun cancel() {
        task?.cancel()
        recording?.close()
        recording = null
        close()
    }
    fun runTask(failure: String, action: suspend () -> Unit) {
        if (task != null) return
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                coroutineContext.ensureActive()
                error = failure
            } finally { if (task === coroutineContext.job) task = null }
        }
        task = next
        next.start()
    }
    fun finish() {
        val capture = recording ?: return
        val failure = if (capture.effect == MessengerVoiceEffect.Original) "The recording could not be read. Try recording again."
            else "Couldn’t apply this voice effect. The recording was discarded. Check Hardened access and try again."
        runTask(failure) {
            if (recording !== capture) return@runTask
            recording = null
            var draft: MessengerMediaDraft? = null
            var handedOff = false
            val raw = capture.finish()
            try {
                withContext(Dispatchers.IO) {
                    draft = prepareVoiceNote(raw, capture.effect, { access() > 0L }) { input, effect ->
                        transformVoiceTrack(context, input, effect)
                    }
                }
                check(canRecord())
                onDraft(checkNotNull(draft))
                handedOff = true
                draft = null
            } finally {
                if (!handedOff || capture.effect != MessengerVoiceEffect.Original) raw.bytes.fill(0)
                draft?.bytes?.fill(0)
            }
        }
    }
    DisposableEffect(owner) { onDispose { task?.cancel(); recording?.close() } }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { if (recording != null || task != null) cancel() }
    LaunchedEffect(recording) {
        val capture = recording ?: return@LaunchedEffect
        while (recording === capture) {
            if (!canRecord()) { cancel(); break }
            if (capture.effect != MessengerVoiceEffect.Original && validUntil <= System.currentTimeMillis() / 1000L) {
                capture.close()
                recording = null
                error = "Hardened access expired. The recording was discarded."
                break
            }
            seconds = capture.elapsed() / 1000
            if (seconds * 1000 >= MAX_RECORDED_VOICE_MILLIS) { finish(); break }
            delay(200)
        }
    }
    BackHandler(onBack = ::cancel)
    Column(Modifier.fillMaxSize().testTag("attachment_recording").verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Voice note", style = MaterialTheme.typography.titleLarge)
        Text(error ?: when {
            task != null -> "Preparing voice note…"
            recording != null -> "${if (paused) "Paused" else "Recording"} · ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')} · ${recording?.effect?.name}"
            else -> "Record up to 9 minutes 50 seconds. You can review your note before sending."
        })
        if (allowed && loaded && recording == null && task == null) {
            Text("Voice for this note", style = MaterialTheme.typography.titleMedium)
            for (effect in MessengerVoiceEffect.entries) {
                val enabled = effect == MessengerVoiceEffect.Original || validUntil > 0L
                Row(Modifier.fillMaxWidth().selectable(selected == effect, enabled, Role.RadioButton) {
                    selected = effect
                    error = null
                }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected == effect, onClick = null, enabled = enabled)
                    Text(effect.name, modifier = Modifier.padding(start = 10.dp))
                }
            }
            Text(when {
                selected == null -> "Choose a voice for this note. The saved choice couldn’t be read."
                validUntil == 0L && selected != MessengerVoiceEffect.Original ->
                    "The saved effect requires Hardened. Choose Original to record without it."
                validUntil == 0L -> "Pitch effects require Hardened access."
                else -> "Effects change pitch on this phone. Listeners may still recognise your voice."
            }, style = MaterialTheme.typography.bodySmall)
        }
        recording?.let { capture ->
            TextButton(onClick = {
                if (recording === capture) try {
                    paused = capture.togglePause()
                    seconds = capture.elapsed() / 1000
                } catch (_: RuntimeException) {
                    // If pause failed, never leave the microphone running behind a paused indicator.
                    capture.close()
                    recording = null
                    error = "The microphone stopped. Please try recording again."
                }
            }) { Text(if (paused) "Resume recording" else "Pause recording") }
        }
        TextButton(enabled = task == null && (!allowed || recording != null || loaded &&
            (selected == MessengerVoiceEffect.Original || selected != null && validUntil > 0L)), onClick = {
            error = null
            if (recording != null) finish()
            else if (!allowed) requestPermission()
            else selected?.let { effect ->
                runTask("The microphone is unavailable. Check microphone access and try again.") {
                    if (effect != MessengerVoiceEffect.Original) {
                        validUntil = withContext(Dispatchers.IO) { access() }
                        if (validUntil == 0L) return@runTask
                    }
                    check(selected == effect && recording == null && canRecord())
                    recording = VoiceCapture(context, effect).also { it.start() }
                    seconds = 0L
                }
            }
        }) { Text(if (recording != null) "Stop and review" else if (allowed) "Record" else "Allow microphone") }
        TextButton(onClick = ::cancel) { Text("Cancel") }
    }
}
