// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.os.Build
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.function.Consumer

internal enum class RecordingVisibility(val report: String) {
    Unsupported("Android 15 or newer is needed for recording visibility checks."),
    Unknown("Android did not return a recording status."),
    Visible("Android reports Messenger visible in a recording."),
    NotVisible("Android does not currently report Messenger visible in a recording.")
}

/**
 * Android reports visibility for our entire UID. Treat every positive as a stop.
 * Invisibility can also mean that the user went home. It never grants an unlock.
 * A separate observation for each activity fences callbacks left over after rotation.
 */
internal class RecordingWatch(private val supported: Boolean, private val stopMedia: () -> Unit) {
    internal inner class Source internal constructor(val cover: () -> Unit) {
        var reading = RecordingVisibility.Unknown
            private set

        @MainThread fun update(next: RecordingVisibility) {
            if (this !in active) return
            reading = next
            refresh()
        }
        @MainThread fun detach() {
            if (active.remove(this)) refresh()
        }
    }

    private val active = mutableSetOf<Source>()
    var status by mutableStateOf(if (supported) RecordingVisibility.Unknown else RecordingVisibility.Unsupported)
        private set
    var blocked by mutableStateOf(false)
        private set

    @MainThread fun subscribe(cover: () -> Unit): Source {
        val source = Source(cover)
        active.add(source)
        if (blocked) cover()
        refresh()
        return source
    }

    @MainThread private fun refresh() {
        status = when {
            !supported -> RecordingVisibility.Unsupported
            active.any { it.reading == RecordingVisibility.Visible } -> RecordingVisibility.Visible
            active.isEmpty() || active.any { it.reading != RecordingVisibility.NotVisible } -> RecordingVisibility.Unknown
            else -> RecordingVisibility.NotVisible
        }
        if (status == RecordingVisibility.Visible && !blocked) {
            blocked = true
            active.toList().forEach { it.cover() }
            stopMedia()
        }
    }

    @MainThread fun requestReturn(foreground: Boolean): Boolean {
        if (!foreground || !blocked || status != RecordingVisibility.NotVisible) return false
        blocked = false
        return true
    }
}

internal class MessengerScreenGuard(stopMedia: () -> Unit) {
    internal val watch = RecordingWatch(Build.VERSION.SDK_INT >= 35, stopMedia)
    val blocked get() = watch.blocked

    @MainThread fun attach(activity: ComponentActivity, cover: () -> Unit = {}) {
        if (Build.VERSION.SDK_INT < 35) return
        listen(activity, cover)
    }

    @RequiresApi(35)
    private fun listen(activity: ComponentActivity, cover: () -> Unit) {
        val manager = activity.getSystemService(WindowManager::class.java)
        val observer = object : DefaultLifecycleObserver {
            private var current: RecordingWatch.Source? = null
            private var listener: Consumer<Int>? = null
            fun register() {
                if (current != null) return
                val source = watch.subscribe(cover)
                current = source
                val callback = Consumer<Int> { state ->
                    source.update(when (state) {
                        WindowManager.SCREEN_RECORDING_STATE_VISIBLE -> RecordingVisibility.Visible
                        WindowManager.SCREEN_RECORDING_STATE_NOT_VISIBLE -> RecordingVisibility.NotVisible
                        else -> RecordingVisibility.Unknown
                    })
                }
                // Registration can fail on a vendor build. FLAG_SECURE stays on.
                // Never turn an unavailable reading into a negative reading.
                val initial = runCatching {
                    requireNotNull(manager).addScreenRecordingCallback(activity.mainExecutor, callback)
                }.getOrNull() ?: return
                listener = callback
                callback.accept(initial)
            }
            private fun unregister() {
                current?.detach()
                current = null
                listener?.let { old -> runCatching { manager?.removeScreenRecordingCallback(old) } }
                listener = null
            }
            override fun onStart(owner: LifecycleOwner) = register()
            override fun onStop(owner: LifecycleOwner) = unregister()
            override fun onDestroy(owner: LifecycleOwner) = unregister()
        }
        activity.lifecycle.addObserver(observer)
        observer.register()
    }
}

@Composable
internal fun ScreenRecordingCover(status: RecordingVisibility, onReturn: () -> Unit) {
    Surface(Modifier.fillMaxSize().testTag("screen_recording_cover"), color = VxInk) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp, vertical = 44.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterVertically)) {
            VxPinMark(false)
            Text("Messenger hidden", color = VxWhite, style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center)
            val clear = status == RecordingVisibility.NotVisible
            val explanation = when (status) {
                RecordingVisibility.Visible -> "Android reports that Messenger is visible in a screen recording. Stop sharing or recording your screen to return."
                RecordingVisibility.NotVisible -> "Android no longer reports Messenger in a recording. Check that sharing has stopped before you return."
                else -> "Android could not confirm that recording has stopped. Stop sharing, then leave and reopen Messenger to check again."
            }
            Text(explanation, color = VxWhite, textAlign = TextAlign.Center)
            Text("Private screens have closed. Any active Messenger call has ended.",
                color = VxMuted, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onReturn, enabled = clear,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("recording_return")) {
                Text("Return to Messenger")
            }
        }
    }
}
