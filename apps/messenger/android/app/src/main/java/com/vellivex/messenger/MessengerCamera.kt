@file:Suppress("DEPRECATION")

package com.vellivex.messenger

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val CLIP_DURATION = 45_000

/** Capture inside the secure window. No implicit camera intent or public media file. */
private class ChatCamera(
    private val context: Context,
    private val front: Boolean,
    private val contactScanner: Boolean,
    private val onCapture: (MessengerMediaDraft) -> Unit,
    private val onError: (String) -> Unit,
) : TextureView.SurfaceTextureListener {
    private var camera: Camera? = null
    private var recorder: MediaRecorder? = null
    private var file: RandomAccessFile? = null
    private var preview: TextureView? = null
    private var rotation = 0
    private var videoSize: Camera.Size? = null
    private var previewPending = false
    private var scanSize: Camera.Size? = null
    var automaticScan by mutableStateOf(false); private set
    var previewRatio by mutableStateOf(0.75f); private set
    var ready by mutableStateOf(false); private set
    var started by mutableLongStateOf(0L); private set

    fun attach(view: TextureView) {
        preview = view
        view.surfaceTextureListener = this
        if (view.isAvailable) view.surfaceTexture?.let { open(it) }
    }

    private fun open(texture: SurfaceTexture) {
        val view = preview ?: return
        if (camera != null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onError("Allow camera access to take a photo.")
            return
        }
        try {
            val details = Camera.CameraInfo()
            val facing = if (front) Camera.CameraInfo.CAMERA_FACING_FRONT else Camera.CameraInfo.CAMERA_FACING_BACK
            val id = (0 until Camera.getNumberOfCameras()).firstOrNull {
                Camera.getCameraInfo(it, details)
                details.facing == facing
            } ?: error("Camera unavailable")
            val active = Camera.open(id)
            camera = active
            val degrees = when (view.display?.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            rotation = (details.orientation + (if (front) degrees else -degrees) + 360) % 360
            active.setDisplayOrientation(if (front) (360 - rotation) % 360 else rotation)
            val settings = active.parameters
            val still = settings.supportedPictureSizes.filter { it.width.toLong() * it.height <= 6_000_000L }
                .maxByOrNull { it.width * it.height } ?: settings.supportedPictureSizes.minBy { it.width * it.height }
            val ratio = still.width.toFloat() / still.height
            val size = settings.supportedPreviewSizes.minBy {
                abs(it.width.toFloat() / it.height - ratio) * 10_000f + abs(it.width - 1280)
            }
            videoSize = (settings.supportedVideoSizes ?: settings.supportedPreviewSizes)
                .filter { it.width in 320..1280 && it.height in 240..720 }
                .minByOrNull { abs(it.width.toFloat() / it.height - ratio) * 2500f + abs(it.width - 960) }
            previewRatio = if (rotation % 180 == 0) size.width.toFloat() / size.height else size.height.toFloat() / size.width
            settings.setPreviewSize(size.width, size.height)
            settings.setPictureSize(still.width, still.height)
            settings.setRotation(rotation)
            settings.removeGpsData()
            settings.jpegQuality = 90
            if (settings.supportedFocusModes?.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) == true)
                settings.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            active.parameters = settings
            scanSize = size.takeIf { contactScanner && settings.previewFormat == ImageFormat.NV21 &&
                it.width in 64..1920 && it.height in 64..1920 }
            automaticScan = scanSize != null
            active.setPreviewTexture(texture)
            active.setErrorCallback { _, who ->
                if (who === camera) { closeHardware(); onError("Camera unavailable. Try again after the other app releases it.") }
            }
            active.startPreview()
            ready = true
        } catch (_: Exception) {
            closeHardware()
            onError("This camera could not start. Try another lens or choose an existing photo.")
        }
    }

    // Camera callbacks run on the thread that opened the camera (the UI thread).
    // Keep at most one frame outstanding. An old lens or a paused, cancelled or
    // manually captured preview must never deliver a result to the next screen.
    fun scanContact(scope: CoroutineScope, onCode: (String) -> Unit) {
        val active = camera ?: return
        val size = scanSize ?: return
        if (!ready || previewPending || !automaticScan || recorder != null || !scope.isActive) return
        previewPending = true
        try {
            active.setOneShotPreviewCallback { data, source ->
                if (source !== active || active !== camera || !ready || !scope.isActive || data == null) {
                    data?.fill(0)
                    if (active === camera) previewPending = false
                } else {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        val code = try { decodeContactPreview(data, size.width, size.height) }
                            finally { if (active === camera) previewPending = false }
                        if (code != null && isActive && ready && active === camera) {
                            closeHardware()
                            onCode(code)
                        }
                    }
                }
            }
        } catch (_: RuntimeException) {
            // Some devices only support still capture. The manual button stays available.
            previewPending = false
            automaticScan = false
        }
    }

    fun photo() {
        val active = camera ?: return
        if (!ready || recorder != null) return
        ready = false
        try {
            active.takePicture(null, null, Camera.PictureCallback { data, source ->
                if (active !== camera || source !== active) {
                    data?.fill(0)
                    return@PictureCallback
                }
                closeHardware()
                if (data == null || data.size !in 1..MAX_ATTACHMENT_BYTES) {
                    data?.fill(0)
                    onError("This photo is unavailable or larger than 12 MiB.")
                } else onCapture(MessengerMediaDraft("Camera photo.jpg", "image/jpeg", data))
            })
        } catch (_: RuntimeException) {
            closeHardware()
            onError("The photo could not be taken. Try again.")
        }
    }

    fun record(withSound: Boolean) {
        val active = camera ?: return
        if (!ready || recorder != null) return
        if (withSound && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            closeHardware()
            onError("Allow microphone access or record with sound off.")
            return
        }
        val size = videoSize
        if (size == null) { closeHardware(); onError("This camera cannot record a short clip."); return }
        try {
            // Unlink before writing, like the voice recorder. Closing the descriptor erases the draft.
            val tmp = File.createTempFile("camera-", ".mp4", context.cacheDir)
            try {
                file = RandomAccessFile(tmp, "rw")
                check(tmp.delete())
            } finally { if (tmp.exists()) tmp.delete() }
            val capture = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
            recorder = capture
            active.unlock()
            capture.setCamera(active)
            if (withSound) {
                capture.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                if (Build.VERSION.SDK_INT >= 30) capture.setPrivacySensitive(true)
            }
            capture.setVideoSource(MediaRecorder.VideoSource.CAMERA)
            capture.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            capture.setVideoSize(size.width, size.height)
            capture.setVideoEncodingBitRate(1_600_000)
            capture.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (withSound) {
                capture.setAudioEncodingBitRate(64_000)
                capture.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            }
            capture.setOrientationHint(rotation)
            capture.setMaxFileSize((MAX_ATTACHMENT_BYTES - 128 * 1024).toLong())
            capture.setMaxDuration(CLIP_DURATION)
            capture.setOutputFile(checkNotNull(file).fd)
            capture.setOnInfoListener { who, code, _ ->
                if (who === recorder && (code == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                        code == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED)) finish(autoStopped = true)
            }
            capture.setOnErrorListener { who, _, _ ->
                if (who === recorder) { closeHardware(); onError("The video could not be recorded.") }
            }
            capture.prepare()
            capture.start()
            started = SystemClock.elapsedRealtime()
        } catch (_: Exception) {
            closeHardware()
            onError("Video recording is unavailable. Choose a video from your phone or try another camera.")
        }
    }

    fun finish(autoStopped: Boolean = false) {
        val capture = recorder ?: return
        val stream = file ?: return
        var bytes: ByteArray? = null
        try {
            try { capture.stop() } catch (e: RuntimeException) { if (!autoStopped) throw e }
            require(stream.length() in 1L..MAX_ATTACHMENT_BYTES.toLong())
            stream.seek(0)
            val data = ByteArray(stream.length().toInt())
            bytes = data
            stream.readFully(data)
            val duration = requireNotNull(inspectMessengerMediaDuration(data, "video/mp4"))
            onCapture(MessengerMediaDraft("Camera clip.mp4", "video/mp4", data, durationMillis = duration))
            bytes = null
        } catch (_: Exception) {
            onError("The recording could not be read. Try a longer clip.")
        } finally { bytes?.fill(0); closeHardware() }
    }

    fun close() {
        preview?.surfaceTextureListener = null
        preview = null
        closeHardware()
    }
    private fun closeHardware() {
        ready = false
        previewPending = false
        automaticScan = false
        scanSize = null
        started = 0
        val capture = recorder
        recorder = null
        try { capture?.release() } catch (_: RuntimeException) {}
        try { file?.close() } catch (_: java.io.IOException) {}
        file = null
        val active = camera
        camera = null
        try { active?.stopPreview() } catch (_: RuntimeException) {}
        try { active?.release() } catch (_: RuntimeException) {}
    }
    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = open(texture)
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { closeHardware(); return true }
}

