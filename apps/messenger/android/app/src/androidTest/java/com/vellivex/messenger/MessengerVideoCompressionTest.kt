package com.vellivex.messenger

import android.graphics.Color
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
import java.security.MessageDigest
import java.util.Base64
import java.util.Random
import org.json.JSONArray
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

    private fun trackDigest(bytes: ByteArray, type: String, expectedTracks: Int): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        VoiceTrackSource(bytes).use { source ->
            val reader = MediaExtractor()
            try {
                reader.setDataSource(source)
                assertEquals(expectedTracks, reader.trackCount)
                val index = requireNotNull(reader.track(type))
                val format = reader.getTrackFormat(index)
                if (type == "video/") assertEquals(90, format.getInteger(MediaFormat.KEY_ROTATION))
                else {
                    assertEquals(MediaFormat.MIMETYPE_AUDIO_AAC, format.getString(MediaFormat.KEY_MIME))
                    assertEquals(1, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                    assertEquals(16_000, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                }
                reader.selectTrack(index)
                val packet = ByteBuffer.allocateDirect(2 * 1024 * 1024)
                var count = 0
                while (reader.sampleTrackIndex >= 0) {
                    val size = reader.readClear(packet)
                    packet.position(0)
                    packet.limit(size)
                    digest.update(packet)
                    count++
                    if (!reader.advance()) break
                }
                assertTrue(count > 1)
            } finally { reader.release() }
        }
        return digest.digest()
    }

    private suspend fun checkVideoMasks(draft: MessengerMediaDraft, sound: Boolean) {
        val before = inspectMaskVideo(draft)
        assertEquals(90, before.rotation)
        val tracks = if (sound) 2 else 1
        val boxes = listOf(VideoMask(0.0, 0.0, 0.5, 0.5, true), VideoMask(0.55, 0.55, 0.95, 0.95, false))
        val first = maskVideoFrame(draft, before, boxes, 0L)
        try {
            assertTrue(first.width < first.height)
            assertEquals(Color.BLACK, first.getPixel(first.width / 4, first.height / 4))
        } finally { first.recycle() }
        assertTrue(runCatching { redactVideo(context, draft, before, emptyList()) }.isFailure)
        // On the silent export deliberately select an object too small to
        // track. The entire encoded clip must stay covered after losing it.
        val protection = if (sound) boxes else boxes + VideoMask(.7,.7,.702,.702,false,MaskMovement.Follow)
        if (!sound) assertTrue(runCatching { maskVideoFrame(draft,before,protection,1L) }.isFailure)
        val masked = redactVideo(context, draft, before, protection)
        try {
            val after = inspectMaskVideo(masked)
            assertEquals(90, after.rotation)
            assertNotSame(draft.bytes, masked.bytes)
            assertTrue(masked.bytes.size in 1..MAX_ATTACHMENT_BYTES)
            assertFalse(trackDigest(masked.bytes, "video/", tracks).contentEquals(trackDigest(draft.bytes, "video/", tracks)))
            if (sound) assertArrayEquals(trackDigest(draft.bytes, "audio/", tracks), trackDigest(masked.bytes, "audio/", tracks))
            for (time in listOf(0L, after.durationUs / 2, after.durationUs)) {
                // Decode the actual exported picture with no preview overlays.
                val frame = maskVideoFrame(masked, after, emptyList(), time)
                try {
                    val pixel = frame.getPixel(frame.width / 4, frame.height / 4)
                    assertTrue(maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) <= 32)
                    if (!sound) {
                        val far = frame.getPixel(3 * frame.width / 4,frame.height / 4)
                        assertTrue(maxOf(Color.red(far), Color.green(far), Color.blue(far)) <= 32)
                    }
                } finally { frame.recycle() }
            }
        } finally { masked.bytes.fill(0) }
    }

    private suspend fun checkVoiceEffects(draft: MessengerMediaDraft) {
        val video = trackDigest(draft.bytes, "video/", 2)
        val sound = trackDigest(draft.bytes, "audio/", 2)
        val original = MessageDigest.getInstance("SHA-256").digest(draft.bytes)
        assertTrue(draft.needsVideoReview(null))
        assertFalse(draft.needsVideoReview(ApprovedVideo(draft, MessengerVoiceEffect.Original)))
        for (effect in MessengerVoiceEffect.entries.filter { it != MessengerVoiceEffect.Original }) {
            val track = transformVoiceTrack(context, draft.bytes, effect)
            try {
                assertNotNull(inspectMessengerMediaDuration(track, "audio/mp4"))
                assertFalse(sound.contentEquals(trackDigest(track, "audio/", 1)))
            } finally { track.fill(0) }
            val changed = transformVideoVoice(context, draft, effect)
            try {
                assertNotSame(draft, changed)
                assertEquals("video/mp4", changed.mime)
                assertTrue(changed.bytes.size in 1..MAX_ATTACHMENT_BYTES)
                assertEquals(changed.durationMillis, inspectMessengerMediaDuration(changed.bytes, changed.mime))
                assertArrayEquals(video, trackDigest(changed.bytes, "video/", 2))
                assertFalse(sound.contentEquals(trackDigest(changed.bytes, "audio/", 2)))
                val choice = ApprovedVideo(changed, effect)
                assertTrue(draft.needsVideoReview(choice))
                assertFalse(changed.needsVideoReview(choice))
                if (effect == MessengerVoiceEffect.Higher) checkVideoMasks(changed, true)
            } finally { changed.bytes.fill(0) }
        }
        assertArrayEquals(original, MessageDigest.getInstance("SHA-256").digest(draft.bytes))
    }

    @Test fun oversizedClipActuallyTranscodesWithAndWithoutAudioAndCancellationLeavesNoCopy() = runBlocking<Unit> {
        fun cachedFiles() = context.cacheDir.list()?.filter { it.startsWith("clip-") || it.startsWith("voice-effect-") }.orEmpty().toSet()
        val namesBefore = cachedFiles()
        // Exercise the actual Android bridge, including native detection on
        // a featureless frame, invalid input and lifecycle retirement.
        val tracking = CallMaskTracking()
        val grey = Base64.getEncoder().encodeToString(ByteArray(128*96) { 127 })
        for (setup in listOf("faces","[[0.2,0.2,0.6,0.6]]")) {
            val covered = JSONArray(tracking.process(128,96,setup,grey)).getJSONArray(0)
            assertEquals(listOf(0.0,0.0,1.0,1.0), (0..3).map { covered.getDouble(it) })
            assertEquals("", tracking.process(128,96,"",grey.drop(4)))
            assertEquals("", tracking.process(128,96,"",grey))
        }
        tracking.close()
        assertEquals("", tracking.process(128,96,"faces",grey))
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
                try {
                    checkCopy(draft, info, keepSound)
                    assertEquals(!keepSound, silentVideo(draft.bytes))
                    if (keepSound) checkVoiceEffects(draft)
                    else {
                        checkVideoMasks(draft, false)
                        assertTrue(runCatching { transformVideoVoice(context, draft, MessengerVoiceEffect.Lower) }.isFailure)
                    }
                } finally { draft.bytes.fill(0) }
            }
            assertEquals(info, inspectClip(input))
        }
        assertEquals(namesBefore, cachedFiles())
    }
}
