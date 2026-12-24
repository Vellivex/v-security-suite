// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Take ownership immediately. The original is retained only when the user
// chose Original. Verify the signed grant on both sides of the codec work.
internal suspend fun prepareVoiceNote(recorded: MessengerMediaDraft, effect: MessengerVoiceEffect,
    authorized: () -> Boolean, transform: suspend (ByteArray, MessengerVoiceEffect) -> ByteArray): MessengerMediaDraft {
    var keepOriginal = false
    var edited: ByteArray? = null
    try {
        currentCoroutineContext().ensureActive()
        require(recorded.voice && recorded.mime == "audio/mp4" && recorded.bytes.size in 1..MAX_ATTACHMENT_BYTES &&
            requireNotNull(recorded.durationMillis) in 350L..MAX_RECORDED_VOICE_MILLIS.toLong())
        if (effect == MessengerVoiceEffect.Original) {
            keepOriginal = true
            return recorded
        }
        check(authorized())
        val bytes = transform(recorded.bytes, effect)
        edited = bytes
        currentCoroutineContext().ensureActive()
        check(bytes.size in 1..MAX_ATTACHMENT_BYTES && !bytes.contentEquals(recorded.bytes) && authorized())
        return MessengerMediaDraft(recorded.name, recorded.mime, bytes, voice = true,
            durationMillis = recorded.durationMillis).also { edited = null }
    } finally {
        if (!keepOriginal) recorded.bytes.fill(0)
        edited?.fill(0)
    }
}