@Composable
internal fun MessengerCamera(
    onCapture: (MessengerMediaDraft) -> Unit,
    scanOnly: Boolean = false,
    onContactQr: ((String) -> Unit)? = null,
    cancel: () -> Unit,
) {
    val context = LocalContext.current
    var front by remember { mutableStateOf(false) }
    var hasCamera by remember { mutableStateOf(false) }
    var sound by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCamera = it }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { sound = it }
    val contactScanner = scanOnly && onContactQr != null
    val lens = remember(front, resumed, error, contactScanner) {
        ChatCamera(context, front, contactScanner, onCapture) { error = it }
    }
    DisposableEffect(lens) { onDispose { lens.close() } }
    val currentLens by rememberUpdatedState(lens)
    LifecycleResumeEffect(Unit) {
        hasCamera = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) sound = false
        resumed = true
        onPauseOrDispose { resumed = false; currentLens.close() }
    }
    val contactQr by rememberUpdatedState(onContactQr)
    if (contactScanner && hasCamera && resumed && lens.ready && lens.automaticScan) {
        LaunchedEffect(lens) {
            while (isActive && lens.ready && lens.automaticScan) {
                lens.scanContact(this) { value -> contactQr?.invoke(value) }
                delay(350)
            }
        }
    }
    BackHandler(onBack = cancel)
    Column(Modifier.fillMaxSize().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val started = lens.started
        var seconds by remember(started) { mutableLongStateOf(0L) }
        LaunchedEffect(started) {
            while (started > 0 && started == lens.started) {
                seconds = (SystemClock.elapsedRealtime() - started) / 1000L
                delay(250)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            when {
                !hasCamera -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (contactScanner) Text("Allow the camera to scan on this phone, or cancel to compare by hand.")
                    Button(onClick = { permission.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
                }
                error != null -> Text(error.orEmpty())
                resumed -> key(lens) {
                    AndroidView(factory = { TextureView(it).also(lens::attach) },
                        modifier = Modifier.aspectRatio(lens.previewRatio))
                }
            }
        }
        when {
            started > 0L -> Button(onClick = { lens.finish() }) { Text("Stop video · $seconds s") }
            error != null -> Row {
                TextButton(onClick = { front = !front; error = null }) { Text("Flip") }
                TextButton(onClick = { error = null }) { Text("Retry") }
            }
            hasCamera && scanOnly -> {
                Text(if (contactScanner && lens.automaticScan)
                    "Centre their code for automatic scanning, or tap Scan code. Images stay on this phone."
                else "Centre the QR code on the other phone. The image stays in memory for this check.")
                Button(enabled = lens.ready, onClick = lens::photo) { Text("Scan code") }
            }
            hasCamera -> {
                Text("Clips up to 45 seconds. ${if (sound) "Sound on" else "Sound off"}.")
                Row {
                    TextButton(onClick = { front = !front }) { Text("Flip") }
                    Button(enabled = lens.ready, onClick = lens::photo) { Text("Photo") }
                    TextButton(enabled = lens.ready, onClick = { lens.record(sound) }) { Text("Video") }
                    TextButton(onClick = { if (sound) sound = false else microphone.launch(Manifest.permission.RECORD_AUDIO) }) {
                        Text(if (sound) "Mute" else "Mic")
                    }
                }
            }
        }
        TextButton(onClick = cancel) { Text("Cancel") }
    }
}
