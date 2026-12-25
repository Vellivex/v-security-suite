// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import androidx.annotation.MainThread

/** The preview can appear in a different dialog from an overlapping invitation.
 * Cancellation of native audio is asynchronous. Keep the gate until release completes. */
@MainThread
internal class CallPreviewGate {
    private var holder: Any? = null
    private var cancel: (() -> Unit)? = null

    fun acquire(owner: Any, stop: () -> Unit): Boolean {
        if (holder != null) return false
        holder = owner
        cancel = stop
        return true
    }
    fun release(owner: Any) {
        if (holder === owner) {
            holder = null
            cancel = null
        }
    }
    fun stopForCall(): Boolean {
        cancel?.invoke()
        return holder == null
    }
}

internal val callPreviewGate = CallPreviewGate()

/** Scoped to the reviewed invitation. These overrides are never written to preferences. */
internal data class CallMediaChoice(val voice: MessengerVoiceEffect, val blur: Boolean) {
    fun forCamera(camera: Boolean) = if (camera) this else copy(blur = false)
    fun needsHardened(camera: Boolean) = voice != MessengerVoiceEffect.Original || camera && blur
}

internal fun savedCallMedia(context: Context, owner: String, video: Boolean): CallMediaChoice? = try {
    val settings = MessengerVoiceSettings(context)
    CallMediaChoice(settings.read(owner, if (video) VoiceUse.VideoCall else VoiceUse.VoiceCall),
        video && settings.maskOnStart(owner))
} catch (_: Exception) { null }

internal fun callMediaMatches(video: Boolean, camera: Boolean, media: CallMediaChoice,
    baseline: CallMediaChoice, current: CallMediaChoice?, hardened: Boolean): Boolean {
    if (camera && !video || media.blur && !camera || !video && baseline.blur || current == null) return false
    if (baseline.forCamera(camera) != current.forCamera(camera)) return false
    return hardened || (!baseline.needsHardened(camera) && !media.needsHardened(camera))
}

/** Recheck the original saved choices after an Android prompt and immediately before capture.
 * A protected default that expires during review must not turn into an unmodified stream. */
internal fun reviewedCallMediaAllowed(context: Context, owner: String, video: Boolean, camera: Boolean,
    media: CallMediaChoice, baseline: CallMediaChoice): Boolean {
    val current = savedCallMedia(context, owner, video)
    val requiresAccess = media.needsHardened(camera) || baseline.needsHardened(camera)
    val entitled = requiresAccess && MessengerHardenedAccess(context).validUntil(owner) != null
    return callMediaMatches(video, camera, media, baseline, current, entitled)
}
