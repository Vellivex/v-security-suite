// SPDX-License-Identifier: GPL-3.0-or-later
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.vellivex.messenger

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import java.util.UUID

internal const val PRIVATE_CLIP_MARKER = "com.vellivex.messenger.recovery_clip"
internal const val PRIVATE_CLIP_SENSITIVE = "android.content.extra.IS_SENSITIVE"
internal const val PRIVATE_CLIP_LIFETIME = 30_000L

internal data class PrivateClipTicket(val id: String, val due: Long) {
    fun matches(marker: String?, now: Long) = now >= due && marker == id
}

/** Tracks a per-copy nonce, never the copied text. Background clipboard access may be refused. */
internal object MessengerPrivateClipboard {
    private var owned: PrivateClipTicket? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    fun copyRecovery(context: Context, key: String): Boolean =
        write(context, ClipData.newPlainText("Messenger recovery key", key))

    @Synchronized
    fun write(context: Context, clip: ClipData): Boolean {
        val app = context.applicationContext
        val clipboard = app.getSystemService(ClipboardManager::class.java) ?: return false
        val ticket = PrivateClipTicket(UUID.randomUUID().toString(), SystemClock.elapsedRealtime() + PRIVATE_CLIP_LIFETIME)
        return try {
            val extras = clip.description.extras?.let { PersistableBundle(it) } ?: PersistableBundle()
            extras.putBoolean(PRIVATE_CLIP_SENSITIVE, true)
            extras.putString(PRIVATE_CLIP_MARKER, ticket.id)
            clip.description.extras = extras
            clipboard.setPrimaryClip(clip)
            owned = ticket
            // Do not retain a clip, a window or an Activity while the timer runs.
            handler.postDelayed({ clearIfDue(app) }, PRIVATE_CLIP_LIFETIME)
            true
        } catch (_: Exception) { false }
    }

    @Synchronized
    fun clearOwned(context: Context) {
        val ticket = owned ?: return
        owned = ticket.copy(due = 0)
        clearIfDue(context)
    }

    @Synchronized
    fun clearIfDue(context: Context) {
        val ticket = owned ?: return
        val now = SystemClock.elapsedRealtime()
        if (now < ticket.due) return
        try {
            val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
            // Description only. A null response can mean this window lacks focus. Retry on return.
            val description = clipboard.primaryClipDescription ?: return
            if (ticket.matches(description.extras?.getString(PRIVATE_CLIP_MARKER), now)) {
                if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
            if (owned == ticket) owned = null
        } catch (_: Exception) { /* Retry on focus if Android denied access. */ }
    }
}

/** Dialogs get separate Android composition roots. Install just the write interceptors here.
 * Focus changes and expiry retries belong to the Activity, outside transient dialog content. */
@Composable
internal fun privateClipboardValues(): Array<ProvidedValue<*>> {
    val context = LocalContext.current.applicationContext
    val platform = LocalClipboard.current
    val legacy = LocalClipboardManager.current
    fun write(entry: ClipEntry?) {
        if (entry == null) MessengerPrivateClipboard.clearOwned(context)
        else MessengerPrivateClipboard.write(context, entry.clipData)
    }
    val clipboard = remember(context, platform) {
        object : Clipboard by platform {
            override suspend fun setClipEntry(clipEntry: ClipEntry?) = write(clipEntry)
        }
    }
    val oldClipboard = remember(context, legacy) {
        object : androidx.compose.ui.platform.ClipboardManager by legacy {
            override fun setText(annotatedString: AnnotatedString) {
                MessengerPrivateClipboard.write(context, ClipData.newPlainText("Messenger", annotatedString.text))
            }
            override fun setClip(clipEntry: ClipEntry?) = write(clipEntry)
        }
    }
    return arrayOf(LocalClipboard provides clipboard, LocalClipboardManager provides oldClipboard)
}

@Composable
internal fun PrivateClipboardProvider(content: @Composable () -> Unit) {
    CompositionLocalProvider(*privateClipboardValues(), content = content)
}
