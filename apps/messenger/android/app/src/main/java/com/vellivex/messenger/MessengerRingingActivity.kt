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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Brush
import androidx.compose.runtime.LaunchedEffect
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
    private var reviewOnResume = false
    private var group by mutableStateOf(false)
    private var video by mutableStateOf(false)
    private var answering by mutableStateOf(false)
    private var privacy by mutableStateOf<DirectCallPrivacy?>(null)
    private var alwaysRelay by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.protectVellivexContent()
        app.screenGuard.attach(this)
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
            if (app.screenGuard.blocked) {
                LaunchedEffect(Unit) { finish() }
                return@setContent
            }
            VxTheme {
                Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(VxRaised, VxInk)))
                    .safeDrawingPadding().padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    val mode = if (video) "video" else "voice"
                    // Keep Answer and Decline in reach in landscape and with large text.
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                        Text(if (group) "Incoming group $mode call" else "Incoming Vellivex $mode call",
                            textAlign = TextAlign.Center, color = VxWhite, style = MaterialTheme.typography.headlineMedium)
                        privacy?.let { CallPrivacyControl(it, alwaysRelay, locked = true) }
                        VxPinMark(false)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = ::decline, enabled = !answering,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = VxCoral),
                            modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text("Decline") }
                        Button(onClick = ::answer, enabled = !answering,
                            modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text("Answer") }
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

    override fun onPostResume() {
        super.onPostResume()
        if (reviewOnResume) {
            reviewOnResume = false
            answer()
        }
    }

    private data class Ring(val video: Boolean, val expiresAt: Long, val group: Boolean,
        val privacy: DirectCallPrivacy? = null)

    private fun liveCall(intent: Intent): Ring? {
        if (app.emergency.lock.quietUntilPin || app.emergency.phase().blocksMessenger || !app.alertPreferences.enabled.value ||
            !app.alertPreferences.callsAllowedNow()) return null
        val state = app.repository.state.value
        val self = state.userId ?: return null
        val direct = app.repository.incomingCall.value
        val id = MessengerCallNotifications.ringingCallId(intent)
        if (id != null) return direct?.takeIf {
            it.callId == id && app.calls.current == null && !app.calls.groupCallActive &&
                state.allowsRinging(it, System.currentTimeMillis()) && state.permitsIncomingAnswer(it) &&
                !app.alertPreferences.isMuted(self, it.roomId)
        }?.let { Ring(it.video, it.expiresAt, false, app.calls.privacy.forInvite(it, app.alertPreferences.relayOnly)) }

        val groupId = MessengerGroupCallNotifications.ringingCallId(intent) ?: return null
        if (direct != null || app.calls.current != null || app.calls.groupCallActive) return null
        val event = app.repository.incomingGroupCall.value ?: return null
        val call = event.call
        if (!event.isInvitation || !call.current() || call.id != groupId || event.sender == self ||
            call.members.none { it.userId == self } || state.rooms.none(call.binding::matches) ||
            app.alertPreferences.isMuted(self, call.roomId)) return null
        return Ring(call.video, call.expiresAt, true)
    }

    private fun bindCall(intent: Intent): Boolean {
        watch?.cancel()
        timeout?.cancel()
        val call = liveCall(intent)
        if (call == null) {
            finish()
            return false
        }
        group = call.group
        video = call.video
        privacy = call.privacy
        alwaysRelay = app.alertPreferences.relayOnly
        answering = false
        reviewOnResume = call.group && MessengerGroupCallNotifications.requestsReview(intent)
        watch = lifecycleScope.launch {
            combine(app.repository.incomingCall, app.repository.incomingGroupCall, app.repository.state,
                app.alertPreferences.alertRevision, app.alertPreferences.enabled) { _, _, _, _, _ ->
                liveCall(intent) != null
            }.collect {
                if (!it) finish()
                else alwaysRelay = app.alertPreferences.relayOnly
            }
        }
        timeout = lifecycleScope.launch {
            delay((call.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
            finish()
        }
        return true
    }

    private fun answer() {
        if (app.screenGuard.blocked) {
            finish()
            return
        }
        if (answering || isFinishing || isDestroyed) return
        val request = intent
        if (liveCall(request) == null) { finish(); return }
        answering = true
        fun openMessenger() {
            if (isFinishing || isDestroyed || intent !== request) return
            if (app.screenGuard.blocked) {
                finish()
                return
            }
            val alert = liveCall(request)
            if (alert != null) {
                val next = if (alert.group) MessengerGroupCallNotifications.reviewFromRinging(this, request)
                    else MessengerCallNotifications.answerFromRinging(this, request)
                next?.let(::startActivity)
            }
            finish()
        }
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = openMessenger()
                override fun onDismissCancelled() { if (intent === request) answering = false }
                override fun onDismissError() { if (intent === request) answering = false }
            })
        } else openMessenger()
    }

    private fun decline() {
        if (answering || isFinishing || isDestroyed) return
        val alert = liveCall(intent)
        if (alert != null) {
            val next = if (alert.group) MessengerGroupCallNotifications.declineFromRinging(this, intent)
                else MessengerCallNotifications.declineFromRinging(this, intent)
            next?.let(::startService)
        }
        finish()
    }
}
