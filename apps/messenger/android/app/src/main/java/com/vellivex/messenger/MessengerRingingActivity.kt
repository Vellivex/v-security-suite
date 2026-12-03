package com.vellivex.messenger

import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** A private call card may appear over the keyguard. All Messenger content remains in MainActivity. */
class MessengerRingingActivity : ComponentActivity() {
    private val app get() = application as MessengerApplication
    private var watch: Job? = null
    private var timeout: Job? = null
    private var video by mutableStateOf(false)
    private var answering by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        if (!bindCall(intent)) return
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (video) "Incoming Vellivex video call" else "Incoming Vellivex voice call",
                        color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.headlineMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        OutlinedButton(onClick = ::decline, enabled = !answering) { Text("Decline") }
                        Button(onClick = ::answer, enabled = !answering) { Text("Answer") }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bindCall(intent)
    }

    private fun liveCall(intent: Intent): MessengerCallInvite? {
        val id = MessengerCallNotifications.ringingCallId(intent) ?: return null
        if (app.emergency.phase().blocksMessenger || !app.alertPreferences.enabled.value) return null
        val call = app.repository.incomingCall.value ?: return null
        return call.takeIf { it.callId == id && it.callee == app.repository.state.value.userId &&
            it.expiresAt > System.currentTimeMillis() && !app.alertPreferences.isMuted(it.callee, it.roomId) }
    }

    private fun bindCall(intent: Intent): Boolean {
        watch?.cancel()
        timeout?.cancel()
        val call = liveCall(intent)
        if (call == null) {
            finish()
            return false
        }
        video = call.video
        answering = false
        watch = lifecycleScope.launch {
            combine(app.repository.incomingCall, app.alertPreferences.revision, app.alertPreferences.enabled) { _, _, _ ->
                liveCall(intent) != null
            }.collect { if (!it) finish() }
        }
        timeout = lifecycleScope.launch {
            delay((call.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
            finish()
        }
        return true
    }

    private fun answer() {
        val request = intent
        if (liveCall(request) == null) { finish(); return }
        answering = true
        fun openMessenger() {
            if (isFinishing || isDestroyed || intent !== request) return
            if (liveCall(request) != null) MessengerCallNotifications.answerFromRinging(this, request)?.let(::startActivity)
            finish()
        }
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = openMessenger()
                override fun onDismissCancelled() { answering = false }
                override fun onDismissError() { answering = false }
            })
        } else openMessenger()
    }

    private fun decline() {
        if (liveCall(intent) != null) MessengerCallNotifications.declineFromRinging(this, intent)?.let(::startService)
        finish()
    }
}
