package com.vellivex.messenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

private const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC
private const val AAC = MediaFormat.MIMETYPE_AUDIO_AAC
private const val FLEXIBLE = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
private const val ENCODER_WAIT_US = 10_000L
private const val UNSUPPORTED = "Choose a readable, standard-colour video up to 5 minutes and 256 MiB."

private class ClipLimit : Exception()
private class ClipBudget(val job: Job, millis: Long) {
    private val end = SystemClock.elapsedRealtime() + millis
    fun check() {
        job.ensureActive()
        if (SystemClock.elapsedRealtime() >= end) throw MessengerFailure("Compression took too long. Try a shorter clip.")
    }
}

// Read only a bounded, seekable portion of the provider's descriptor. Never
// resolve a filesystem path or make a second copy of the original recording.
internal interface ClipSource {
    val length: Long
    fun extractor(): MediaExtractor
}

internal class ClipInput(val fd: FileDescriptor, val offset: Long, override val length: Long) : ClipSource {
    init {
        require(length in (MAX_ATTACHMENT_BYTES + 1L)..MAX_CLIP_INPUT && offset in 0..(Long.MAX_VALUE - length))
    }
    override fun extractor(): MediaExtractor {
        val value = MediaExtractor()
        try {
            value.setDataSource(fd, offset, length)
            return value
        } catch (e: Exception) {
            value.release()
            throw e
        }
    }
}

// A redaction starts from the exact reviewed bytes, including any already
// processed soundtrack. Never reopen a URI or reread an earlier selection.
private class ReviewedClip(private val bytes: ByteArray) : ClipSource {
    override val length = bytes.size.toLong()
    init { require(length in 1..MAX_ATTACHMENT_BYTES.toLong()) }
    override fun extractor(): MediaExtractor {
        val reader = MediaExtractor()
        try {
            reader.setDataSource(VoiceTrackSource(bytes))
            return reader
        } catch (e: Exception) { reader.release(); throw e }
    }
}

private inline fun <T> withClip(context: Context, uri: Uri, action: (ClipInput) -> T): T {
    require(uri.scheme == "content")
    val asset = context.contentResolver.openAssetFileDescriptor(uri, "r") ?: throw MessengerFailure(UNSUPPORTED)
    return asset.use {
        val length = it.length
        val fileSize = it.parcelFileDescriptor.statSize
        require(fileSize > 0 && length > 0 && it.startOffset in 0..(fileSize - length))
        action(ClipInput(it.fileDescriptor, it.startOffset, length))
    }
}

// The caller runs this preparation on IO only after the destination has been
// chosen. Small videos keep using the ordinary attachment path unchanged.
internal suspend fun largeClip(context: Context, uri: Uri, pick: MessengerPick): ClipInfo? {
    if (pick != MessengerPick.Video && pick != MessengerPick.File) return null
    val resolver = context.contentResolver
    if (!safeMediaMime(resolver.getType(uri)).startsWith("video/")) return null
    val declared = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
        val index = it.getColumnIndex(OpenableColumns.SIZE)
        if (it.moveToFirst() && index >= 0 && !it.isNull(index)) it.getLong(index) else null
    }
    if (declared != null && declared in 1..MAX_ATTACHMENT_BYTES.toLong()) return null
    if (declared != null && declared > MAX_CLIP_INPUT) throw MessengerFailure(UNSUPPORTED)
    return try {
        // Some document providers omit the size column even for local files.
        // Keep unknown-size pipes on the bounded regular attachment reader.
        val asset = resolver.openAssetFileDescriptor(uri, "r") ?: return null
        asset.use {
            val length = it.length
            if (length <= MAX_ATTACHMENT_BYTES) return null
            val fileSize = it.parcelFileDescriptor.statSize
            require(fileSize > 0 && it.startOffset in 0..(fileSize - length))
            inspectClip(ClipInput(it.fileDescriptor, it.startOffset, length))
        }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { throw MessengerFailure(UNSUPPORTED) }
}

