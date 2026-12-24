// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.view.ContextThemeWrapper
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.vellivex.keyboard.KeyOptionsStore
import com.vellivex.keyboard.KeyOptionsUi

// PIN entry happens before an account can be unlocked. These two controls apply to this
// installation, alongside the signed-out lock screen. Sign-out/erasure clears the same store.
internal const val SCRAMBLE_PIN = "keys.lock"
internal const val SECURE_PASSWORD = "keys.secrets"

internal class MessengerKeyboardSettings(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("message_alert_settings", Context.MODE_PRIVATE)
    val appearance = KeyOptionsStore(prefs)
    fun allChats(owner: String) = "keys.chats." + protectedDigest(owner)
    fun chat(owner: String, room: String) = "keys.room." + protectedDigest(owner + "\n" + room)
    fun read(name: String, fallback: Boolean = false) = runCatching {
        prefs.getBoolean(name, fallback)
    }.getOrDefault(true) // Never silently expose an opted-in field on a settings error.
    fun active(owner: String, room: String): Boolean =
        read(chat(owner, room), read(allChats(owner)))
    fun allowed(owner: String) = runCatching {
        owner.isNotBlank() && MessengerHardenedAccess(app).validUntil(owner) != null
    }.getOrDefault(false)
    fun write(owner: String, name: String, enabled: Boolean): Boolean = runCatching {
        fun save() = prefs.edit().putBoolean(name, enabled).commit()
        if (!enabled) save() else MessengerHardenedAccess(app).withValidReceipt(owner) { save() } == true
    }.getOrDefault(false)
}

@Composable
internal fun MessengerKeyboardPreferences(owner: String, currentAccess: Boolean) {
    val context = LocalContext.current.applicationContext
    val settings = remember(context) { MessengerKeyboardSettings(context) }
    var show by remember(owner) { mutableStateOf(false) }
    var failed by remember(owner) { mutableStateOf(false) }
    TextButton(onClick = { show = !show }) {
        Text(if (show) "Hide keyboard settings" else "Privacy & Security · Secure Keyboard")
    }
    if (!show) return
    Text("Use a local keyboard without suggestions, saved typing or clipboard access. These choices stay on this phone. A camera can still film the screen.")
    Text("Use the shield beside a message to type securely or change that chat’s default. Confirm before switching back to Android. Secure drafts clear when you leave.")
    for ((name, label) in listOf(
        SCRAMBLE_PIN to "Shuffle Messenger PINs and numeric codes",
        SECURE_PASSWORD to "Protect passwords and recovery keys",
        settings.allChats(owner) to "Start secure in chats without their own preference"
    )) key(owner, name) {
        var enabled by remember { mutableStateOf(settings.read(name)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = enabled, enabled = currentAccess || enabled, onCheckedChange = { next ->
                val saved = settings.write(owner, name, next)
                if (saved) enabled = next
                failed = !saved
            })
            Text(label)
        }
    }
    if (failed) Text("Couldn’t save that setting. Check Hardened access and try again.")
    if (currentAccess) {
        Text("Secure mode starts shuffled. The Standard button stays inside Messenger. PINs and passwords always shuffle when protected.")
        AndroidView(
            factory = { KeyOptionsUi(ContextThemeWrapper(it, android.R.style.Theme_Material), settings.appearance) },
            modifier = Modifier.fillMaxWidth()
        )
    } else Text("Enabled protections stay on until you turn them off. Current access is needed to enable or personalise them.")
}
