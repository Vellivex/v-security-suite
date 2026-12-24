// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private inline fun <T> videoSource(bytes: ByteArray, use: (MediaExtractor) -> T): T {
    require(bytes.size in 1..MAX_ATTACHMENT_BYTES)
    return VoiceTrackSource(bytes).use { source ->
        val reader = MediaExtractor()
        try {
            reader.setDataSource(source)
            use(reader)
        } finally { reader.release() }
    }
}

// Only an unambiguous video-only file may bypass a saved non-original voice preference.
internal fun silentVideo(bytes: ByteArray): Boolean = videoSource(bytes) {
    it.trackCount == 1 && it.track("video/") == 0
}

private fun MediaFormat.pictureTrack(): MediaFormat {
    val mime = requireNotNull(getString(MediaFormat.KEY_MIME))
    require(mime == MediaFormat.MIMETYPE_VIDEO_AVC || mime == MediaFormat.MIMETYPE_VIDEO_HEVC)
    val width = getInteger(MediaFormat.KEY_WIDTH)
    val height = getInteger(MediaFormat.KEY_HEIGHT)
    require(width in 1..4096 && height in 1..4096 && width.toLong() * height <= 8_900_000L)
    val output = MediaFormat.createVideoFormat(mime, width, height)
    for (key in listOf("csd-0", "csd-1")) {
        if (key == "csd-1" && mime != MediaFormat.MIMETYPE_VIDEO_AVC) continue
        val data = requireNotNull(getByteBuffer(key))
        require(data.remaining() in 1..65_536)
        output.setByteBuffer(key, data)
    }
    for (key in listOf(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_RANGE, MediaFormat.KEY_COLOR_TRANSFER)) {
        if (containsKey(key)) output.setInteger(key, getInteger(key))
    }
    return output
}

/**
 * Send only the selected picture track and a newly encoded AAC track. The original
 * reader never selects audio during the copy, including when the effect fails.
 * The output descriptor has no directory entry, just like video compression.
 */
internal suspend fun transformVideoVoice(context: Context, source: MessengerMediaDraft,
    effect: MessengerVoiceEffect): MessengerMediaDraft {
    require(effect != MessengerVoiceEffect.Original && source.mime.startsWith("video/"))
    val duration = requireNotNull(source.durationMillis)
    require(duration in 1..MAX_CLIP_US / 1000)
    val job = currentCoroutineContext()
    job.ensureActive()
    val start = videoSource(source.bytes) { input ->
        val video = requireNotNull(input.track("video/"))
        input.getTrackFormat(video).pictureTrack()
        val audio = requireNotNull(input.track("audio/"))
        input.selectTrack(audio)
        check(input.sampleTrackIndex == audio)
        input.sampleTime.also { require(it in 0 until duration * 1000) }
    }
    val altered = transformVoiceTrack(context, source.bytes, effect)
    check(altered !== source.bytes)
    try {
        job.ensureActive()
        val limit = SystemClock.elapsedRealtime() + 60_000L
        return withPrivateOutput(context) { file ->
            videoSource(source.bytes) { picture ->
                videoSource(altered) { sound ->
                    val muxer = MediaMuxer(file.fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    try {
                        val clipTime = duration * 1000
                        val latest = try {
                            remuxVoiceVideo(picture, sound, muxer, start, clipTime) {
                                job.ensureActive()
                                check(SystemClock.elapsedRealtime() < limit)
                            }
                        } finally { job.ensureActive() }
                        check(abs(latest - clipTime) <= 1_000_000L)
                    } finally { runCatching { muxer.release() } }
                }
            }
            job.ensureActive()
            if (file.length() !in 1..MAX_ATTACHMENT_BYTES.toLong())
                throw MessengerFailure("The changed video is over 12 MiB. Choose a shorter clip.")
            val output = ByteArray(file.length().toInt())
            try {
                file.seek(0)
                file.readFully(output)
                val actual = requireNotNull(inspectMessengerMediaDuration(output, "video/mp4"))
                require(abs(actual - duration) <= 500L)
                videoSource(output) {
                    require(it.trackCount == 2 && it.track("video/") != null && it.track("audio/") != null)
                }
                job.ensureActive()
                MessengerMediaDraft("Video.mp4", "video/mp4", output, durationMillis = actual)
            } catch (e: Exception) { output.fill(0); throw e }
        }
    } finally { altered.fill(0) }
}

private fun remuxVoiceVideo(picture: MediaExtractor, sound: MediaExtractor, muxer: MediaMuxer,
    firstAudio: Long, clipTime: Long, checkActive: () -> Unit): Long {
    val video = requireNotNull(picture.track("video/"))
    require(sound.trackCount == 1 && sound.track("audio/") == 0)
    val format = picture.getTrackFormat(video)
    val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
    require(rotation in setOf(0, 90, 180, 270))
    muxer.setOrientationHint(rotation)
    val videoOut = muxer.addTrack(format.pictureTrack())
    val audioOut = muxer.addTrack(sound.getTrackFormat(0).audioOutput())
    picture.selectTrack(video)
    sound.selectTrack(0)
    require(sound.sampleTrackIndex == 0 && sound.sampleTime in 0..MAX_CLIP_US)
    val offset = firstAudio - sound.sampleTime
    val packet = ByteBuffer.allocateDirect(4 * 1024 * 1024)
    val info = MediaCodec.BufferInfo()
    var total = 0L
    fun write(reader: MediaExtractor, target: Int, time: Long) {
        checkActive()
        require(time in 0..MAX_CLIP_US)
        val flags = reader.sampleFlags
        require(flags == 0 || flags == MediaExtractor.SAMPLE_FLAG_SYNC)
        val size = reader.readClear(packet)
        total += size
        if (total > MAX_ATTACHMENT_BYTES) throw MessengerFailure("The changed video is over 12 MiB. Choose a shorter clip.")
        info.set(0, size, time, if (flags == 0) 0 else MediaCodec.BUFFER_FLAG_KEY_FRAME)
        muxer.writeSampleData(target, packet, info)
        reader.advance()
    }
    var lastAudio = -1L
    var lastVideo = -1L
    var audioCount = 0
    var videoCount = 0
    // The voice processor returns an audio-only file starting at zero. Restore
    // the original offset and exclude trailing AAC encoder padding.
    fun audioThrough(through: Long) {
        while (sound.sampleTrackIndex == 0) {
            val pts = sound.sampleTime
            require(pts in 0..MAX_CLIP_US + 1_000_000L)
            val time = pts + offset
            if (time >= clipTime || time > through) break
            require(time > lastAudio && ++audioCount <= MAX_CLIP_SAMPLES)
            write(sound, audioOut, time)
            lastAudio = time
        }
    }
    muxer.start()
    while (picture.sampleTrackIndex == video) {
        require(++videoCount <= MAX_CLIP_SAMPLES)
        val time = picture.sampleTime
        if (lastVideo < 0) require(picture.sampleFlags == MediaExtractor.SAMPLE_FLAG_SYNC)
        audioThrough(time)
        write(picture, videoOut, time)
        lastVideo = maxOf(lastVideo, time)
    }
    audioThrough(clipTime)
    check(videoCount > 0 && audioCount > 0)
    muxer.stop()
    return maxOf(lastAudio, lastVideo)
}