internal suspend fun prepareClip(context: Context, uri: Uri, expected: ClipInfo, sound: Boolean,
    progress: (Int) -> Unit): MessengerMediaDraft = try {
    withClip(context, uri) { compressClip(context, it, expected, sound, progress) }
} catch (e: CancellationException) { throw e }
catch (e: MessengerFailure) { throw e }
catch (_: Exception) {
    throw MessengerFailure("This phone couldn’t compress that video. Try a shorter, standard-colour MP4.")
}

private fun MediaFormat.intOr(key: String, fallback: Int) = if (containsKey(key)) getInteger(key) else fallback

internal fun MediaExtractor.track(prefix: String): Int? {
    require(trackCount in 1..8)
    val tracks = (0 until trackCount).filter { getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true }
    // Never silently select just one of several soundtracks or camera angles.
    require(tracks.size <= 1)
    return tracks.singleOrNull()
}

internal fun MediaExtractor.readClear(buffer: ByteBuffer): Int {
    buffer.clear()
    require(sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0)
    val size = readSampleData(buffer, 0)
    require(size in 1..buffer.capacity())
    return size
}

private fun audioBytes(input: ClipSource, budget: ClipBudget): Int? {
    val reader = input.extractor()
    try {
        val index = reader.track("audio/") ?: return null
        val format = reader.getTrackFormat(index)
        if (format.getString(MediaFormat.KEY_MIME) != AAC || format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) !in 1..2 ||
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE) !in 8_000..48_000 ||
            format.intOr(MediaFormat.KEY_IS_ADTS, 0) != 0 || (format.getByteBuffer("csd-0")?.remaining() ?: 0) !in 2..64) return -1
        reader.selectTrack(index)
        val packet = ByteBuffer.allocateDirect(64 * 1024)
        var bytes = 0
        var samples = 0
        while (reader.sampleTrackIndex >= 0) {
            budget.check()
            if (++samples > MAX_CLIP_SAMPLES || reader.sampleTime !in 0..MAX_CLIP_US) return -1
            bytes += reader.readClear(packet)
            if (bytes > MAX_CLIP_AUDIO) return -1
            if (!reader.advance()) break
        }
        return bytes.takeIf { it > 0 } ?: -1
    } finally { reader.release() }
}

internal suspend fun inspectClip(input: ClipInput): ClipInfo = inspectClip(input, ClipBudget(currentCoroutineContext().job, 20_000L))

private fun inspectClip(input: ClipSource, budget: ClipBudget): ClipInfo {
    budget.check()
    val reader = input.extractor()
    try {
        val video = reader.getTrackFormat(requireNotNull(reader.track("video/")))
        require(video.getString(MediaFormat.KEY_MIME) in setOf(AVC, MediaFormat.MIMETYPE_VIDEO_HEVC,
            MediaFormat.MIMETYPE_VIDEO_VP8, MediaFormat.MIMETYPE_VIDEO_VP9, MediaFormat.MIMETYPE_VIDEO_MPEG4))
        require(video.intOr(MediaFormat.KEY_COLOR_TRANSFER, 0) !in
            setOf(MediaFormat.COLOR_TRANSFER_HLG, MediaFormat.COLOR_TRANSFER_ST2084))
        require(video.intOr(MediaFormat.KEY_MAX_INPUT_SIZE, 0) in 0..(24 * 1024 * 1024))
        val fps = try { video.intOr(MediaFormat.KEY_FRAME_RATE, 30) }
        catch (_: ClassCastException) { video.getFloat(MediaFormat.KEY_FRAME_RATE).roundToInt() }
        return ClipInfo(input.length, video.getLong(MediaFormat.KEY_DURATION), video.getInteger(MediaFormat.KEY_WIDTH),
            video.getInteger(MediaFormat.KEY_HEIGHT), video.intOr(MediaFormat.KEY_ROTATION, 0),
            fps, audioBytes(input, budget), reviewed = input is ReviewedClip)
    } finally { reader.release() }
}

