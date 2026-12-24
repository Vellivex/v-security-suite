// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.RandomAccessFile
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val AAC = MediaFormat.MIMETYPE_AUDIO_AAC
private const val MAX_TRACK_US = 600_000_000L
private const val POLL_US = 10_000L

// Borrow a single bounded in-memory selection. The caller retains ownership
// throughout extraction and wipes it after the final reader has closed.
internal class VoiceTrackSource(bytes: ByteArray) : MediaDataSource() {
    init { require(bytes.size in 1..MAX_ATTACHMENT_BYTES) }
    private var borrowed: ByteArray? = bytes
    @Synchronized override fun getSize(): Long = borrowed?.size?.toLong() ?: -1L
    @Synchronized override fun close() { borrowed = null }
    @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        val source = borrowed ?: return -1
        require(position >= 0 && offset >= 0 && size >= 0 && offset <= buffer.size - size)
        if (size == 0) return 0
        if (position >= source.size) return -1
        val start = position.toInt()
        val length = minOf(size, source.size - start)
        source.copyInto(buffer, offset, start, start + length)
        return length
    }
}

/** Called on IO only after explicit selection and a current access check.
 * Returns a new audio-only MP4. Video remuxing restores the source audio offset.
 * Reject incompatible inputs, codec changes and truncation. A failure must
 * never return, play, or substitute the original recording.
 */
internal suspend fun transformVoiceTrack(context: Context, bytes: ByteArray, effect: MessengerVoiceEffect): ByteArray {
    require(effect != MessengerVoiceEffect.Original && bytes.size in 12..MAX_ATTACHMENT_BYTES &&
        bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
        bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte())
    val job = currentCoroutineContext()
    val until = SystemClock.elapsedRealtime() + 180_000L
    fun active() {
        job.ensureActive()
        check(SystemClock.elapsedRealtime() < until)
    }
    active()
    val reader = MediaExtractor()
    val source = VoiceTrackSource(bytes)
    var result: ByteArray? = null
    try {
        reader.setDataSource(source)
        require(reader.trackCount in 1..8)
        val audio = (0 until reader.trackCount).single {
            reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        }
        val format = reader.getTrackFormat(audio)
        val duration = format.getLong(MediaFormat.KEY_DURATION)
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        require(format.getString(MediaFormat.KEY_MIME) == AAC && duration in 1..MAX_TRACK_US &&
            channels in 1..2 && rate in 8_000..48_000 &&
            (format.getByteBuffer("csd-0")?.remaining() ?: 0) in 2..64 &&
            (!format.containsKey(MediaFormat.KEY_IS_ADTS) || format.getInteger(MediaFormat.KEY_IS_ADTS) == 0) &&
            (!format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) ||
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) in 0..1_048_576))
        reader.selectTrack(audio)
        withPrivateOutput(context) { file ->
            writeAudio(reader, format, file, rate, channels, duration, effect, ::active)
            active()
            require(file.length() in 1..MAX_ATTACHMENT_BYTES.toLong())
            val output = ByteArray(file.length().toInt())
            result = output
            file.seek(0)
            file.readFully(output)
            val length = checkNotNull(inspectMessengerMediaDuration(output, "audio/mp4"))
            check(abs(length * 1000L - duration) <= 350_000L)
        }
        active()
        return checkNotNull(result).also { result = null }
    } finally {
        result?.fill(0)
        runCatching { reader.release() }
        source.close()
    }
}

private inline fun MediaCodec.openAudio(format: MediaFormat, flags: Int, action: (MediaCodec) -> Unit) {
    try {
        configure(format, null, null, flags)
        start()
        action(this)
    } finally { runCatching { release() } }
}

