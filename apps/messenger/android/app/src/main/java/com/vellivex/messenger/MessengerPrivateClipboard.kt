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
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.AnnotatedString
import java.util.UUID

internal const val PRIVATE_CLIP_MARKER = "com.vellivex.messenger.private_clip"
internal const val PRIVATE_CLIP_SENSITIVE = "android.content.extra.IS_SENSITIVE"
internal const val PRIVATE_CLIP_LIFETIME = 30_000L

internal data class PrivateClipTicket(val id: String, val due: Long) {
    fun matches(marker: String?, now: Long) = now >= due && marker == id
}

/** Tracks a per-copy nonce, never the copied text. Background clipboard access may be refused. */
internal object MessengerPrivateClipboard {
    private var owned: PrivateClipTicket? = null
    private var expiry: Runnable? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    fun copyRecovery(context: Context, key: String): Boolean =
        write(context, ClipData.newPlainText("Messenger", key))

    @Synchronized
    fun write(context: Context, clip: ClipData): Boolean {
        val app = context.applicationContext
        val guard = (app as? MessengerApplication)?.screenGuard
        if (guard?.blocked == true || clip.itemCount != 1) return false
        return try {
            val clipboard = app.getSystemService(ClipboardManager::class.java) ?: return false
            val item = clip.getItemAt(0)
            if (item.intent != null || item.uri != null) return false
            // Only copy the selected text. Discard labels, links in style spans,
            // HTML alternatives and application-supplied description extras.
            val text = item.text?.toString() ?: return false
            val payload = ClipData.newPlainText("Messenger", text)
            val ticket = PrivateClipTicket(UUID.randomUUID().toString(), SystemClock.elapsedRealtime() + PRIVATE_CLIP_LIFETIME)
            payload.description.extras = PersistableBundle().apply {
                putBoolean(PRIVATE_CLIP_SENSITIVE, true)
                putString(PRIVATE_CLIP_MARKER, ticket.id)
            }
            clipboard.setPrimaryClip(payload)
            owned = ticket
            // Keep only a single timer. Never retain the text, an Activity or a window.
            expiry?.let { handler.removeCallbacks(it) }
            val task = Runnable { clearIfDue(app) }
            expiry = task
            if (guard?.blocked == true || !handler.postDelayed(task, PRIVATE_CLIP_LIFETIME)) {
                clearOwned(app)
                return false
            }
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
                // Some devices silently ignore a clear. Keep a retry if the
                // same marker is still present. Never inspect clipboard text.
                if (ticket.matches(clipboard.primaryClipDescription?.extras?.getString(PRIVATE_CLIP_MARKER), now)) return
            }
            if (owned == ticket) {
                owned = null
                expiry?.let { handler.removeCallbacks(it) }
                expiry = null
            }
        } catch (_: Exception) { /* Retry on focus if Android denied access. */ }
    }
}

/** Dialogs have separate composition roots. Retry on each focused root, including
 * returning to an open dialog while the Activity itself remains unfocused. */
@Composable
internal fun privateClipboardValues(): Array<ProvidedValue<*>> {
    val context = LocalContext.current.applicationContext
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(context, focused) { if (focused) MessengerPrivateClipboard.clearIfDue(context) }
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