// All output is written through an open file descriptor. Remove the empty
// directory entry before giving the muxer the descriptor. Closing or process
// death releases the private inode even if the operation was interrupted.
internal inline fun <T> withPrivateOutput(context: Context, action: (RandomAccessFile) -> T): T {
    val empty = File.createTempFile("clip-", ".tmp", context.cacheDir)
    try {
        return RandomAccessFile(empty, "rw").use {
            check(empty.delete())
            action(it)
        }
    } finally { if (empty.exists()) empty.delete() }
}

internal suspend fun compressClip(context: Context, input: ClipInput, expected: ClipInfo, sound: Boolean,
    progress: (Int) -> Unit = {}): MessengerMediaDraft =
    prepareVideoOutput(context, input, expected, sound, emptyList(), progress)

internal suspend fun inspectMaskVideo(draft: MessengerMediaDraft): ClipInfo {
    require(draft.mime.startsWith("video/") && !draft.voice)
    val info = inspectClip(ReviewedClip(draft.bytes), ClipBudget(currentCoroutineContext().job, 20_000L))
    require(info.audioBytes == null || info.canKeepSound)
    return info
}

internal suspend fun redactVideo(context: Context, source: MessengerMediaDraft, info: ClipInfo,
    regions: List<VideoMask>, progress: (Int) -> Unit = {}): MessengerMediaDraft {
    require(source.mime.startsWith("video/") && !source.voice && info.reviewed &&
        regions.size in 1..MAX_VIDEO_MASKS && (info.audioBytes == null || info.canKeepSound))
    return prepareVideoOutput(context, ReviewedClip(source.bytes), info, info.canKeepSound, regions.toList(), progress)
}

private suspend fun prepareVideoOutput(context: Context, input: ClipSource, expected: ClipInfo, sound: Boolean,
    regions: List<VideoMask>, progress: (Int) -> Unit): MessengerMediaDraft {
    check(expected.reviewed == regions.isNotEmpty())
    val budget = ClipBudget(currentCoroutineContext().job, 180_000L)
    if (inspectClip(input, budget) != expected) throw MessengerFailure("The video changed. Choose it again.")
    for (smaller in listOf(false, true)) {
        val plan = expected.plan(sound, smaller)
        try {
            return withPrivateOutput(context) { file ->
                encodeClip(input, file.fd, expected, plan, budget, regions) { percent ->
                    progress(if (smaller) 100 + percent else percent)
                }
                budget.check()
                if (file.length() !in 1..MAX_ATTACHMENT_BYTES.toLong()) throw ClipLimit()
                val bytes = ByteArray(file.length().toInt())
                try {
                    file.seek(0)
                    file.readFully(bytes)
                    val duration = requireNotNull(inspectMessengerMediaDuration(bytes, "video/mp4"))
                    // A codec which silently dropped the end must never supply a draft.
                    check(abs(duration * 1000L - expected.durationUs) <= 1_000_000L)
                    budget.check()
                    MessengerMediaDraft(if (regions.isEmpty()) "Video.mp4" else "Edited video.mp4",
                        "video/mp4", bytes, durationMillis = duration)
                } catch (e: Exception) { bytes.fill(0); throw e }
            }
        } catch (_: ClipLimit) {
            if (smaller) throw MessengerFailure("The copy is still above 12 MiB. Try a shorter clip or remove its sound.")
        }
    }
    throw MessengerFailure("Couldn’t prepare the video.")
}

internal fun MediaFormat.audioOutput(): MediaFormat {
    require(getString(MediaFormat.KEY_MIME) == AAC)
    // Copy only the AAC decoder configuration, never location, tags, names,
    // any additional timed metadata tracks or the original container.
    return MediaFormat.createAudioFormat(AAC, getInteger(MediaFormat.KEY_SAMPLE_RATE), getInteger(MediaFormat.KEY_CHANNEL_COUNT)).also {
        val config = requireNotNull(getByteBuffer("csd-0"))
        require(config.remaining() in 2..64)
        it.setByteBuffer("csd-0", config)
    }
}

