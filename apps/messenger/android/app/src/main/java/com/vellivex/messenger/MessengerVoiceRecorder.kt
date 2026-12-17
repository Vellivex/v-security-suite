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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.delay

internal const val MAX_RECORDED_VOICE_MILLIS = 590_000

// Keep the encoder's descriptor open but unlink its file immediately. Android can reclaim
// it even if the process is killed before the recorder gets a lifecycle callback.
private class VoiceCapture(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var stream: RandomAccessFile? = null
    var startedAt = 0L
        private set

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
            startedAt = SystemClock.elapsedRealtime()
        } catch (e: Exception) { close(); throw e } finally { if (temp.exists()) temp.delete() }
    }

    fun finish(): MessengerMediaDraft {
        val active = checkNotNull(recorder)
        val source = checkNotNull(stream)
        val elapsed = SystemClock.elapsedRealtime() - startedAt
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
internal fun MessengerVoiceRecorder(onDraft: (MessengerMediaDraft) -> Unit, close: () -> Unit,
    requestPermission: () -> Unit, permissionDenied: Boolean) {
    val context = LocalContext.current
    var recording by remember { mutableStateOf<VoiceCapture?>(null) }
    var seconds by remember { mutableLongStateOf(0L) }
    val allowed = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    var error by remember { mutableStateOf<String?>(if (permissionDenied && !allowed) "Allow microphone access in Android to record a voice note." else null) }
    fun cancel() { recording?.close(); recording = null; close() }
    fun finish() {
        val capture = recording ?: return
        recording = null
        try { onDraft(capture.finish()) } catch (_: Exception) { error = "The recording could not be read. Try recording again." }
    }
    DisposableEffect(Unit) { onDispose { recording?.close() } }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { if (recording != null) cancel() }
    LaunchedEffect(recording) {
        val capture = recording ?: return@LaunchedEffect
        while (recording === capture) {
            seconds = (SystemClock.elapsedRealtime() - capture.startedAt) / 1000
            if (seconds * 1000 >= MAX_RECORDED_VOICE_MILLIS) { finish(); break }
            delay(200)
        }
    }
    BackHandler(onBack = ::cancel)
    Column(Modifier.fillMaxSize().testTag("attachment_recording").verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Voice note", style = MaterialTheme.typography.titleLarge)
        Text(error ?: if (recording == null) "Record up to 9 minutes 50 seconds. You can review your note before sending."
            else "Recording · ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}")
        TextButton(onClick = {
            error = null
            if (recording != null) finish()
            else if (!allowed) requestPermission()
            else try { recording = VoiceCapture(context).also { it.start() }; seconds = 0L }
            catch (_: Exception) { error = "The microphone is unavailable. Check microphone access and try again." }
        }) { Text(if (recording != null) "Stop and review" else if (allowed) "Record" else "Allow microphone") }
        TextButton(onClick = ::cancel) { Text("Cancel") }
    }
}
