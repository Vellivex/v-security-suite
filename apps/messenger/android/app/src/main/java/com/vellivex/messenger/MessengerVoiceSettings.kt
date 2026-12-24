// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context

internal enum class VoiceUse(val title: String) {
    Note("Voice notes"), Video("Videos"), VoiceCall("Voice calls"), VideoCall("Video calls")
}

internal fun storedEffect(value: String?): MessengerVoiceEffect =
    if (value == null) MessengerVoiceEffect.Original else MessengerVoiceEffect.valueOf(value)

// The same device preferences are cleared during Messenger sign-out and erasure.
// A saved non-original choice must survive receipt expiry: the UI must ask
// before allowing an unmodified recording instead.
internal class MessengerVoiceSettings(context: Context) {
    private val app = context.applicationContext
    private val settings = app.getSharedPreferences("message_alert_settings",Context.MODE_PRIVATE)

    private fun key(owner: String, use: VoiceUse): String {
        require(owner.isNotBlank() && matrixUserId(owner) == owner)
        return "voice." + protectedDigest(owner) + "." + use.name
    }

    fun maskOnStart(owner: String) = settings.getBoolean(key(owner,VoiceUse.VideoCall) + ".mask",false)

    fun setMaskOnStart(owner: String, enabled: Boolean): Boolean {
        val pref = key(owner,VoiceUse.VideoCall) + ".mask"
        fun save() = settings.edit().putBoolean(pref,enabled).commit()
        return if (!enabled) save() else MessengerHardenedAccess(app).withValidReceipt(owner) { save() } == true
    }

    fun read(owner: String, use: VoiceUse): MessengerVoiceEffect =
        storedEffect(settings.getString(key(owner,use),null))

    fun write(owner: String, use: VoiceUse, effect: MessengerVoiceEffect): Boolean {
        val pref = key(owner,use)
        fun save() = settings.edit().putString(pref,effect.name).commit()
        return if (effect == MessengerVoiceEffect.Original) save()
            else MessengerHardenedAccess(app).withValidReceipt(owner) { save() } == true
    }
}