private class ClipWriter(private val muxer: MediaMuxer, private val audio: MediaExtractor?, private val info: ClipInfo,
    private val budget: ClipBudget) {
    private val packet = ByteBuffer.allocateDirect(64 * 1024)
    private val audioInfo = MediaCodec.BufferInfo()
    private var videoTrack = -1
    private var audioTrack = -1
    private var dataSize = 0L
    private var audioSize = 0
    private var audioSamples = 0
    private var lastVideo = -1L
    private var lastAudio = -1L

    fun start(format: MediaFormat) {
        check(videoTrack == -1)
        muxer.setOrientationHint(info.rotation)
        videoTrack = muxer.addTrack(format)
        if (audio != null) {
            val index = requireNotNull(audio.track("audio/"))
            audioTrack = muxer.addTrack(audio.getTrackFormat(index).audioOutput())
            audio.selectTrack(index)
        }
        muxer.start()
    }

    private fun write(track: Int, data: ByteBuffer, sample: MediaCodec.BufferInfo) {
        budget.check()
        dataSize += sample.size
        if (dataSize > MAX_ATTACHMENT_BYTES) throw ClipLimit()
        muxer.writeSampleData(track, data, sample)
    }

    private fun soundUntil(throughUs: Long) {
        val reader = audio ?: return
        while (reader.sampleTrackIndex >= 0 && reader.sampleTime <= throughUs) {
            val time = reader.sampleTime
            require(time in 0..MAX_CLIP_US && time > lastAudio && ++audioSamples <= MAX_CLIP_SAMPLES)
            lastAudio = time
            val size = reader.readClear(packet)
            audioSize += size
            check(audioSize <= MAX_CLIP_AUDIO)
            audioInfo.set(0, size, time, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            write(audioTrack, packet, audioInfo)
            if (!reader.advance()) break
        }
    }

    fun video(data: ByteBuffer, sample: MediaCodec.BufferInfo) {
        val time = sample.presentationTimeUs
        check(videoTrack >= 0 && time in 0..MAX_CLIP_US && time > lastVideo)
        if (lastVideo < 0) check(time < 1_000_000L && sample.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
        soundUntil(time)
        write(videoTrack, data, sample)
        lastVideo = time
    }

    fun finish() {
        check(lastVideo >= 0 && abs(lastVideo - info.durationUs) <= 1_000_000L)
        soundUntil(MAX_CLIP_US)
        check(audio == null || (audioSize == info.audioBytes && audio.sampleTrackIndex < 0))
        muxer.stop()
    }
}

private inline fun MediaCodec.running(format: MediaFormat, encode: Boolean, action: (MediaCodec) -> Unit) {
    try {
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, FLEXIBLE)
        configure(format, null, null, if (encode) MediaCodec.CONFIGURE_FLAG_ENCODE else 0)
        start()
        action(this)
    } finally { runCatching { release() } }
}

private fun encodeClip(input: ClipSource, fd: FileDescriptor, info: ClipInfo, plan: ClipPlan,
    budget: ClipBudget, regions: List<VideoMask>, progress: (Int) -> Unit) {
    val video = input.extractor()
    var audio: MediaExtractor? = null
    try {
        if (plan.sound) audio = input.extractor()
        val track = requireNotNull(video.track("video/"))
        val source = video.getTrackFormat(track)
        video.selectTrack(track)
        // Scale raw, unrotated YUV. The muxer writes the orientation exactly once.
        source.setInteger(MediaFormat.KEY_ROTATION, 0)
        val output = MediaFormat.createVideoFormat(AVC, plan.width, plan.height).apply {
            setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
            setInteger(MediaFormat.KEY_BIT_RATE, plan.bitrate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (android.os.Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val writer = ClipWriter(muxer, audio, info, budget)
            MediaCodec.createEncoderByType(AVC).running(output, true) { encoder ->
                MediaCodec.createDecoderByType(requireNotNull(source.getString(MediaFormat.KEY_MIME))).running(source, false) { decoder ->
                    transcode(video, decoder, encoder, writer, info, plan, budget, regions, progress)
                }
            }
            writer.finish()
        } finally { runCatching { muxer.release() } }
    } finally {
        runCatching { audio?.release() }
        video.release()
    }
}

private inline fun decodedFrames(video: MediaExtractor, decoder: MediaCodec, info: ClipInfo,
    budget: ClipBudget, consume: (Int, Long) -> Boolean) {
    val decoded = MediaCodec.BufferInfo()
    var eof = false
    var samples = 0
    while (true) {
        budget.check()
        val input = if (eof) -1 else decoder.dequeueInputBuffer(0L)
        if (input >= 0) {
            if (video.sampleTrackIndex < 0) {
                decoder.queueInputBuffer(input, 0, 0, info.durationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                eof = true
            } else {
                require(++samples <= MAX_CLIP_SAMPLES)
                val pts = video.sampleTime
                require(pts in 0..MAX_CLIP_US)
                val size = video.readClear(requireNotNull(decoder.getInputBuffer(input)))
                decoder.queueInputBuffer(input, 0, size, pts, 0)
                video.advance()
            }
        }
        val index = decoder.dequeueOutputBuffer(decoded, if (input >= 0) 0L else ENCODER_WAIT_US)
        if (index < 0) continue
        try {
            if (decoded.size > 0 && decoded.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val time = decoded.presentationTimeUs
                require(time in 0..MAX_CLIP_US)
                if (!consume(index, time)) return
            }
        } finally { decoder.releaseOutputBuffer(index, false) }
        if (decoded.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
    }
}

private fun transcode(video: MediaExtractor, decoder: MediaCodec, encoder: MediaCodec, writer: ClipWriter,
    info: ClipInfo, plan: ClipPlan, budget: ClipBudget, regions: List<VideoMask>, progress: (Int) -> Unit) {
    val encoded = MediaCodec.BufferInfo()
    val cadence = ClipCadence(plan.fps)
    val scaler = ClipScaler(plan, info, regions)
    var finished = false
    var frames = 0
    var last = -1L
    var reported = -1

    fun drain(wait: Long) {
        budget.check()
        val index = encoder.dequeueOutputBuffer(encoded, wait)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) writer.start(encoder.outputFormat)
        if (index < 0) return
        try {
            if (encoded.size > 0 && encoded.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                writer.video(requireNotNull(encoder.getOutputBuffer(index)), encoded)
            }
            if (encoded.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) finished = true
        } finally { encoder.releaseOutputBuffer(index, false) }
    }

    fun availableInput(): Int {
        while (true) {
            budget.check()
            check(!finished)
            val index = encoder.dequeueInputBuffer(0L)
            if (index >= 0) return index
            drain(ENCODER_WAIT_US)
        }
    }

    try {
        decodedFrames(video, decoder, info, budget) { index, time ->
            drain(0L)
            if (cadence.take(time)) {
                check(++frames <= MAX_CLIP_SAMPLES && time > last)
                val target = availableInput()
                val image = requireNotNull(decoder.getOutputImage(index))
                // Only the processed planes reach the encoder, never the
                // source frames, thumbnails, tags, or a selectable mask track.
                scaler.load(image)
                scaler.write(requireNotNull(encoder.getInputImage(target)))
                encoder.queueInputBuffer(target, 0, plan.width * plan.height * 3 / 2, time, 0)
                last = time
                val percent = minOf(99, (100 * time / info.durationUs).toInt())
                if (percent > reported) { reported = percent; progress(percent) }
            }
            true
        }
        check(frames > 0)
        encoder.queueInputBuffer(availableInput(), 0, 0, info.durationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        while (!finished) drain(ENCODER_WAIT_US)
    } finally { scaler.clear() }
}

// The preview uses the same unrotated decoder, crop, scaling, masking
// and orientation as the export. No system thumbnails are read or written.
internal suspend fun maskVideoFrame(draft: MessengerMediaDraft, info: ClipInfo,
    regions: List<VideoMask>, seekUs: Long): Bitmap {
    require(info.reviewed && draft.bytes.size.toLong() == info.size && seekUs in 0..info.durationUs)
    require(seekUs == 0L || regions.none { it.movement == MaskMovement.Follow })
    val budget = ClipBudget(currentCoroutineContext().job, 20_000L)
    val scaler = ClipScaler(info.plan(info.canKeepSound), info, regions)
    val reader = ReviewedClip(draft.bytes).extractor()
    try {
        val track = requireNotNull(reader.track("video/"))
        val format = reader.getTrackFormat(track)
        require(format.getInteger(MediaFormat.KEY_WIDTH) == info.width &&
            format.getInteger(MediaFormat.KEY_HEIGHT) == info.height &&
            format.intOr(MediaFormat.KEY_ROTATION, 0) == info.rotation)
        reader.selectTrack(track)
        if (seekUs > 0) reader.seekTo(minOf(seekUs, info.durationUs - 1), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        format.setInteger(MediaFormat.KEY_ROTATION, 0)
        var loaded = false
        MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME))).running(format, false) { decoder ->
            decodedFrames(reader, decoder, info, budget) { index, time ->
                if (time >= seekUs || seekUs - time <= 1_000_000L) {
                    scaler.load(requireNotNull(decoder.getOutputImage(index)))
                    loaded = true
                }
                time < seekUs
            }
        }
        budget.check()
        check(loaded)
        return scaler.preview()
    } finally {
        scaler.clear()
        reader.release()
    }
}

// One reusable scaled YUV frame, with at most 960 pixels per edge. Both
// flexible planar and interleaved chroma buffers can include row padding.
private class ClipScaler(plan: ClipPlan, private val info: ClipInfo, regions: List<VideoMask>) {
    private val width = plan.width
    private val height = plan.height
    private val row = ByteArray(8192)
    private val offsets = IntArray(width)
    private val data = Array(3) { ByteArray(width * height / if (it == 0) 1 else 4) }
    private val uprightW = if (info.rotation % 180 == 0) width else height
    private val uprightH = if (info.rotation % 180 == 0) height else width
    private val edge = maxOf(uprightW, uprightH, TRACKING_EDGE)
    private val smallW = 2 * (TRACKING_EDGE * uprightW / (2 * edge))
    private val smallH = 2 * (TRACKING_EDGE * uprightH / (2 * edge))
    private val moving = if (regions.any { it.movement != MaskMovement.Fixed })
        MovingVideoMasks(smallW, smallH, regions) else null
    private val sample = if (moving != null) ByteArray(smallW * smallH) else null
    private val luma = if (regions.isEmpty() || moving != null) null else VideoPlaneMasks(width, height, info.rotation, regions, false)
    private val chroma = if (regions.isEmpty() || moving != null) null else VideoPlaneMasks(width / 2, height / 2, info.rotation, regions, true)

    // Sample the very frame that reaches the encoder, before mutating any plane.
    private fun applyMasks() {
        val dynamic = moving?.let { tracker ->
            val frame = checkNotNull(sample)
            try {
                for (y in 0 until smallH) {
                    val v = (2 * y + 1) * uprightH / (2 * smallH)
                    for (x in 0 until smallW) {
                        val u = (2 * x + 1) * uprightW / (2 * smallW)
                        val index = when (info.rotation) {
                            0 -> v * width + u
                            90 -> (height - 1 - u) * width + v
                            180 -> (height - 1 - v) * width + (width - 1 - u)
                            270 -> u * width + (width - 1 - v)
                            else -> error("Unknown video rotation")
                        }
                        frame[y * smallW + x] = data[0][index]
                    }
                }
                tracker.next(frame)
            } finally { frame.fill(0) }
        }
        val y = dynamic?.let { VideoPlaneMasks(width, height, info.rotation, it, false) } ?: luma
        val uv = dynamic?.let { VideoPlaneMasks(width / 2, height / 2, info.rotation, it, true) } ?: chroma
        check(moving == null || (y != null && uv != null))
        y?.apply(data[0])
        uv?.apply(data[1])
        uv?.apply(data[2])
    }

    fun load(source: Image) {
        require(source.format == ImageFormat.YUV_420_888)
        val crop = source.cropRect
        require(crop.width() in 96..4096 && crop.height() in 96..4096)
        require(crop.width().toLong() * crop.height() <= 8_900_000L)
        if (info.reviewed) require(crop.width() == info.width && crop.height() == info.height &&
            crop.left % 2 == 0 && crop.top % 2 == 0)
        for (plane in 0..2) {
            val step = if (plane == 0) 1 else 2
            val src = source.planes[plane]
            val w = width / step
            val h = height / step
            val sw = crop.width() / step
            val sh = crop.height() / step
            val buffer = src.buffer
            val dx = src.pixelStride
            require(dx in 1..2)
            val count = (sw - 1) * dx + 1
            val start = buffer.position() + crop.top / step * src.rowStride + crop.left / step * dx
            val output = data[plane]
            for (x in 0 until w) offsets[x] = ((2 * x + 1) * sw / (2 * w)) * dx
            for (y in 0 until h) {
                val sy = (2 * y + 1) * sh / (2 * h)
                buffer.position(start + sy * src.rowStride)
                buffer.get(row, 0, count)
                var index = y * w
                for (x in 0 until w) output[index++] = row[offsets[x]]
            }
        }
        applyMasks()
    }

    fun write(target: Image) {
        require(target.format == ImageFormat.YUV_420_888 && target.width == width && target.height == height)
        for (plane in 0..2) {
            val step = if (plane == 0) 1 else 2
            val dst = target.planes[plane]
            val w = width / step
            val h = height / step
            val out = dst.buffer
            val ox = dst.pixelStride
            require(ox in 1..2)
            val base = out.position()
            val pixels = data[plane]
            for (y in 0 until h) {
                val line = base + y * dst.rowStride
                if (ox == 1) {
                    out.position(line)
                    out.put(pixels, y * w, w)
                } else {
                    for (x in 0 until w) out.put(line + x * ox, pixels[y * w + x])
                }
            }
        }
    }

    fun preview(): Bitmap {
        val turn = info.rotation
        val w = if (turn % 180 == 0) width else height
        val h = if (turn % 180 == 0) height else width
        val pixels = IntArray(w * h)
        try {
            for (y in 0 until height) for (x in 0 until width) {
                val chromaIndex = y / 2 * (width / 2) + x / 2
                val luminance = 298 * ((data[0][y * width + x].toInt() and 255) - 16) + 128
                val u = (data[1][chromaIndex].toInt() and 255) - 128
                val v = (data[2][chromaIndex].toInt() and 255) - 128
                val red = ((luminance + 409 * v) shr 8).coerceIn(0, 255)
                val green = ((luminance - 100 * u - 208 * v) shr 8).coerceIn(0, 255)
                val blue = ((luminance + 516 * u) shr 8).coerceIn(0, 255)
                val index = when (turn) {
                    0 -> y * w + x
                    90 -> x * w + (w - 1 - y)
                    180 -> (h - 1 - y) * w + (w - 1 - x)
                    270 -> (h - 1 - x) * w + y
                    else -> error("Unknown video orientation")
                }
                pixels[index] = -0x1000000 or (red shl 16) or (green shl 8) or blue
            }
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                it.setPixels(pixels, 0, w, 0, 0, w, h)
            }
        } finally { pixels.fill(0) }
    }

    fun clear() {
        row.fill(0)
        data.forEach { it.fill(0) }
        moving?.close()
    }
}