private fun writeAudio(reader: MediaExtractor, source: MediaFormat, file: RandomAccessFile, rate: Int, channels: Int,
    duration: Long, effect: MessengerVoiceEffect, active: () -> Unit) {
    val format = MediaFormat.createAudioFormat(AAC, rate, channels).apply {
        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        setInteger(MediaFormat.KEY_BIT_RATE, (rate * 2).coerceIn(16_000, 64_000) * channels)
    }
    val muxer = MediaMuxer(file.fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    try {
        MediaCodec.createEncoderByType(AAC).openAudio(format, MediaCodec.CONFIGURE_FLAG_ENCODE) { encoder ->
            MediaCodec.createDecoderByType(AAC).openAudio(source, 0) { decoder ->
                MessengerVoicePitch(effect, rate, channels).use { pitch ->
                    processAudio(reader, decoder, pitch, encoder, muxer, rate, channels, duration, active)
                }
            }
        }
        muxer.stop()
    } finally { runCatching { muxer.release() } }
}

// Keep at most one decoded buffer outstanding. Drain the encoder whenever its
// input queue is full, including during cancellation and end-of-stream checks.
private fun processAudio(reader: MediaExtractor, decoder: MediaCodec, pitch: MessengerVoicePitch, encoder: MediaCodec,
    muxer: MediaMuxer, rate: Int, channels: Int, duration: Long, active: () -> Unit) {
    val pcm = ShortArray(4096)
    val decoded = MediaCodec.BufferInfo()
    val encoded = MediaCodec.BufferInfo()
    var track = -1
    var frames = 0L
    var written = 0L
    var origin: Long? = null
    var last = -1L
    var finished = false
    fun elapsed() = frames * 1_000_000L / rate
    fun checkFormat(format: MediaFormat) {
        check(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == channels &&
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == rate)
    }
    fun drain(wait: Long) {
        active()
        val index = encoder.dequeueOutputBuffer(encoded, wait)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            check(track == -1)
            val output = encoder.outputFormat
            checkFormat(output)
            check(output.getString(MediaFormat.KEY_MIME) == AAC)
            track = muxer.addTrack(output)
            muxer.start()
        }
        if (index < 0) return
        try {
            if (encoded.size > 0 && encoded.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val timestamp = encoded.presentationTimeUs
                check(track >= 0 && timestamp in -500_000L..(duration + 500_000L))
                val start = origin ?: timestamp.also { origin = it }
                val time = timestamp - start
                check(time > last && time <= duration + 350_000L)
                last = time
                written += encoded.size
                check(written <= MAX_ATTACHMENT_BYTES)
                encoded.presentationTimeUs = time
                muxer.writeSampleData(track, checkNotNull(encoder.getOutputBuffer(index)), encoded)
            }
            if (encoded.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) finished = true
        } finally { encoder.releaseOutputBuffer(index, false) }
    }
    fun acquire(): Int {
        while (true) {
            active()
            check(!finished)
            val index = encoder.dequeueInputBuffer(0L)
            if (index >= 0) return index
            drain(POLL_US)
        }
    }
    var sourceEnd = false
    var first: Long? = null
    var previous = -1L
    var packets = 0
    var checkedPcm = false
    try {
        while (true) {
            drain(0L)
            val input = if (sourceEnd) -1 else decoder.dequeueInputBuffer(0L)
            if (input >= 0) {
                if (reader.sampleTrackIndex < 0) {
                    decoder.queueInputBuffer(input, 0, 0, duration, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    sourceEnd = true
                } else {
                    val stamp = reader.sampleTime
                    require(stamp in -350_000L..MAX_TRACK_US && ++packets <= 64_000 &&
                        reader.sampleFlags and (MediaExtractor.SAMPLE_FLAG_ENCRYPTED or MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) == 0)
                    val start = first ?: stamp.also { first = it }
                    val time = stamp - start
                    require(time > previous && time <= duration + 350_000L)
                    previous = time
                    val buffer = checkNotNull(decoder.getInputBuffer(input))
                    buffer.clear()
                    val size = reader.readSampleData(buffer, 0)
                    require(size in 1..minOf(buffer.capacity(), 65_536))
                    decoder.queueInputBuffer(input, 0, size, time, 0)
                    reader.advance()
                }
            }
            val index = decoder.dequeueOutputBuffer(decoded, if (input >= 0) 0L else POLL_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val actual = decoder.outputFormat
                checkFormat(actual)
                check(actual.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW &&
                    (!actual.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                        actual.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT))
                checkedPcm = true
            }
            if (index < 0) continue
            try {
                if (decoded.size > 0 && decoded.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    check(checkedPcm && decoded.size % (channels * 2) == 0 &&
                        decoded.presentationTimeUs in (elapsed() - 250_000L)..(elapsed() + 250_000L))
                    val buffer = checkNotNull(decoder.getOutputBuffer(index))
                    buffer.limit(decoded.offset + decoded.size)
                    buffer.position(decoded.offset)
                    val samples = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                    while (samples.hasRemaining()) {
                        val target = acquire()
                        val dest = checkNotNull(encoder.getInputBuffer(target))
                        dest.clear()
                        val capacity = minOf(pcm.size, samples.remaining(), dest.remaining() / 2)
                        val count = capacity - capacity % channels
                        check(count > 0)
                        samples.get(pcm, 0, count)
                        pitch.process(pcm, count)
                        dest.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, 0, count)
                        encoder.queueInputBuffer(target, 0, count * 2, elapsed(), 0)
                        frames += count / channels
                        check(elapsed() <= duration + 350_000L)
                    }
                }
            } finally { decoder.releaseOutputBuffer(index, false) }
            if (decoded.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        check(sourceEnd && frames > 0 && abs(elapsed() - duration) <= 350_000L)
        encoder.queueInputBuffer(acquire(), 0, 0, elapsed(), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        while (!finished) drain(POLL_US)
        check(written > 0 && abs(last - elapsed()) <= 350_000L)
    } finally { pcm.fill(0) }
}
