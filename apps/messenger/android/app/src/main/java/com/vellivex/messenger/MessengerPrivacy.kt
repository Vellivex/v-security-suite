// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

internal const val HOLD_TO_READ = "privacy.hold"
internal val LocalHoldToRead = compositionLocalOf { false }

@Composable
internal fun MessengerPrivacyProvider(content: @Composable () -> Unit) {
    val app = LocalContext.current.applicationContext
    val prefs = remember(app) { app.getSharedPreferences("message_alert_settings", Context.MODE_PRIVATE) }
    fun read() = runCatching { prefs.getBoolean(HOLD_TO_READ, false) }.getOrDefault(true)
    var active by remember(prefs) { mutableStateOf(read()) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, field ->
            if (field == HOLD_TO_READ || field == null) active = read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        active = read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LifecycleResumeEffect(prefs) {
        active = read()
        onPauseOrDispose {}
    }
    ClipboardExpiryEffect(app)
    CompositionLocalProvider(LocalHoldToRead provides active) {
        PrivateClipboardProvider(content)
    }
}

@Composable
private fun ClipboardExpiryEffect(app: Context) {
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(app, focused) { if (focused) MessengerPrivateClipboard.clearIfDue(app) }
}

/**
 * No concealed message is composed, measured or present in the accessibility tree.
 * A scroll cancels the gesture. Releasing, losing focus, changing text or pausing closes it.
 */
@Composable
internal fun HeldMessage(identity: Any?, content: @Composable () -> Unit) {
    if (!LocalHoldToRead.current) {
        content()
        return
    }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    val active = resumed && windowFocused
    val scroll = remember(identity, active) { ScrollState(0) }
    var holding by remember(identity, active) { mutableStateOf(false) }
    var pressingKey by remember(identity, active) { mutableStateOf(false) }
    Column {
        Box(
            Modifier.heightIn(min = 48.dp).widthIn(min = 116.dp)
                .onFocusChanged { if (!it.isFocused) pressingKey = false }
                .onKeyEvent {
                    if (!active || it.nativeKeyEvent.keyCode !in listOf(KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE)) return@onKeyEvent false
                    pressingKey = it.nativeKeyEvent.action == KeyEvent.ACTION_DOWN
                    true
                }
                .focusable(enabled = active)
                .pointerInput(identity, active) {
                    if (!active) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val press = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                        if (press.id != down.id || currentEvent.changes.size != 1) return@awaitEachGesture
                        scroll.dispatchRawDelta(-scroll.value.toFloat())
                        holding = true
                        try {
                            while (true) {
                                val pointer = awaitPointerEvent().changes.singleOrNull() ?: break
                                if (pointer.id != down.id || !pointer.pressed || pointer.isConsumed) break
                                // Allow long messages to be read with the same finger after the hold.
                                if (scroll.maxValue > 0) {
                                    scroll.dispatchRawDelta(-pointer.positionChange().y)
                                    pointer.consume()
                                }
                            }
                        } finally { holding = false }
                    }
                }.padding(horizontal = 8.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(if (active && (holding || pressingKey)) "Release to hide" else "Hold to read",
                style = MaterialTheme.typography.labelLarge, color = VxBlue)
        }
        if (active && (holding || pressingKey)) {
            val requester = remember(identity) { BringIntoViewRequester() }
            Column(Modifier.heightIn(max = 220.dp).bringIntoViewRequester(requester).verticalScroll(scroll)) {
                content()
            }
            LaunchedEffect(requester) {
                withFrameNanos {}
                requester.bringIntoView()
            }
        }
    }
}
