package com.vellivex.messenger

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerVideoCompressionTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun soundChoiceAndCancelNeverSendAnything() {
        val room = MessengerRoom("!video:test.invalid", "Test chat", "@test:test.invalid",
            MessengerMembership.Joined, true, true)
        val clip = ClipSelection(Uri.parse("content://fixture/video"),
            ClipInfo(16L * 1024 * 1024, 6_000_000, 1920, 1080, 90, 30, 12345),
            PhotoSelection("@self:test.invalid", room), null)
        var requested: Boolean? = null
        var cancelled = false
        compose.setContent {
            VxTheme {
                VideoCompressionReview(clip, false, { requested = it }, null) { cancelled = true }
            }
        }
        compose.onNodeWithTag("clip_sound").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithText("Create silent copy").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertNull(requested) }
        compose.onNodeWithText("Create silent copy").performClick()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(false, requested)
            assertTrue(cancelled)
        }
    }

    private fun temporary() = File.createTempFile("test-video-", ".mp4", context.cacheDir).let { file ->
        RandomAccessFile(file, "rw").also { check(file.delete()) }
    }

    // Produce a genuine offline AAC packet, then repeat it at the codec's
    // sample cadence. No microphone, camera, storage or network permission.
    private fun sound(): Pair<MediaFormat, ByteArray> {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 16_000, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val packet = MediaCodec.BufferInfo()
            var frame = 0
            val pcm = ByteArray(2048) { if (it % 2 == 0) 0 else if (it % 64 < 32) 20 else -20 }
            repeat(150) {
                val input = codec.dequeueInputBuffer(10_000L)
                if (input >= 0) {
                    requireNotNull(codec.getInputBuffer(input)).apply { clear(); put(pcm) }
                    codec.queueInputBuffer(input, 0, pcm.size, 64_000L * frame++, 0)
                }
                val next = codec.dequeueOutputBuffer(packet, 10_000L)
                if (next >= 0) try {
                    if (packet.size > 0 && packet.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val data = ByteArray(packet.size)
                        requireNotNull(codec.getOutputBuffer(next)).get(data)
                        return codec.outputFormat to data
                    }
                } finally { codec.releaseOutputBuffer(next, false) }
            }
            error("No AAC sample")
        } finally { codec.release() }
    }

    // Use real noisy images to exceed 12 MiB in the actual H.264 track.
    // The muxed file contains a synthetic location that must disappear.
    private fun generate(file: RandomAccessFile) {
        val (soundFormat, soundData) = sound()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1024, 576).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_FRAME_RATE, 15)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BIT_RATE, 16_000_000)
        }
        val muxer = MediaMuxer(file.fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val limit = SystemClock.elapsedRealtime() + 75_000L
        try {
            muxer.setOrientationHint(90)
            muxer.setLocation(1.25f, 2.5f)
            val audio = muxer.addTrack(soundFormat)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val packet = MediaCodec.BufferInfo()
            val audioPacket = MediaCodec.BufferInfo()
            val source = ByteArray(1024 * 576 * 3 / 2)
            val noise = Random(35)
            var video = -1
            var audioPts = 0L
            var frame = 0
            var bytes = 0L
            var eof = false
            while (true) {
                check(SystemClock.elapsedRealtime() < limit)
                val input = if (eof) -1 else codec.dequeueInputBuffer(0)
                if (input >= 0) {
                    val time = frame * 1_000_000L / 15
                    if (bytes > MAX_ATTACHMENT_BYTES) {
                        eof = true
                        codec.queueInputBuffer(input, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        check(frame++ < 360)
                        noise.nextBytes(source)
                        source.fill(128.toByte(), 1024 * 576)
                        requireNotNull(codec.getInputBuffer(input)).apply { clear(); put(source) }
                        codec.queueInputBuffer(input, 0, source.size, time, 0)
                    }
                }
                val next = codec.dequeueOutputBuffer(packet, 10_000L)
                if (next == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    video = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                }
                if (next < 0) continue
                try {
                    if (packet.size > 0 && packet.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        while (audioPts <= packet.presentationTimeUs) {
                            audioPacket.set(0, soundData.size, audioPts, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                            muxer.writeSampleData(audio, ByteBuffer.wrap(soundData), audioPacket)
                            audioPts += 64_000L
                        }
                        muxer.writeSampleData(video, requireNotNull(codec.getOutputBuffer(next)), packet)
                        bytes += packet.size
                    }
                    if (packet.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } finally { codec.releaseOutputBuffer(next, false) }
            }
            muxer.stop()
            assertTrue(bytes > MAX_ATTACHMENT_BYTES)
        } finally { codec.release(); muxer.release() }
    }

    private fun checkCopy(draft: MessengerMediaDraft, original: ClipInfo, keepSound: Boolean) {
        assertEquals("Video.mp4", draft.name)
        assertEquals("video/mp4", draft.mime)
        assertTrue(draft.bytes.size in 1..MAX_ATTACHMENT_BYTES)
        assertEquals(draft.durationMillis, inspectMessengerMediaDuration(draft.bytes, draft.mime))
        temporary().use { output ->
            output.write(draft.bytes)
            output.seek(0)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(output.fd)
                val tracks = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
                val picture = tracks.single { it.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC }
                assertTrue(picture.getInteger(MediaFormat.KEY_WIDTH) < original.width)
                assertEquals(90, picture.getInteger(MediaFormat.KEY_ROTATION))
                assertEquals(if (keepSound) 2 else 1, tracks.size)
                val audio = tracks.indexOfFirst { it.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC }
                assertEquals(keepSound, audio >= 0)
                if (audio >= 0) {
                    extractor.selectTrack(audio)
                    val data = ByteBuffer.allocateDirect(65_536)
                    var count = 0
                    while (extractor.sampleTrackIndex >= 0) {
                        data.clear()
                        count += extractor.readSampleData(data, 0)
                        if (!extractor.advance()) break
                    }
                    assertEquals(original.audioBytes, count)
                }
            } finally { extractor.release() }
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(output.fd)
                assertNull(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION))
                requireNotNull(reader.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)).recycle()
            } finally { reader.release() }
        }
    }

    @Test fun oversizedClipActuallyTranscodesWithAndWithoutAudioAndCancellationLeavesNoCopy() = runBlocking<Unit> {
        val namesBefore = context.cacheDir.list()?.filter { it.startsWith("clip-") }.orEmpty().toSet()
        temporary().use { file ->
            generate(file)
            val input = ClipInput(file.fd, 0, file.length())
            val info = inspectClip(input)
            assertTrue(info.canKeepSound)
            assertEquals(90, info.rotation)
            var cancelled = false
            try {
                compressClip(context, input, info, true) { throw CancellationException("Cancel") }
            } catch (_: CancellationException) { cancelled = true }
            assertTrue(cancelled)
            for (keepSound in listOf(true, false)) {
                val draft = compressClip(context, input, info, keepSound)
                try { checkCopy(draft, info, keepSound) } finally { draft.bytes.fill(0) }
            }
            assertEquals(info, inspectClip(input))
        }
        assertEquals(namesBefore, context.cacheDir.list()?.filter { it.startsWith("clip-") }.orEmpty().toSet())
    }
}
