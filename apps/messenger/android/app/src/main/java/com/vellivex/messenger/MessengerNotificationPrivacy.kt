// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.app.Notification
import android.os.Build

/** The decision contains no message text, sender or conversation identifiers. */
internal data class MessageAlertExposure(val showText: Boolean, val timeoutMillis: Long)

/**
 * Android owns a posted card even if Messenger is killed. Limit every unlocked
 * snippet, including those without a reply ticket. Delayed events cannot acquire
 * a new five-minute window. A zero message timer means waiting for first read.
 */
internal fun messageAlertExposure(
    hasText: Boolean, timedFor: Long?, sentAt: Long?, now: Long, screenBlocked: Boolean
): MessageAlertExposure {
    if (timedFor != null) return MessageAlertExposure(false, timedFor.coerceAtLeast(0L))
    if (screenBlocked || !hasText || now <= 0L) return MessageAlertExposure(false, 0L)
    if (sentAt == null) return MessageAlertExposure(true, QUICK_REPLY_LIFETIME)
    if (sentAt <= 0L) return MessageAlertExposure(false, 0L)
    val age = now - sentAt
    if (age !in -30_000L until QUICK_REPLY_LIFETIME) return MessageAlertExposure(false, 0L)
    return MessageAlertExposure(true, QUICK_REPLY_LIFETIME - age.coerceAtLeast(0L))
}

/** Life reminders are local, generic alerts. Do not suggest actions or bridge to wearables. */
internal fun Notification.Builder.privateLifeAlert(): Notification.Builder = apply {
    setVisibility(Notification.VISIBILITY_SECRET)
    setLocalOnly(true)
    if (Build.VERSION.SDK_INT >= 29) setAllowSystemGeneratedContextualActions(false)
}
