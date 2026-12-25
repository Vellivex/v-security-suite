// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val SAMPLE_RATE = 16_000
internal const val PREVIEW_SAMPLE_COUNT = 3 * SAMPLE_RATE

/** Capture a short local sample only after the separate preview permission check.
 * This path has no file, session, encoder, WebView or network endpoint. */
@SuppressLint("MissingPermission")
internal suspend fun recordCallSample(pcm: ShortArray) = withContext(Dispatchers.IO) {
    require(pcm.size == PREVIEW_SAMPLE_COUNT)
    val channel = AudioFormat.CHANNEL_IN_MONO
    val format = AudioFormat.ENCODING_PCM_16BIT
    val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, format)
    check(minimum > 0)
    val input = AudioRecord.Builder()
        .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
            .setEncoding(format).setChannelMask(channel).build())
        .setBufferSizeInBytes(maxOf(minimum, SAMPLE_RATE))
        .apply { if (android.os.Build.VERSION.SDK_INT >= 30) setPrivacySensitive(true) }
        .build()
    try {
        check(input.state == AudioRecord.STATE_INITIALIZED)
        ensureActive()
        input.startRecording()
        check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        withTimeout(6_000) {
            var written = 0
            while (written < pcm.size) {
                ensureActive()
                val n = input.read(pcm, written, pcm.size - written, AudioRecord.READ_NON_BLOCKING)
                check(n >= 0)
                written += n
                if (n == 0) delay(12)
            }
        }
    } finally {
        runCatching { input.stop() }
        input.release()
    }
}

internal fun withPreviewPcm(original: ShortArray, voice: MessengerVoiceEffect, play: (ShortArray) -> Unit) {
    val processed = original.copyOf()
    try {
        if (voice != MessengerVoiceEffect.Original) MessengerVoicePitch(voice, SAMPLE_RATE, 1).use {
            it.process(processed)
        }
        play(processed)
    } finally { processed.fill(0) }
}

internal suspend fun playCallSample(original: ShortArray, voice: MessengerVoiceEffect) = withContext(Dispatchers.IO) {
    require(original.size == PREVIEW_SAMPLE_COUNT)
    val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setSampleRate(SAMPLE_RATE).build())
        .setBufferSizeInBytes(original.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
    try {
        withPreviewPcm(original, voice) { pcm ->
            check(track.write(pcm, 0, pcm.size) == pcm.size)
        }
        ensureActive()
        track.play()
        withTimeout(6_000) {
            while (track.playbackHeadPosition < original.size) delay(25)
        }
    } finally {
        runCatching { track.pause() }
        runCatching { track.flush() }
        track.release()
    }
}
