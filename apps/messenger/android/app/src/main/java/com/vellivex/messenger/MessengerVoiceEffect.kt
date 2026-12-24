// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

// A delay tick is 1/20 of a frame. Keep the four non-zero presets in
// sync with the locally bundled microphone worklet.
internal enum class MessengerVoiceEffect(val delayTicks: Int) {
    Original(0), Lower(4), Higher(-5), Deep(7), Bright(-9)
}
