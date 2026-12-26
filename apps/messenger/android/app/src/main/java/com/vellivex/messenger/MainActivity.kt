package com.vellivex.messenger

import android.app.Application
import android.Manifest
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.fragment.app.FragmentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.annotation.MainThread
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Ink = VxInk
private val Surface = VxPanel
private val Accent = VxBlue
private val Muted = VxMuted
private const val RECOVERED_HISTORY_NOTE = "Your recovery key restores your account’s encryption keys. In this alpha, it may not restore any earlier messages."

class MessengerApplication : Application() {
    val repository by lazy { MatrixRepository(this) }
    internal val emergency by lazy { MessengerEmergencyCoordinator(this) }
    internal val calls by lazy { MessengerActiveCalls(this) }
    internal val screenGuard by lazy {
        MessengerScreenGuard {
            calls.end()
            calls.recents.clear()
            runCatching { MessengerPrivateClipboard.clearOwned(this) }
            runCatching { alertPreferences.hideShownPreviewForAppLock() }
        }
    }
    internal val alertPreferences by lazy { MessengerAlertPreferences(this) }

    override fun onCreate() {
        super.onCreate()
        // The isolated PDF renderer must not initialise account, call or erasure services.
        if (android.os.Build.VERSION.SDK_INT >= 28 && android.os.Process.isIsolated()) return
        // Set the process policy before a player, WebView or call can start playback.
        if (Build.VERSION.SDK_INT >= 29) runCatching {
            getSystemService(android.media.AudioManager::class.java)
                ?.setAllowedCapturePolicy(android.media.AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        }
        scheduleRetiredHardenedCleanup(this)
        clearMessengerVoiceDrafts(this)
        runCatching { clearInterruptedHistoryChecks(java.io.File(noBackupFilesDir, "messenger/default")) }
        initializeMessengerPlatform(this)
        emergency.resumePending()
    }
}

internal enum class SignInInputError(val message: String) {
    Email("Enter a valid email address."),
    Server("Enter the HTTPS address of the Vellivex messaging service."),
    Code("Enter the eight-digit email code."),
}

class MessengerViewModel(application: Application) : AndroidViewModel(application) {
    val repository = (application as MessengerApplication).repository
    var signInEmail by mutableStateOf("")
    var serverAddress by mutableStateOf(BuildConfig.PRODUCTION_SERVER_URL)
    internal var signInInputError by mutableStateOf<SignInInputError?>(null)
        private set
    var authenticationPending by mutableStateOf(false)
        private set
    var recoveryKeyToSave by mutableStateOf<String?>(null)
        private set

    init { if (!(application as MessengerApplication).emergency.phase().blocksMessenger) restoreSignInSession() }

    @MainThread
    fun requestSignInCode(): Boolean {
        if (!repository.state.value.canStartSignIn || repository.state.value.codeRequested) return false
        val email = signInEmail.trim()
        val server = serverAddress.trim()
        val error = when {
            !isValidMessengerEmail(email) -> SignInInputError.Email
            server.isBlank() -> SignInInputError.Server
            else -> null
        }
        return submitAuthentication(error) { requestCode(server, email) }
    }

    @MainThread
    fun resendSignInCode(onSent: () -> Unit): Boolean {
        if (!repository.state.value.codeRequested) return false
        return submitAuthentication(null) {
            if (resendCode() != null) onSent()
        }
    }

    @MainThread
    fun changeSignInEmail(onChanged: () -> Unit): Boolean {
        if (!repository.state.value.canStartSignIn) return false
        val address = repository.state.value.pendingSignInEmail ?: return false
        return submitAuthentication(null) {
            if (discardSignInChallenge()) {
                signInEmail = address
                onChanged()
            }
        }
    }

    @MainThread
    fun verifySignInCode(code: String): Boolean {
        if (!repository.state.value.codeRequested) return false
        val error = if (code.length != 8 || code.any { it !in '0'..'9' }) SignInInputError.Code else null
        return submitAuthentication(error) { verifyCode(code) }
    }

    @MainThread
    fun restoreSignInSession() {
        submitAuthentication(null) { restore() }
    }

    internal fun clearSignInInputError(error: SignInInputError) {
        if (signInInputError == error) signInInputError = null
    }

    @MainThread
    fun createRecoveryKey() = submitRecovery {
        prepareRecoveryKey()?.let { recoveryKeyToSave = it }
    }

    @MainThread
    fun saveRecoveryKey(lastFour: String) = submitRecovery {
        if (confirmRecoveryKeySaved(lastFour)) recoveryKeyToSave = null
    }

    @MainThread
    fun restoreRecoveryKey(key: String, onRestored: () -> Unit) = submitRecovery {
        if (recoverWithKey(key)) {
            recoveryKeyToSave = null
            onRestored()
        }
    }

    @MainThread
    fun recheckRecovery() = submitRecovery { checkRecovery() }

    fun forgetRecoveryKeyDisplay() {
        recoveryKeyToSave = null
    }

    private fun submitRecovery(action: suspend MatrixRepository.() -> Unit): Boolean {
        val state = repository.state.value
        if (authenticationPending || state.busy || state.userId == null || state.recovery == MessengerRecovery.Ready) return false
        return launchAccountAction(action)
    }

    private fun submitAuthentication(error: SignInInputError?, action: suspend MatrixRepository.() -> Unit): Boolean {
        val state = repository.state.value
        if (authenticationPending || state.busy || state.userId != null) return false
        signInInputError = error
        if (error != null) return false
        return launchAccountAction(action)
    }

    private fun launchAccountAction(action: suspend MatrixRepository.() -> Unit): Boolean {
        authenticationPending = true
        viewModelScope.launch {
            try {
                repository.action()
            } finally {
                authenticationPending = false
            }
        }
        return true
    }

    fun run(action: suspend MatrixRepository.() -> Unit) { viewModelScope.launch { repository.action() } }
    var creatingGroup by mutableStateOf(false)
        private set

    internal fun createGroup(name: String, invitees: List<GroupInviteContact>, created: (String) -> Unit) {
        if (creatingGroup) return
        creatingGroup = true
        viewModelScope.launch {
            try {
                repository.createPrivateGroup(name, invitees)?.let(created)
            } finally {
                creatingGroup = false
            }
        }
    }

    fun send(text: String, accepted: () -> Unit) { viewModelScope.launch { if (repository.sendMessage(text)) accepted() } }
}

class MainActivity : FragmentActivity() {
    private val coordinator get() = (application as MessengerApplication).emergency
    private val appLock get() = coordinator.lock
    private val screenGuard get() = (application as MessengerApplication).screenGuard
    private var erasurePhase by mutableStateOf(ErasurePhase.Unavailable)
    private var erasureMessage by mutableStateOf<String?>(null)
    private var clearedForErasure = false
    private lateinit var biometric: MessengerBiometricUnlock
    private var locked by mutableStateOf(true)
    private var coverInbox by mutableStateOf(false)
    private var lockReady by mutableStateOf(false)

    private fun silenceWhileLocked() {
        val app = application as MessengerApplication
        app.calls.end()
        app.calls.recents.clear()
        callGesture.id = null
        callGesture.link = null
        invitedContact = null
        MessengerCallNotifications.invalidate()
        MessengerGroupCallNotifications.invalidate()
        val notifications = getSystemService(android.app.NotificationManager::class.java)
        notifications?.cancel(MessengerBackgroundSyncService.INCOMING_MESSAGE_NOTIFICATION_ID)
        notifications?.cancel(MessengerCallNotifications.ID)
        notifications?.cancel(MessengerGroupCallNotifications.ID)
        dismissDayNotifications(this)
        dismissOfficeNotifications(this)
        dismissWorldNotifications(this)
        runCatching { MessengerPrivateClipboard.clearOwned(this) }
    }

    private fun instantLock() {
        if (locked || !appLock.enabled) return
        vGuardSettings.clear()
        coverChat()
        lockWhenAway("Messenger is locked.")
        val muted = appLock.lockdown()
        silenceWhileLocked()
        if (!muted) lockNote = "Messenger locked. Could not save the alert pause."
    }

    private fun showCover(generation: Long) {
        if (!locked || generation != gateGeneration || !resumed || isFinishing || isDestroyed ||
            coordinator.phase().blocksMessenger || !appLock.quietUntilPin || !appLock.decoyEnabled) return
        vGuardSettings.clear()
        lockWhenAway()
        silenceWhileLocked()
        lockNote = null
        coverInbox = true
    }
    private var biometricMessage by mutableStateOf<String?>(null)
    private var gateGeneration by mutableLongStateOf(0L)
    private var entranceGeneration by mutableStateOf<Long?>(null)
    // Set only by an actual foreground PIN or biometric unlock. The call-only
    // screen, a cold start without App Lock and the emergency route cannot mint it.
    private var historyUnlock by mutableStateOf<String?>(null)
    private var activeTextDrafts: MessengerTextDrafts? = null
    internal val callGesture get() = ViewModelProvider(this)[MessengerCallAnswerGesture::class.java]
    private val pickerState get() = ViewModelProvider(this)[MessengerPickerState::class.java]
    private val mediaPickers = MessengerMediaPickers(this) { if (coordinator.phase().blocksMessenger) null else pickerState }
    internal val toolFilePickers = MessengerToolFilePickers(this) {
        if (coordinator.phase().blocksMessenger) null else ViewModelProvider(this)[MessengerToolFileState::class.java]
    }
    internal val historyPicker = HistoryPicker(this)
    internal val vGuardSettings = VGuardSettingsReview(this) { owner ->
        (application as MessengerApplication).vGuardVisitGrant(owner)
    }
    private var resumed by mutableStateOf(false)
    private var privacyCover by mutableStateOf<View?>(null)
    private var originalAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var lockNote by mutableStateOf<String?>(null)
    private var recheckOnReturn = false
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                vGuardSettings.clear()
                runCatching { MessengerPrivateClipboard.clearOwned(this@MainActivity) }
                (application as MessengerApplication).calls.leaveScreen()
                activeTextDrafts?.clear()
                lockWhenAway("The phone screen turned off.")
            }
        }
    }

    private fun coverForRecording() {
        vGuardSettings.clear()
        // Cover the current view immediately. The next composition removes all
        // chat, PIN, dialog and call content, including all their input handlers.
        if (resumed) coverChat(force = true)
        callGesture.id = null
        callGesture.link = null
        invitedContact = null
        activeTextDrafts?.clear()
        lockWhenAway("Messenger was visible in a recording.")
    }

    private fun coverChat(force: Boolean = false) {
        if (privacyCover != null || (!force && (!appLock.enabled || locked))) return
        val content = findViewById<ViewGroup>(android.R.id.content) ?: return
        originalAccessibility = content.importantForAccessibility
        content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        privacyCover = View(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            isClickable = true
            content.addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }

    private fun uncoverChat() {
        val cover = privacyCover ?: return
        (cover.parent as? ViewGroup)?.let { content ->
            content.removeView(cover)
            content.importantForAccessibility = originalAccessibility
        }
        privacyCover = null
    }

    private fun lockWhenAway(reason: String = "Messenger went into the background.") {
        (application as MessengerApplication).calls.recents.clear()
        coverInbox = false
        if (!locked || lockNote == null) lockNote = reason

        historyUnlock = null
        entranceGeneration = null
        recheckOnReturn = true
        gateGeneration++
        biometric.cancel()
        biometricMessage = null
        locked = erasurePhase.blocksMessenger || appLock.enabled
        if (locked) activeTextDrafts?.clear()
        MessengerBackgroundSyncService.setAppVisible(false)
    }

    private fun unlock(generation: Long) {
        readErasurePhase()
        if (screenGuard.blocked || erasurePhase.blocksMessenger || generation != gateGeneration || !locked || !resumed || isFinishing || isDestroyed || appLock.quietUntilPin) return
        if (getSystemService(android.os.PowerManager::class.java)?.isInteractive != true ||
            getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false) return
        val app = application as MessengerApplication
        entranceGeneration = generation.takeIf {
            playUnlockMotion(resumed, android.animation.ValueAnimator.areAnimatorsEnabled(),
                app.repository.incomingCall.value != null, app.calls.current != null,
                callGesture.id != null || callGesture.link != null)
        }
        biometricMessage = null
        historyUnlock = appLock.historyEnrolment
        coverInbox = false
        lockReady = appLock.enabled
        locked = false
        lockNote = null
        MessengerBackgroundSyncService.setAppVisible(true)
    }

    // Accessing this getter creates a VM, so call it only when the erasure gate permits normal operation.
    private val model: MessengerViewModel get() = ViewModelProvider(this)[MessengerViewModel::class.java]
    private var invitedContact by mutableStateOf<String?>(null)

    private fun receiveInvitation(intent: Intent) {
        if (screenGuard.blocked) {
            setIntent(Intent(Intent.ACTION_MAIN).setClass(this, MainActivity::class.java))
            return
        }
        if (erasurePhase.blocksMessenger) return
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
            if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) pickerState.shares.offer(this, intent)
            setIntent(Intent(Intent.ACTION_MAIN).setClass(this, MainActivity::class.java))
            return
        }
        MessengerCallNotifications.answerRequest(intent)?.let { id ->
            // Only carry a gesture for a call that is actually ringing on this account.
            if ((application as MessengerApplication).repository.incomingCall.value?.callId == id) callGesture.id = id
        }
        if (intent.action == Intent.ACTION_VIEW) {
            val callLink = intent.dataString?.let { MessengerCallLink.parse(it) }
            callGesture.link = callLink
            if (callLink != null) {
                invitedContact = null
                return
            }
            intent.dataString?.let { raw ->
                if (ContactInvite.parse(raw) != null || parseGroupLink(raw) != null) {
                    invitedContact = raw.takeIf { intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 }
                    setIntent(Intent(Intent.ACTION_MAIN).setClass(this, MainActivity::class.java))
                } else vellivexInvitationContact(raw)?.let { invitedContact = it }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        vGuardSettings.clear()
        super.onNewIntent(intent)
        readErasurePhase()
        receiveInvitation(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (screenGuard.blocked || coordinator.phase().blocksMessenger) {
            // No draft, invitation or navigation state belongs on the erased screen.
            outState.clear()
        } else invitedContact?.takeUnless { ContactInvite.parse(it) != null || parseGroupLink(it) != null }
            ?.let { outState.putString("invitedContact", it) }
    }

    override fun onResume() {
        super.onResume()
        readErasurePhase()
        if (appLock.enabled && (getSystemService(android.os.PowerManager::class.java)?.isInteractive != true ||
                getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false)) {
            lockWhenAway("The phone screen is locked.")
        }
        if (!locked && appLock.quietUntilPin) lockWhenAway()
        vGuardSettings.resume()
        if (recheckOnReturn) {
            locked = erasurePhase.blocksMessenger || appLock.enabled
            recheckOnReturn = false
        }
        resumed = true
        MessengerBackgroundSyncService.setAppVisible(!screenGuard.blocked && !erasurePhase.blocksMessenger && !locked)
    }

    // Check the durable record at security boundaries as well as when workers publish a phase change.
    private fun readErasurePhase() {
        val next = coordinator.phase()
        if (next.blocksMessenger) {
            vGuardSettings.clear()
            historyUnlock = null
            entranceGeneration = null
            if (!clearedForErasure) {
                (application as MessengerApplication).calls.end()
                clearedForErasure = true
                activeTextDrafts?.clear()
                gateGeneration++
                biometric.cancel()
                // Keep launcher identity for Android lifecycle tracking. Drop all payloads,
                // including an invitation URI, extras, ClipData and nested selector intents.
                setIntent(intent.cloneFilter().apply { setDataAndType(null, type) })
                viewModelStore.clear()
            }
            locked = true
            biometricMessage = null
            invitedContact = null
            MessengerBackgroundSyncService.setAppVisible(false)
        } else if (clearedForErasure) {
            clearedForErasure = false
            locked = appLock.enabled
        }
        if (erasurePhase != next) erasureMessage = null
        erasurePhase = next
    }

    private fun retryErasure() {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    when (coordinator.phase()) {
                        ErasurePhase.PendingServer, ErasurePhase.NeedsAttention -> coordinator.ticket.retryServer()
                        else -> coordinator.resumePending()
                    }
                }
                erasureMessage = null
            } catch (_: MessengerFailure) {
                erasureMessage = "Messenger could not retry yet. Keep it installed and try again."
            }
            readErasurePhase()
        }
    }

    private fun offerUninstall(automatic: Boolean) {
        if (!resumed || coordinator.phase() != ErasurePhase.Completed || coordinator.ticket.isVoluntaryClosure()) return
        val prefs = getSharedPreferences("messenger_erasure_ui", MODE_PRIVATE)
        val alreadyOffered = prefs.getBoolean("offered_uninstall", false)
        if (automatic && alreadyOffered) return
        // Only a visible, user-confirmed Android uninstall of this specific application is requested.
        // Persist the offer before leaving the activity, so cancelling never launches a prompt loop.
        if (!alreadyOffered && !prefs.edit().putBoolean("offered_uninstall", true).commit() && automatic) return
        try {
            startActivity(Intent(Intent.ACTION_DELETE, Uri.fromParts("package", packageName, null)))
        } catch (_: android.content.ActivityNotFoundException) {
            erasureMessage = "Open Android’s App info for Vellivex and tap Uninstall."
        } catch (_: SecurityException) {
            erasureMessage = "Android could not open the uninstall prompt. Open App info for Vellivex to uninstall it."
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (erasurePhase == ErasurePhase.Completed) offerUninstall(automatic = true)
    }

    // Android can give a leave hint while Messenger is still visible under a permission
    // prompt. Pause covers the chat. A full stop or screen-off requires authentication.

    override fun onStop() {
        if (!isChangingConfigurations && !erasurePhase.blocksMessenger) callGesture.id = null
        lockWhenAway()
        super.onStop()
    }

    override fun onDestroy() {
        vGuardSettings.clear()
        unregisterReceiver(screenOff)
        toolFilePickers.detach()
        biometric.cancel()
        super.onDestroy()
    }

    override fun onPause() {
        (application as MessengerApplication).calls.leaveScreen()
        coverChat()
        entranceGeneration = null
        resumed = false
        // Opt-in immediate mode covers multi-window switches and system prompts.
        vGuardSettings.paused()
        if (coverInbox || (!locked && (appLock.lockOnPause ||
                (vGuardSettings.visit != null && appLock.enabled)))) lockWhenAway()
        MessengerBackgroundSyncService.setAppVisible(false)
        super.onPause()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        biometric = MessengerBiometricUnlock(this)
        lockReady = appLock.enabled
        readErasurePhase()
        if (!erasurePhase.blocksMessenger) toolFilePickers.restorePending()
        locked = erasurePhase.blocksMessenger || appLock.enabled
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        screenGuard.attach(this, ::coverForRecording)
        if (savedInstanceState != null && !erasurePhase.blocksMessenger && !screenGuard.blocked) invitedContact = savedInstanceState.getString("invitedContact")
        if (savedInstanceState == null || intent.action !in setOf(Intent.ACTION_VIEW, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE))
            receiveInvitation(intent)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.protectVellivexContent()
        if (savedInstanceState != null) lockNote = "Android reopened Messenger."
        setContent {
            val cover = privacyCover
            if (cover != null && resumed) SideEffect {
                if (resumed && privacyCover === cover) uncoverChat()
            }
            VxTheme {
                val erasureRevision by MessengerErasure.revision.collectAsStateWithLifecycle()
                LaunchedEffect(erasureRevision) { readErasurePhase() }
                val silenceRevision by appLock.silenceEvents.collectAsStateWithLifecycle()
                LaunchedEffect(silenceRevision) {
                    if (!locked && appLock.quietUntilPin) lockWhenAway()
                }
                if (screenGuard.blocked) {
                    ScreenRecordingCover(screenGuard.watch.status) {
                        if (screenGuard.watch.requestReturn(resumed && hasWindowFocus() && !isFinishing && !isDestroyed)) {
                            readErasurePhase()
                            lockWhenAway("Messenger was visible in a recording.")
                            MessengerBackgroundSyncService.setAppVisible(!locked && !erasurePhase.blocksMessenger)
                        }
                    }
                } else if (erasurePhase.blocksMessenger) {
                    MessengerEmergencyStatusScreen(erasurePhase, onRetry = ::retryErasure,
                        onUninstall = { offerUninstall(automatic = false) }, message = erasureMessage,
                        onFinish = if (erasurePhase == ErasurePhase.Completed && coordinator.ticket.isVoluntaryClosure()) ({
                            lifecycleScope.launch {
                                try {
                                    withContext(Dispatchers.IO) { coordinator.ticket.dismissCompleted() }
                                } catch (_: MessengerFailure) {
                                    erasureMessage = "Messenger could not return to sign-in. Keep it installed and tap Done again."
                                }
                                readErasurePhase()
                            }
                        }) else null)
                    if (erasurePhase == ErasurePhase.Completed) LifecycleResumeEffect(Unit) {
                        offerUninstall(automatic = true)
                        onPauseOrDispose { }
                    }
                } else if (coverInbox && locked) {
                    CoverInbox { lockWhenAway() }
                } else {
                    val app = application as MessengerApplication
                    val alertsEnabled by app.alertPreferences.enabled.collectAsStateWithLifecycle()
                    val incoming by app.repository.incomingCall.collectAsStateWithLifecycle()
                    val current = app.calls.current
                    val callOnly = locked && (incoming != null || current != null) &&
                        remember(gateGeneration, incoming?.callId, current?.ticket) { appLock.allowCallAnswer }
                    val answering = incoming != null && incoming?.callId == callGesture.id
                    // Hold the display only during an intentional call interaction. The power
                    // button still works. A connected voice call can continue screen-off.
                    val stayAwake = resumed && (answering || (incoming != null && (!locked || (callOnly && alertsEnabled))) ||
                        (current != null && (current.connectedAt == null || (current.invite.video &&
                            (!locked || (callOnly && current.invite.callee == current.self))))))
                    if (stayAwake) DisposableEffect(window) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                    }
                    if (!locked || alertsEnabled) RestoreBackgroundAlerts(model)
                    val visit = vGuardSettings.visit
                    val interrupt = visit != null && (incoming != null || current != null || app.calls.groupCallActive ||
                        callGesture.id != null || callGesture.link != null || appLock.quietUntilPin)
                    if (visit != null && interrupt) SideEffect { vGuardSettings.clear() }
                    if (visit != null && !interrupt && (!locked || visit.visibleBeforeUnlock())) {
                        key(visit) { vGuardSettings.Render(visit, resumed, locked) }
                    } else if (locked) {
                        val generation = gateGeneration
                        key(generation) {
                            MessengerLockedScreen(
                                store = appLock,
                                canUseBiometrics = appLock.biometricEnabled && biometric.available(),
                                onBiometricUnlock = {
                                    biometric.unlock(
                                        onSuccess = { if (appLock.biometricEnabled) unlock(generation) },
                                        onError = { if (generation == gateGeneration) biometricMessage = it },
                                    )
                                },
                                checkPin = coordinator::unlock,
                                onPinUnlocked = { unlock(generation) },
                                onCover = { showCover(generation) },
                                onEmergencyTriggered = { readErasurePhase(); coordinator.resumePending() },
                                biometricMessage = biometricMessage,
                                lockNote = lockNote,
                            )
                        }
                        // Answer never calls unlock(), never constructs an inbox, and never
                        // carries a new grant to another call. Android's keyguard still applies.
                        if (callOnly) {
                            val state by app.repository.state.collectAsStateWithLifecycle()
                            val self = state.userId
                            if (self != null && state.recovery == MessengerRecovery.Ready) key(self) {
                                MessengerCallHost(self, emptyList(), app.repository, resumed,
                                    outgoing = null, clearOutgoing = {}, answerCallId = callGesture.id,
                                    clearAnswer = { callGesture.id = null },
                                    onStatus = { lockNote = it }, restricted = true)
                            }
                        }
                    } else {
                        val entrance = entranceGeneration
                        val show = entrance != null && entrance == gateGeneration &&
                            playUnlockMotion(resumed, android.animation.ValueAnimator.areAnimatorsEnabled(),
                                incoming != null, current != null, callGesture.id != null || callGesture.link != null)
                        // A call or pause cancels the effect permanently for this unlock.
                        if (!show && entrance != null) SideEffect {
                            if (entranceGeneration == entrance) entranceGeneration = null
                        }
                        Box(Modifier.fillMaxSize()) {
                            Box(if (show) Modifier.clearAndSetSemantics { } else Modifier) {
                                CompositionLocalProvider(LocalInstantLock provides (if (lockReady) ::instantLock else null)) {
                                MessengerApp(model, invitedContact, clearInvitation = { invitedContact = null },
                                    registerDrafts = { activeTextDrafts = it },
                                    callForeground = resumed, answerCallId = callGesture.id, clearAnswer = { callGesture.id = null },
                                    appLock = appLock, biometric = biometric, mediaPickers = mediaPickers, pickerState = pickerState,
                                    historyUnlock = historyUnlock,
                                    onAppLockChanged = {
                                        if (historyUnlock != appLock.historyEnrolment) historyUnlock = null
                                        if (appLock.enabled) (application as MessengerApplication).alertPreferences.hideShownPreviewForAppLock()
                                        lockReady = appLock.enabled
                                        if (!resumed || recheckOnReturn) lockWhenAway()
                                    })
                                }
                            }
                            if (show) key(entrance) {
                                MessengerUnlockEntrance {
                                    if (entranceGeneration == entrance) entranceGeneration = null
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// Receiving generic alerts uses the existing opt-in even when the inbox is locked.
@Composable
private fun RestoreBackgroundAlerts(model: MessengerViewModel) {
    val context = LocalContext.current
    val state by model.repository.state.collectAsStateWithLifecycle()
    val settings = (context.applicationContext as MessengerApplication).alertPreferences
    val requested by settings.enabled.collectAsStateWithLifecycle()
    // A saved session may still need its network when the app is reopened after a
    // reboot or an app update. Do not turn alerts back on if the user opted out.
    val restorable = state.needsSessionRestore || state.recovery == MessengerRecovery.Ready
    LifecycleResumeEffect(requested, restorable) {
        if (requested && restorable && !MessengerBackgroundSyncService.running.value) {
            MessengerBackgroundSyncService.resumeIfEnabled(context)
        }
        onPauseOrDispose {}
    }
}

@Composable
private fun MessengerApp(model: MessengerViewModel, invitedContact: String?, clearInvitation: () -> Unit,
    registerDrafts: (MessengerTextDrafts?) -> Unit,
    callForeground: Boolean, answerCallId: String?, clearAnswer: () -> Unit,
    appLock: MessengerAppLockStore, biometric: MessengerBiometricUnlock, mediaPickers: MessengerMediaPickers,
    pickerState: MessengerPickerState, historyUnlock: String?, onAppLockChanged: () -> Unit) {
    val state by model.repository.state.collectAsStateWithLifecycle()
    val alertsRunning by MessengerBackgroundSyncService.running.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val alertSettings = (context.applicationContext as MessengerApplication).alertPreferences
    val alertsRequested by alertSettings.enabled.collectAsStateWithLifecycle()
    var alertsAllowed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var showProfile by remember { mutableStateOf(false) }
    var deleteAccount by remember(state.userId) { mutableStateOf(false) }
    var showAppLock by remember { mutableStateOf(false) }
    var showNewChat by remember { mutableStateOf(false) }
    var showNewGroup by remember(state.userId) { mutableStateOf(false) }
    var activePrivate by remember(state.userId,state.recovery) { mutableStateOf<String?>(null) }
    val privateRosters by model.repository.rosterGroups.collectAsStateWithLifecycle()
    LaunchedEffect(state.userId,state.recovery,state.connection) {
        if (state.recovery == MessengerRecovery.Ready && state.connection == MessengerConnection.Synced)
            model.repository.privateGroups()
    }
    LaunchedEffect(privateRosters,activePrivate) {
        if (privateRosters.none { it.id == activePrivate }) activePrivate = null
    }
    var showMediaSettings by remember { mutableStateOf(false) }
    var showHistory by remember(state.userId) { mutableStateOf(false) }
    var showNearby by remember(state.userId, state.hasSavedSession) { mutableStateOf(false) }
    var showTools by remember(state.userId) { mutableStateOf(false) }
    var toolsInput by remember(state.userId) { mutableStateOf<String?>(null) }
    var chooseRecipientFor by remember(state.userId) { mutableStateOf<String?>(null) }
    var stagedPackage by remember(state.userId) { mutableStateOf<Pair<String, String>?>(null) }
    var signOut by remember { mutableStateOf(false) }
    val canUseMessages = state.recovery == MessengerRecovery.Ready
    val inboxOwner = state.userId?.takeIf { canUseMessages }
    val textDrafts = rememberMessengerTextDrafts(state, registerDrafts)
    val inboxScope = rememberCoroutineScope()
    val inboxController = remember(model.repository, inboxOwner) {
        inboxOwner?.let { owner -> InboxController(owner, model.repository) { task -> inboxScope.launch { task() } } }
    }
    LaunchedEffect(inboxController) { inboxController?.load() }
    val snackbars = remember { SnackbarHostState() }
    val updateCheck = rememberUpdateCheck(inboxOwner,
        callForeground && !showProfile && !showNearby && !showHistory && !showAppLock && !showTools &&
            state.selectedRoomId == null && state.connection == MessengerConnection.Synced,
        alertSettings, snackbars) { showProfile = true }
    var outgoingGroupCall by remember(state.userId) { mutableStateOf<Pair<String, Boolean>?>(null) }
    var outgoingCall by remember(state.userId) { mutableStateOf<MessengerCallInvite?>(null) }
    val startAlerts = {
        alertsAllowed = MessengerBackgroundSyncService.canShowNotifications(context)
        if (!MessengerBackgroundSyncService.start(context)) scope.launch {
            snackbars.showSnackbar("Alerts could not start. Check Android notification settings in your profile.")
        }
        Unit
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) startAlerts() else alertsAllowed = false
    }
    LifecycleResumeEffect(alertsRequested, canUseMessages) {
        alertsAllowed = MessengerBackgroundSyncService.canShowNotifications(context)
        onPauseOrDispose {}
    }
    val toolFiles = (androidx.activity.compose.LocalActivity.current as? MainActivity)?.toolFilePickers?.state
    val returnedToolFile = toolFiles?.result
    LaunchedEffect(returnedToolFile, state.userId, canUseMessages) {
        if (canUseMessages && returnedToolFile != null && returnedToolFile.request.owner == state.userId) showTools = true
    }
    LaunchedEffect(state.userId, state.recovery, state.hasSavedSession) {
        if (state.userId == null && !state.hasSavedSession) {
            if (pickerState.shares.pending != null) scope.launch {
                snackbars.showSnackbar("Sign in, then share the item again.")
            }
            pickerState.clear()
            toolFiles?.clear()
            clearAnswer()
            toolsInput = null
            chooseRecipientFor = null
            stagedPackage = null
            showTools = false
            MessengerBackgroundSyncService.stop(context)
        }
        if (state.recovery != MessengerRecovery.SetupRequired) model.forgetRecoveryKeyDisplay()
    }
    LaunchedEffect(invitedContact) {
        if (invitedContact != null) {
            showProfile = false
            showNewGroup = false
        }
    }
    LaunchedEffect(state.error, showNearby) {
        if (!showNearby) state.error?.let { snackbars.showSnackbar(it); model.run { clearError() } }
    }
    BackHandler(canUseMessages && state.selectedRoomId != null && !showNearby && !showTools) { model.run { closeRoom() } }
    // Disposing archive access cancels pending search navigation and drops unlocked copies.
    val archiveAccess = if (maximumChosen()) null else rememberChatArchive(model.repository, inboxOwner, historyUnlock)
    CompositionLocalProvider(LocalInbox provides inboxController, LocalChatArchive provides archiveAccess,
        LocalTextDrafts provides textDrafts) {
    Scaffold(containerColor = Ink, snackbarHost = { if (!showNearby) SnackbarHost(snackbars) },
        topBar = { VGuardMaximumStrip(inboxOwner, callForeground) }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            if (showNearby && maximumChosen()) {
                MaximumUnavailable("Nearby sharing") { showNearby = false }
            } else if (showNearby) {
                var nearbyLockSettings by remember { mutableStateOf(false) }
                var relayRevision by remember { androidx.compose.runtime.mutableIntStateOf(0) }
                MessengerNearbyScreen(onClose = { showNearby = false }, setupLock = { nearbyLockSettings = true }, relayRevision = relayRevision)
                if (nearbyLockSettings) MessengerAppLockSettings(appLock, biometric, biometric.available(),
                    onSettingsChanged = { relayRevision++; onAppLockChanged() }, onClose = { nearbyLockSettings = false })
            } else if (state.userId == null) {
                SignIn(state, model, reset = { signOut = true }, nearby = { showNearby = true })
            } else if (!canUseMessages) {
                RecoveryGate(state, model, profile = { showProfile = true }, signOut = { signOut = true }, nearby = { showNearby = true },
                    deleteAccount = { deleteAccount = true })
            } else if (showTools) {
                val closeTools = { showTools = false; toolsInput = null }
                BackHandler { closeTools() }
                MessengerHardenedTools(requireNotNull(state.userId), onClose = closeTools,
                    onUsePackage = { packet -> if (messengerTransferName(packet) != null) { closeTools(); chooseRecipientFor = packet } },
                    initialPackage = toolsInput, lockTools = { active ->
                        MessengerLockTools(appLock, requireNotNull(state.userId), active)
                    })
            } else if (state.selectedRoomId != null) {
                androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    model.repository.refreshTimedMessages()
                }
                val media = key(state.userId, state.selectedRoomId) { messengerChatMedia(state, model.repository, mediaPickers, pickerState) }
                val actions = state.selectedRoomId?.let { roomId ->
                    MessengerChatActions(
                        reply = { id, text, accepted -> model.run { if (sendReply(roomId, id, text)) accepted() } },
                        react = { id, emoji, active -> model.run { setReaction(roomId, id, emoji, active) } },
                        edit = { id, text, done -> model.run { done(editText(roomId, id, text)) } },
                        forward = { id, destination, done -> model.run { done(forwardMessage(roomId, id, destination)) } },
                        reviewed = { text, target, card, review, done ->
                            val owner = state.userId
                            val audience = state.selectedRoom
                            if (owner != null && audience?.id == roomId) model.run {
                                if (sendReviewedText(owner, audience, text, target, card, review)) done()
                            }
                        },
                        earlier = { done -> model.run { done(loadEarlierMessages(roomId)) } },
                        earlierSearch = { extended, done -> model.run { done(searchEarlierMessages(roomId, extended)) } },
                        setPinned = { pinned -> model.run { setConversationPinned(roomId, pinned) } },
                        pinMessage = { id, value, duration -> model.run { pinMessage(roomId, id, value, duration) } },
                    )
                }
                Chat(state.withoutExpiredTexts(), back = { model.run { closeRoom() } },
                    polls = state.selectedRoomId?.let { roomId -> MessengerPollActions(
                        create = { poll, done -> model.run { done(createPoll(roomId, poll) != null) } },
                        vote = { id, selection, done -> model.run { done(voteInPoll(roomId, id, selection) != null) } },
                        end = { id -> model.run { endPoll(roomId, id) } },
                    ) },
                    send = { text, accepted -> model.send(text, accepted) }, media = media,
                    callControls = {
                        val group = state.selectedRoom?.takeIf { it.isGroup }
                        if (state.selectedRoom?.selfNotes == true) Unit
                        else if (group == null) MessengerCallControls(state) { outgoingCall = it }
                        else if (group.members.size == 3 && !group.hasConferenceCall) {
                            MessengerGroupCallControls(state, model.repository, callForeground, onStatus = { message ->
                                scope.launch { snackbars.showSnackbar(message) }
                            }) { video -> outgoingGroupCall = group.id to video }
                        } else {
                            MessengerConferenceControls(state, model.repository, callForeground) { message ->
                                scope.launch { snackbars.showSnackbar(message) }
                            }
                        }
                    }, actions = actions, activityRepository = model.repository,
                    openPackage = { packet -> toolsInput = packet; showTools = true },
                    packageDraft = stagedPackage?.takeIf { it.first == state.selectedRoomId }?.second,
                    consumedDraft = { stagedPackage = null },
                    retry = { model.run { retryMessage(it) } },
                    verify = { model.run { beginVerification() } },
                    join = { state.selectedRoomId?.let { id -> model.run { joinRoom(id) } } },
                    leaveGroup = { id -> model.run { leaveGroup(id) } },
                    declineInvitation = { id -> model.run { declineInvitation(id) } },
                    inviteMember = { roomId, contact, complete -> model.run { complete(inviteReviewedMember(roomId, contact)) } },
                    openDirect = { userId ->
                        val existing = state.rooms.firstOrNull { !it.isGroup && it.encrypted && it.peerId == userId }
                        model.run {
                            val id = existing?.id ?: createDirectMessage(userId)
                            if (id != null) openRoom(id)
                        }
                    })
            } else {
                Inbox(state, profile = { showProfile = true }, newChat = { showNewChat = true }, nearby = { showNearby = true },
                    open = { model.run { openRoom(it) } }, refresh = { model.run { refreshRooms() } },
                    decline = { id -> model.run { declineInvitation(id) } },
                    newCallGroup = { showNewGroup = true }, startDirectCall = { outgoingCall = it },
                    backups = { showHistory = true }, privateRosters = privateRosters, openPrivate = { activePrivate = it })
            }
            if (!showNearby && (state.busy || model.authenticationPending)) {
                LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
            }
        }
    }
    if (!showNearby) {
        MessengerHistoryEntry(state, model.repository, showHistory) { showHistory = false }
        if (maximumChosen() && pickerState.shares.pending != null) {
            LaunchedEffect(pickerState.shares.pending) {
                pickerState.clear()
                snackbars.showSnackbar("External sharing is paused by Maximum Protection.")
            }
        } else if (!showHistory && !showProfile && canUseMessages && callForeground && !showTools && !showAppLock && !deleteAccount && !signOut)
            ShareRecipientDialog(pickerState.shares, state, model.repository)
        if (deleteAccount) state.userId?.let { MessengerVoluntaryClosureDialog(it, close = { deleteAccount = false }) }
        if (showProfile && state.userId != null && (canUseMessages || state.recovery == MessengerRecovery.SetupRequired)) ProfileDialog(state.userId!!,
            safetyRepository = model.repository, updateCheck = updateCheck,
            recoveryReady = canUseMessages,
            openAppLock = { showProfile = false; showAppLock = true },
            mediaSettings = { showProfile = false; showMediaSettings = true },
            history = { showProfile = false; showHistory = true },
            tools = { showProfile = false; toolsInput = null; showTools = true },
            setupRecovery = { showProfile = false; model.createRecoveryKey() },
            alertsRunning = alertsRunning, alertsRequested = alertsRequested, alertsAllowed = alertsAllowed,
            toggleAlerts = {
                if (alertsRequested) {
                    MessengerBackgroundSyncService.stop(context)
                } else {
                    alertSettings.setEnabled(true)
                    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                            Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else startAlerts()
                }
            },
            close = { showProfile = false }, signOut = { showProfile = false; signOut = true },
            deleteAccount = { showProfile = false; deleteAccount = true })
        if (showMediaSettings && canUseMessages) MessengerMediaSettings { showMediaSettings = false; showProfile = true }
        chooseRecipientFor?.takeIf { canUseMessages }?.let { packet ->
            val contacts = state.rooms.filter { !it.isGroup && it.encrypted && it.peerVerified && it.membership == MessengerMembership.Joined && it.peerId != null }
            AlertDialog(onDismissRequest = { chooseRecipientFor = null }, title = { Text("Choose recipient") },
                text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    if (contacts.isEmpty()) Text("Open an encrypted direct chat first.")
                    for (contact in contacts.distinctBy { it.peerId }) TextButton(onClick = {
                        chooseRecipientFor = null
                        model.run { if (openRoom(contact.id)) stagedPackage = contact.id to packet }
                    }) { Text("${contact.title} · ${contact.peerId}") }
                } }, confirmButton = { TextButton(onClick = { chooseRecipientFor = null }) { Text("Cancel") } })
        }
        if (showAppLock) MessengerAppLockSettings(
            store = appLock, biometric = biometric, canUseBiometrics = biometric.available(),
            onSettingsChanged = onAppLockChanged, onClose = { showAppLock = false; showProfile = true },
            emergency = state.userId?.takeIf { canUseMessages }?.let { id ->
                emergencySettingsActions((context.applicationContext as MessengerApplication), id)
            },
        )
        if ((showNewChat || invitedContact != null) && canUseMessages && state.userId != null &&
            !showProfile && !showAppLock && !signOut && state.verification == null) {
            val close = { showNewChat = false; clearInvitation() }
            NewChatDialog(initialContact = invitedContact, close = close, state = state, repository = model.repository,
                openAdmin = { owner ->
                    close()
                    val dm = state.rooms.firstOrNull { !it.isGroup && it.encrypted && it.peerId == owner }
                    model.run { (dm?.id ?: createDirectMessage(owner))?.let { openRoom(it) } }
                },
                newGroup = { close(); showNewGroup = true }, create = {
                close()
                model.run { createDirectMessage(it) }
            })
        }
        if (showNewGroup && canUseMessages && state.userId != null && invitedContact == null && !showProfile && !showAppLock &&
            !signOut && state.verification == null) {
            NewGroupDialog(state, model.creatingGroup, close = { showNewGroup = false }, create = { name, invitees ->
                model.createGroup(name, invitees) { id -> showNewGroup = false; activePrivate = id }
            })
        }
        if (canUseMessages && !showProfile && !showAppLock && !showNewChat && !signOut &&
            state.selectedRoomId == null && state.verification == null && invitedContact == null &&
            !showNearby && !showTools && !showHistory && !showNewGroup) {
            privateRosters.singleOrNull { it.id == activePrivate }?.let { group ->
                key(group.id) { PrivateRosterDialog(state,model.repository,group) { activePrivate = null } }
            }
        }
        if (signOut) AlertDialog(onDismissRequest = { signOut = false },
            title = { Text("Sign out of this phone?") },
            text = { Text(if (canUseMessages)
                "Signing out removes My Day, its reminders, the session and keys from this phone. Keep your saved recovery key. $RECOVERED_HISTORY_NOTE To update Messenger, stay signed in and install the update over this app to keep these keys."
                else "Signing out removes the session and encryption keys from this phone. Set up recovery first if you still have access to your keys here, and keep the saved key. $RECOVERED_HISTORY_NOTE") },
            confirmButton = { TextButton(onClick = {
                textDrafts?.clear()
                signOut = false; showNearby = false; clearInvitation(); model.run { signOut() }
            }) { Text("Sign out") } },
            dismissButton = { TextButton(onClick = { signOut = false }) { Text("Keep signed in") } })
        state.verification?.takeIf { canUseMessages }?.let { v -> VerificationDialog(v, state.busy,
            checkCode = state.rooms.any { it.peerId == v.userId && it.contactComparison.requiresCheck },
            confirmed = state.rooms.any { it.peerId == v.userId && it.membership == MessengerMembership.Joined &&
                it.encrypted && !it.isGroup && !it.selfNotes && it.peerVerified && !it.firstContact && !it.contactKeyChanged && it.canPost },
            accept = { model.run { acceptVerification(v) } },
            confirm = { model.run { confirmVerification(v) } },
            reject = { model.run { rejectVerification(v) } },
            cancel = { model.run { cancelVerification(v) } }) }
    }
    }
    val account = state.userId
    if (canUseMessages && account != null) key(account) {
        MessengerCallLinkHost(state, available = callForeground && !showNearby && !showTools && !showAppLock &&
            !showProfile && !signOut && !deleteAccount && !showNewChat && !showNewGroup && state.verification == null &&
            outgoingCall == null && outgoingGroupCall == null, open = { model.run { openRoom(it) } }, direct = { outgoingCall = it })
        MessengerGroupCallHost(state, model.repository, callForeground, outgoingGroupCall, clearOutgoing = { outgoingGroupCall = null },
            onStatus = { message -> scope.launch { snackbars.showSnackbar(message) } })
        MessengerCallHost(account, state.rooms, model.repository, callForeground, outgoingCall, clearOutgoing = { outgoingCall = null },
            answerCallId = answerCallId, clearAnswer = clearAnswer,
            onStatus = { message -> scope.launch { snackbars.showSnackbar(message) } })
    }
}

@Composable
private fun RecoveryGate(state: MessengerState, model: MessengerViewModel, profile: () -> Unit, signOut: () -> Unit,
    nearby: () -> Unit, deleteAccount: () -> Unit) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val busy = state.busy || model.authenticationPending
    val key = model.recoveryKeyToSave
    var enteredKey by remember(state.recovery, state.userId) { mutableStateOf("") }
    var lastFour by remember(key) { mutableStateOf("") }
    var copied by remember(key) { mutableStateOf(false) }
    val hideKeyboard = { focus.clearFocus(); keyboard?.hide() }
    val confirm: () -> Unit = {
        if (model.saveRecoveryKey(lastFour)) hideKeyboard()
    }
    val recover: () -> Unit = {
        if (model.restoreRecoveryKey(enteredKey) { enteredKey = "" }) hideKeyboard()
    }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 28.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Icon(Icons.Outlined.Lock, null, Modifier.size(44.dp), tint = Accent)
        when (state.recovery) {
            MessengerRecovery.SetupRequired -> {
                Text("Secure your account", style = MaterialTheme.typography.headlineLarge)
                Text("Save a recovery key before signing out or moving phones. $RECOVERED_HISTORY_NOTE", color = Muted)
                if (key == null) {
                    Button(onClick = { model.createRecoveryKey() }, enabled = !busy) { Text("Create recovery key") }
                } else {
                    Text("Save this key in a password manager or write it down somewhere private. Keep it with you when you sign out.", color = Muted)
                    Text(key, modifier = Modifier.fillMaxWidth().testTag("recovery-key")
                        .background(Surface, RoundedCornerShape(8.dp)).padding(14.dp),
                        fontFamily = FontFamily.Monospace, lineHeight = 25.sp)
                    OutlinedButton(onClick = { copied = copyRecoveryKey(context, key) }, enabled = !busy) {
                        Text(if (copied) "Recovery key copied" else "Copy recovery key")
                    }
                    if (!secureSecretField("Last 4 characters", lastFour, { lastFour = it }, !busy, 4)) {
                        OutlinedTextField(lastFour, { lastFour = it.take(4) }, label = { Text("Last 4 characters") },
                            supportingText = { Text("Enter the last four characters from your saved copy.") },
                            singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { if (lastFour.length == 4) confirm() }))
                    }
                    Button(onClick = confirm, enabled = !busy && lastFour.length == 4) { Text("I've saved my recovery key") }
                }
                TextButton(onClick = profile, enabled = !busy) { Text("Your profile") }
            }
            MessengerRecovery.KeyRequired -> {
                Text("Recover your account", style = MaterialTheme.typography.headlineLarge)
                Text("To link this phone, enter your saved recovery key. Update Messenger on the other phone and keep it signed in to retain its history. $RECOVERED_HISTORY_NOTE", color = Muted)
                if (!secureSecretField("Recovery key", enteredKey, { enteredKey = it }, !busy, 192)) {
                    OutlinedTextField(enteredKey, { enteredKey = it.take(192) }, label = { Text("Recovery key") },
                        singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (enteredKey.isNotBlank()) recover() }))
                }
                Button(onClick = recover, enabled = !busy && enteredKey.isNotBlank()) { Text("Recover account") }
                Text("Have a chat backup? After recovery, open Chat backups in your profile. You’ll need the file and its separate 64-character code.", color = Muted)
            }
            MessengerRecovery.NoRecovery -> {
                Text("Recovery isn’t set up", style = MaterialTheme.typography.headlineLarge)
                Text("If you have a phone where you’re already signed in, set up recovery there first and save the key. Return here and tap Check again. Email sign-in alone can’t restore your account’s encryption keys. $RECOVERED_HISTORY_NOTE", color = Muted)
                OutlinedButton(onClick = { model.recheckRecovery() }, enabled = !busy) { Text("Check again") }
            }
            MessengerRecovery.Checking -> {
                Text("Checking your keys", style = MaterialTheme.typography.headlineLarge)
                Text("Connect to the internet so Messenger can check whether recovery is set up.", color = Muted)
                OutlinedButton(onClick = { model.recheckRecovery() }, enabled = !busy) { Text("Check again") }
            }
            MessengerRecovery.Ready -> Unit
        }
        OutlinedButton(onClick = nearby) { Text("Nearby text without internet") }
        TextButton(onClick = signOut, enabled = !busy) { Text("Sign out") }
        TextButton(onClick = deleteAccount, enabled = !busy) { Text("Delete account") }
    }
}

private fun copyRecoveryKey(context: Context, key: String): Boolean =
    MessengerPrivateClipboard.copyRecovery(context, key)

@Composable
private fun SignIn(state: MessengerState, model: MessengerViewModel, reset: () -> Unit, nearby: () -> Unit) {
    if (state.needsSessionRestore) {
        SavedSessionScreen(state, state.busy || model.authenticationPending,
            restore = { model.restoreSignInSession() }, reset = reset, nearby = nearby)
        return
    }
    SignInContent(state, reset, nearby, model.serverAddress, model.signInEmail, state.busy || model.authenticationPending,
        model.signInInputError, onEmail = {
            model.signInEmail = it.take(254)
            model.clearSignInInputError(SignInInputError.Email)
        }, onServer = {
            model.serverAddress = it.take(300)
            model.clearSignInInputError(SignInInputError.Server)
        }, onCode = { model.clearSignInInputError(SignInInputError.Code) },
        requestCode = model::requestSignInCode, verify = model::verifySignInCode,
        checkServer = { model.signInInputError == SignInInputError.Server },
        resend = model::resendSignInCode, change = model::changeSignInEmail,
        restore = { model.restoreSignInSession() })
}

@Composable
internal fun SignInContent(
    state: MessengerState, reset: () -> Unit, nearby: () -> Unit,
    server: String = "", email: String = "", busy: Boolean = state.busy,
    inputError: SignInInputError? = null, onEmail: (String) -> Unit = {}, onServer: (String) -> Unit = {},
    onCode: () -> Unit = {}, requestCode: () -> Boolean = { false }, verify: (String) -> Boolean = { false },
    checkServer: () -> Boolean = { false }, resend: (() -> Unit) -> Boolean = { false },
    change: (() -> Unit) -> Boolean = { false }, restore: () -> Unit = {},
) {
    val pendingEmail = state.pendingSignInEmail
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var code by remember { mutableStateOf("") }
    var serverSettings by remember { mutableStateOf(false) }
    var signInHelp by remember { mutableStateOf(false) }
    val dismissKeyboard = {
        focus.clearFocus()
        keyboard?.hide()
    }
    val submitEmail: () -> Unit = {
        if (requestCode()) {
            dismissKeyboard()
        } else if (checkServer()) {
            serverSettings = true
            dismissKeyboard()
        }
    }
    val submitCode: () -> Unit = {
        if (verify(code)) {
            code = ""
            dismissKeyboard()
        }
    }
    val displaySpec = androidx.compose.ui.platform.LocalConfiguration.current
    val compact = displaySpec.screenHeightDp < 700 || displaySpec.fontScale >= 1.3f || displaySpec.screenWidthDp < 350
    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(
        listOf(Color(0xFF122738), VxInk, VxInk))).imePadding().verticalScroll(rememberScrollState())
        .padding(horizontal = if (compact) 18.dp else 24.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 17.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Image(painterResource(R.drawable.ic_vellivex), "Vellivex", Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)))
            Text("vellivex", fontWeight = FontWeight.Bold, fontSize = 25.sp, letterSpacing = (-.7).sp)
            Spacer(Modifier.weight(1f))
            if (displaySpec.fontScale < 1.35f) {
                Text("ALPHA", Modifier.clip(CircleShape).background(VxBlue.copy(alpha = .1f)).padding(12.dp,6.dp),
                    color = VxBlue, style = MaterialTheme.typography.labelSmall, letterSpacing = 1.5.sp)
            }
        }
        VxGreeting(if (state.codeRequested) "Check your\ninbox." else "Your people.\nYour space.", compact)
        Text(if (pendingEmail != null) "Enter the one-time code sent to $pendingEmail."
            else "Sign in with your email. No phone number or address book upload needed.",
            color = Muted, fontSize = 15.sp, lineHeight = 21.sp)
        if (!state.codeRequested) {
            OutlinedTextField(email, onEmail, leadingIcon = { Icon(Icons.Outlined.Email, null, tint = Muted) },
                label = { Text("Email address") }, shape = RoundedCornerShape(18.dp), singleLine = true, enabled = !busy,
                modifier = Modifier.fillMaxWidth(), isError = inputError == SignInInputError.Email,
                supportingText = if (inputError == SignInInputError.Email) ({ Text(inputError.message) }) else null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submitEmail() }))
            Button(onClick = submitEmail, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
                Text("Continue with email", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
            if (inputError == SignInInputError.Server) Text(inputError.message,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
        } else {
            if (!secureSecretField("Eight-digit email code", code, { code = it; onCode() }, !busy, 8, numeric = true)) {
                OutlinedTextField(code, {
                    code = it.filter { digit -> digit in '0'..'9' }.take(8)
                    onCode()
                }, label = { Text("Eight-digit email code") }, singleLine = true, enabled = !busy,
                    modifier = Modifier.fillMaxWidth(), isError = inputError == SignInInputError.Code,
                    supportingText = if (inputError == SignInInputError.Code) ({ Text(inputError.message) }) else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submitCode() }))
            }
            Button(onClick = submitCode, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) { Text("Open Vellivex") }
            TextButton(onClick = {
                if (resend { code = "" }) dismissKeyboard()
            }, enabled = !busy) { Text("Send another code") }
            TextButton(onClick = {
                if (change { code = "" }) dismissKeyboard()
            }, enabled = !busy) { Text("Change email") }
        }
        OutlinedButton(onClick = nearby, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
            VxNearbyGlyph()
            Spacer(Modifier.width(9.dp))
            Text("Nearby text without internet")
        }
        if (BuildConfig.DEBUG) TextButton(onClick = { serverSettings = !serverSettings }, enabled = !busy && !state.codeRequested,
            contentPadding = PaddingValues(0.dp)) {
            Icon(Icons.Outlined.Settings, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Test server settings")
        }
        if (BuildConfig.DEBUG && serverSettings && !state.codeRequested) {
            OutlinedTextField(server, onServer, label = { Text("Server address") }, enabled = !busy, isError = inputError == SignInInputError.Server,
                placeholder = { Text("https://your-test-server") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                supportingText = { Text("Use the server supplied with your test invitation.") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done))
        }
        TextButton(onClick = { signInHelp = !signInHelp }, enabled = !busy, contentPadding = PaddingValues(0.dp)) { Text("Trouble signing in?") }
        if (signInHelp) {
            Text("A saved session keeps your message keys on this phone. Try restoring it before removing it.", color = Muted, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = restore, enabled = !busy) { Text("Restore session") }
                TextButton(onClick = reset, enabled = !busy) { Text("Reset this device") }
            }
        }
        Text("Version ${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Outlined.Lock, null, Modifier.size(17.dp), tint = Muted)
            Text(if (BuildConfig.DEBUG) "Early test build. Use test conversations while we verify delivery and device security."
                else "Private test build. Use test conversations while we verify delivery and device security.",
                fontSize = 12.sp, lineHeight = 18.sp, color = Muted)
        }
    }
}

@Composable
internal fun SavedSessionScreen(state: MessengerState, busy: Boolean, restore: () -> Unit, reset: () -> Unit, nearby: (() -> Unit)? = null) {
    var showHelp by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(28.dp, 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Image(painterResource(R.drawable.ic_vellivex), "Vellivex", Modifier.size(34.dp))
            Text("vellivex", fontWeight = FontWeight.Bold, fontSize = 23.sp)
        }
        Text("Version ${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 13.sp)
        VxGreeting("Resume your session.", compact = true)
        Text("A saved session is still on this phone. Restore it to continue using this installation.",
            color = Muted, fontSize = 16.sp, lineHeight = 24.sp)
        (state.savedSessionError ?: state.error)?.let { message ->
            Text(message, color = MaterialTheme.colorScheme.error, fontSize = 16.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Button(onClick = restore, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
            Text("Restore session", fontWeight = FontWeight.SemiBold)
        }
        if (busy) Text("Restoring your saved session…", color = Muted, fontSize = 14.sp)
        if (nearby != null) OutlinedButton(onClick = nearby) { Text("Nearby text without internet") }
        Text("Keep the app installed and its data on this phone while restoring. An app update does not need a new email sign-in.",
            color = Muted, fontSize = 14.sp, lineHeight = 21.sp)
        TextButton(onClick = { showHelp = !showHelp }, enabled = !busy, contentPadding = PaddingValues(0.dp)) {
            Text("Trouble restoring?")
        }
        if (showHelp) {
            Text("Check your connection and try Restore session again. Sign out only if you intend to remove this phone’s saved session. Recovery may not restore earlier messages.",
                color = Muted, fontSize = 14.sp, lineHeight = 21.sp)
            TextButton(onClick = reset, enabled = !busy) { Text("Sign out of this phone") }
        }
    }
}

@Composable
internal fun Inbox(state: MessengerState, profile: () -> Unit, newChat: () -> Unit, nearby: () -> Unit, open: (String) -> Unit, refresh: () -> Unit,
    decline: (String) -> Unit = {}, newCallGroup: () -> Unit = {}, startDirectCall: (MessengerCallInvite) -> Unit = {},
    recent: Map<String, InboxRecent> = rememberInboxRecent(state, LocalInbox.current), backups: (() -> Unit)? = null,
    privateRosters: List<PrivateRoster> = emptyList(), openPrivate: (String) -> Unit = {}) {
    var options by remember { mutableStateOf(false) }
    val searchSession = LocalTextDrafts.current?.generation
    val maximum = maximumChosen()
    // Never reinterpret a saved message query as a contact name when switching modes.
    var search by remember(state.userId, searchSession, maximum) { mutableStateOf<String?>(null) }
    var searchMessages by remember(state.userId, search != null, maximum) { mutableStateOf(false) }
    var earlierHistory by remember(state.userId, searchSession, state.verification) { mutableStateOf(false) }
    var privateList by remember(state.userId, searchSession, state.verification) { mutableStateOf(false) }
    var reviewingContacts by remember(state.userId, searchSession, state.verification) { mutableStateOf(false) }
    LifecycleResumeEffect(state.userId, searchSession, maximum) {
        onPauseOrDispose { search = null; reviewingContacts = false; privateList = false; earlierHistory = false }
    }
    var declinedRoomId by remember(state.userId) { mutableStateOf<String?>(null) }
    val query = search.orEmpty().trim()
    val inbox = LocalInbox.current
    val inboxScope = rememberCoroutineScope()
    var showInboxPrivacy by remember(inbox) { mutableStateOf(false) }
    if (showInboxPrivacy && inbox != null && inbox.owner == state.userId) {
        InboxPrivacyDialog(inbox) { showInboxPrivacy = false }
    }
    var showLife by remember(inbox, searchSession, state.userId, state.verification) { mutableStateOf(false) }
    var showMyDay by remember(inbox, searchSession, state.userId, state.verification) { mutableStateOf(false) }
    val canOpenMyDay = inbox != null && inbox.owner == state.userId && state.recovery == MessengerRecovery.Ready &&
        state.verification == null
    if (showLife && canOpenMyDay && inbox != null) {
        MessengerLife(inbox, state, open) { showLife = false }
    }
    var memories by remember(inbox, state.userId) { mutableStateOf(false) }
    if (canOpenMyDay && inbox != null) DayMemoryReturn(inbox) {
        showLife = false
        memories = true
        showMyDay = true
    }
    if (showMyDay && canOpenMyDay && inbox != null)
        MyDayDialog(inbox, state, open, close = { showMyDay = false; memories = false },
            section = if (memories) DaySection.Memories else DaySection.All)
    var accountTimerOpen by remember(state.userId) { mutableStateOf(false) }
    if (accountTimerOpen && inbox != null && inbox.owner == state.userId) {
        AccountTextTimerDialog(inbox.repository, inbox.owner) { accountTimerOpen = false }
    }
    if (earlierHistory && inbox != null && state.canReviewContacts(inbox.owner)) {
        EarlierProtectedHistory(state, inbox.owner, inbox.repository) { earlierHistory = false }
    }
    if (privateList && inbox != null && state.canReviewContacts(inbox.owner)) {
        PrivateListDialog(state, inbox.owner, inbox.repository) { privateList = false }
    }
    if (reviewingContacts && inbox != null) {
        ContactChecksDialog(state, inbox.owner, open = { shown ->
            val latest = inbox.repository.state.value
            if (reviewingContacts && !latest.busy && shown in latest.contactChecks(inbox.owner) &&
                inbox.repository.safetyPolicy(inbox.owner)?.visibleRoom(shown) == shown) {
                reviewingContacts = false
                open(shown.id)
            }
        }, close = { reviewingContacts = false })
    }
    val mode = inbox?.view ?: InboxView.All
    val privateRows = privateRosters.filter { group ->
        (mode == InboxView.All || mode == InboxView.Groups ||
            mode == InboxView.Requests && group.status == PrivateRosterStatus.Invited) &&
            (query.isEmpty() || group.title.contains(query,ignoreCase = true))
    }.sortedByDescending { it.messages.lastOrNull()?.at ?: Long.MAX_VALUE }
    val folder = inbox?.value?.folders?.get(inbox.selectedFolder).orEmpty()
    val rules = inbox?.value?.folderRules?.get(inbox.selectedFolder) ?: FolderRules()
    val separateRequests = inbox != null && inbox.value?.separateRequests != false
    val contacts = inbox?.value?.privateContacts.orEmpty()
    val rooms = remember(state.rooms, mode, folder, query, separateRequests, contacts, rules, recent) {
        orderInboxRooms(visibleInboxRooms(state.rooms, mode, folder, query, separateRequests, contacts, rules), recent)
    }
    val selection = remember(state.userId, inbox, mode, inbox?.selectedFolder, search) { InboxSelection() }
    val visible = remember(rooms) { rooms.selectableIds() }
    val canChoose = inbox != null && inbox.owner == state.userId && visible.isNotEmpty()
    BackHandler(enabled = search != null && !selection.active) { search = null }
    selection.result?.let { message ->
        LaunchedEffect(message) {
            kotlinx.coroutines.delay(6000)
            selection.result = null
        }
    }
    val (pinned, ordinary) = remember(rooms, mode, search) {
        rooms.partition { it.pinned && it.membership == MessengerMembership.Joined &&
            mode == InboxView.All && search == null }
    }
    val list = rememberLazyListState()
    LaunchedEffect(mode, inbox?.selectedFolder, query) { list.scrollToItem(0) }
    val display = androidx.compose.ui.platform.LocalConfiguration.current
    val short = display.screenHeightDp < 480
    val narrow = display.screenWidthDp < 360 || display.fontScale > 1.25f
    val gutter = if (narrow) 14.dp else 20.dp
    Column(Modifier.fillMaxSize().background(Ink)) {
        if (selection.active) {
            InboxSelectionHeader(selection, visible)
        } else if (search != null) {
            val focus = remember { FocusRequester() }
            val keyboard = LocalFocusManager.current
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = gutter, top = 6.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { search = null }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Close conversation search")
                }
                OutlinedTextField(search.orEmpty(), { search = it.take(if (searchMessages) INBOX_QUERY_LIMIT else 512) },
                    label = { Text(if (searchMessages) "Text or filename" else "Name or Vellivex ID") },
                    singleLine = true, modifier = Modifier.weight(1f).focusRequester(focus),
                    shape = RoundedCornerShape(18.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = VxPanel, unfocusedContainerColor = VxPanel,
                        focusedBorderColor = Accent, unfocusedBorderColor = VxRaised),
                    trailingIcon = {
                        if (!search.isNullOrEmpty()) IconButton(onClick = { search = ""; focus.requestFocus() }) {
                            Icon(Icons.Outlined.Close, "Clear search")
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onSearch = { keyboard.clearFocus() }))
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        } else Row(Modifier.fillMaxWidth().padding(start = gutter, end = if (narrow) 2.dp else 8.dp,
            top = if (short) 0.dp else 12.dp, bottom = if (short) 0.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Messages", fontSize = when { short -> 22.sp; narrow -> 26.sp; else -> 32.sp },
                    maxLines = 1, overflow = TextOverflow.Ellipsis, letterSpacing = (-.9).sp, color = VxWhite,
                    lineHeight = if (short) 26.sp else 36.sp, fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val connected = state.connection == MessengerConnection.Synced
                    Box(Modifier.size(8.dp).clip(CircleShape).then(if (connected) Modifier.background(Accent)
                        else Modifier.border(1.5.dp, Muted, CircleShape)))
                    Text(connectionText(state.connection), color = Muted,
                        style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                }
            }
            MessengerLockButton()
            IconButton(onClick = { search = "" }) {
                Box(Modifier.size(40.dp).clip(CircleShape).background(VxPanel), Alignment.Center) {
                    Icon(Icons.Outlined.Search, "Search chats", Modifier.size(23.dp), tint = VxWhite)
                }
            }
            IconButton(onClick = profile, modifier = Modifier.semantics { contentDescription = "Your profile" }) {
                VxAvatar(inbox?.value?.name?.ifBlank { null } ?: state.userId.orEmpty(), state.userId.orEmpty(), 40.dp)
            }
            Box {
                IconButton(onClick = { options = true }) { Icon(Icons.Outlined.MoreVert, "Messaging options", tint = Muted) }
                DropdownMenu(expanded = options, onDismissRequest = { options = false },
                    shape = RoundedCornerShape(20.dp), containerColor = VxPanel) {
                    if (canChoose) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Select chats") },
                        leadingIcon = { Icon(Icons.Outlined.CheckCircle, null) }, onClick = {
                        options = false
                        selection.ids = emptySet()
                    })
                    if (canOpenMyDay) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Vellivex Life") },
                        leadingIcon = { Icon(Icons.Outlined.Star, null, tint = VxBlue) },
                        onClick = { options = false; showLife = true })
                    if (canOpenMyDay) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("My Day") }, onClick = {
                        options = false
                        showMyDay = true
                    })
                    if (inbox != null) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Note to Self") },
                        leadingIcon = { Icon(Icons.Outlined.Edit, null) }, onClick = {
                        options = false
                        inboxScope.launch { inbox.repository.personalNotesRoom()?.let(open) }
                    })
                    if (inbox?.value != null) DropdownMenuItem(colors = vxMenuItemColors(), text = {
                        Text(if (LocalHoldToRead.current) "Hold to read hides previews" else if (inbox.previewsHidden) "Show chat previews" else "Hide chat previews")
                    }, leadingIcon = { Icon(Icons.Outlined.Email, null) }, enabled = !inbox.writing && !LocalHoldToRead.current, onClick = {
                        options = false
                        inbox.togglePreviews()
                    })
                    if (inbox != null && inbox.owner == state.userId) DropdownMenuItem(colors = vxMenuItemColors(),
                        text = { Text("Default disappearing timer") },
                        leadingIcon = { Icon(Icons.Outlined.DateRange, null) },
                        onClick = { options = false; accountTimerOpen = true })
                    if (inbox != null) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = VxRaised)
                    if (inbox != null) RestoredInboxMenu(state, inbox, backups) { options = false }
                    if (inbox != null && state.canReviewContacts(inbox.owner))
                        DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Earlier protected messages") },
                            modifier = Modifier.testTag("earlier-protected-messages"),
                            leadingIcon = { Icon(Icons.Outlined.Lock, null) },
                            onClick = { options = false; earlierHistory = true })
                    if (inbox != null && state.canReviewContacts(inbox.owner))
                        DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Contact checks") },
                            leadingIcon = { Icon(Icons.Outlined.CheckCircle, null) },
                            onClick = { options = false; reviewingContacts = true })
                    if (inbox != null && state.canReviewContacts(inbox.owner))
                        DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Private list") },
                            leadingIcon = { Icon(Icons.Outlined.Face, null) },
                            onClick = { options = false; privateList = true })
                    DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Nearby text") },
                        leadingIcon = { VxNearbyGlyph() }, onClick = { options = false; nearby() })
                    DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Refresh messages") },
                        leadingIcon = { Icon(Icons.Outlined.Refresh, null) }, onClick = { options = false; refresh() })
                    if (inbox != null && inbox.owner == state.userId)
                        DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Inbox privacy") },
                            leadingIcon = { Icon(Icons.Outlined.Settings, null) },
                            enabled = state.recovery == MessengerRecovery.Ready,
                            onClick = { options = false; showInboxPrivacy = true })
                }
            }
        }
        if (canOpenMyDay && !selection.active && search == null && !short)
            LifeLauncher(open = { showLife = true }, day = { showMyDay = true })
        if (inbox != null && !selection.active && search == null) RestoredInboxStatus(inbox)
        if (inbox?.previewWritePending == true && inbox.failure)
            Text("Previews hidden for now. Could not save this setting.", color = VxCoral,
                modifier = Modifier.padding(horizontal = 18.dp), style = MaterialTheme.typography.bodySmall)
        if (!maximum && search != null && !selection.active && inbox != null) {
            InboxSearchTabs(searchMessages) { messages ->
                searchMessages = messages
                if (messages) search = search?.take(INBOX_QUERY_LIMIT)
            }
            if (searchMessages) {
                InboxMessageSearch(inbox, state, query, Modifier.weight(1f).imePadding())
                return@Column
            }
        }
        if (!short && inbox != null && !selection.active) InboxFilters(state, inbox)
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp)) {
            if (short && inbox != null && !selection.active) item { InboxFilters(state, inbox) }
            if (!selection.active) items(privateRows,key = { "private-" + it.id }) { group ->
                PrivateRosterRow(group) { openPrivate(group.id) }
            }
            if (rooms.isEmpty() && privateRows.isEmpty()) item {
                val first = query.isEmpty() && mode == InboxView.All && state.rooms.isEmpty()
                Column(Modifier.fillMaxWidth().padding(horizontal = 26.dp, vertical = if (short) 6.dp else 30.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!short) VxEmptyArt()
                    Text(if (first) "Your people. Your space." else "No matching conversations",
                        fontSize = 23.sp, lineHeight = 29.sp, letterSpacing = (-.5).sp, fontWeight = FontWeight.SemiBold,
                        color = VxWhite, textAlign = TextAlign.Center)
                    if (first) {
                        Text("Start a conversation with someone’s Vellivex ID, or share yours to get an invitation.",
                            modifier = Modifier.widthIn(max = 330.dp), color = Muted, textAlign = TextAlign.Center,
                            fontSize = 15.sp, lineHeight = 22.sp)
                        Button(onClick = profile, modifier = Modifier.padding(top = 6.dp).heightIn(min = 48.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = VxRaised, contentColor = Accent)) {
                            Icon(Icons.Outlined.Share, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(9.dp))
                            Text("Share my ID")
                        }
                    }
                }
            }
            if (pinned.isNotEmpty()) item {
                VxInboxHeading("Pinned")
                if (pinned.size == 1) {
                    val room = pinned.single()
                    VxRoomPanel(room, recent[room.id], contacts, state, inbox, selection, open, { declinedRoomId = it }, featured = true,
                        modifier = Modifier.padding(horizontal = gutter).fillMaxWidth())
                } else {
                    LazyRow(contentPadding = PaddingValues(horizontal = gutter), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(pinned, key = { it.id }) { room ->
                            VxRoomPanel(room, recent[room.id], contacts, state, inbox, selection, open, { declinedRoomId = it }, featured = true,
                                modifier = Modifier.width((display.screenWidthDp - 64).coerceIn(248,324).dp))
                        }
                    }
                }
            }
            if (ordinary.isNotEmpty() && search == null && mode == InboxView.All && !short) item {
                VxInboxHeading(if (pinned.isEmpty()) "Conversations" else "More conversations")
            }
            items(ordinary, key = { it.id }) { room ->
                VxRoomPanel(room, recent[room.id], contacts, state, inbox, selection, open, { declinedRoomId = it }, featured = false,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = gutter - 12.dp))
                if (room.id != ordinary.last().id && room.membership != MessengerMembership.Invited) {
                    HorizontalDivider(Modifier.padding(start = gutter + 62.dp, end = gutter),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .48f))
                }
            }
        }
        selection.result?.let { message ->
            Snackbar(modifier = Modifier.padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                dismissAction = { IconButton(onClick = { selection.result = null }) { Icon(Icons.Outlined.Close, "Dismiss") } }) {
                Text(message)
            }
        }
        if (selection.active && inbox != null) {
            InboxSelectionDock(selection, rooms, mode == InboxView.Archive, state, inbox)
        } else if (search == null) {
            HorizontalDivider(color = VxRaised)
            Row(Modifier.fillMaxWidth().background(VxPanel)
                .padding(horizontal = gutter, vertical = if (short) 2.dp else 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                VxDockButton("Chats", {
                    inbox?.choose(InboxView.All)
                    inboxScope.launch { list.animateScrollToItem(0) }
                }, selected = true) { Icon(Icons.Outlined.Email, null) }
                MessengerCallsButton(state, open, newCallGroup, startDirectCall)
                VxDockButton("Nearby", nearby) { VxNearbyGlyph() }
                FilledIconButton(onClick = newChat, modifier = Modifier.size(52.dp), shape = RoundedCornerShape(17.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent, contentColor = Ink)) {
                    Icon(Icons.Outlined.Edit, "New conversation")
                }
            }
        }
    }
    state.rooms.firstOrNull { it.id == declinedRoomId && it.membership == MessengerMembership.Invited }?.let { invitation ->
        AlertDialog(onDismissRequest = { declinedRoomId = null }, title = { Text("Decline invitation?") },
            text = { Text("Decline the invitation from ${invitation.title}?") },
            confirmButton = { TextButton(onClick = { declinedRoomId = null; decline(invitation.id) }, enabled = !state.busy) { Text("Decline invitation") } },
            dismissButton = { TextButton(onClick = { declinedRoomId = null }) { Text("Cancel") } })
    }
}

@Composable
internal fun Chat(state: MessengerState, back: () -> Unit, send: (String, () -> Unit) -> Unit, retry: (String) -> Unit,
    verify: () -> Unit, join: () -> Unit, leaveGroup: (String) -> Unit = {}, openDirect: (String) -> Unit = {},
    inviteMember: (String, GroupInviteContact, (Boolean) -> Unit) -> Unit = { _, _, complete -> complete(false) },
    media: ChatMediaActions? = null, openPackage: (String) -> Unit = {}, packageDraft: String? = null,
    consumedDraft: () -> Unit = {}, callControls: @Composable () -> Unit = {}, actions: MessengerChatActions? = null,
    declineInvitation: (String) -> Unit = {}, activityRepository: MatrixRepository? = null,
    polls: MessengerPollActions? = null) {
    val inbox = LocalInbox.current
    val palette = palettes.getOrElse(inbox?.value?.colours?.get(state.selectedRoomId) ?: 0) { palettes.first() }
    var showContactCode by remember(state.userId, state.selectedRoomId) { mutableStateOf(false) }
    var showProtection by remember(state.userId, state.selectedRoomId, state.verification) { mutableStateOf(false) }
    var coloursOpen by remember(state.selectedRoomId) { mutableStateOf(false) }
    var privateContact by remember(state.userId, state.selectedRoomId, state.selectedRoom?.contactKeyRevision, state.selectedRoom?.peerVerified) { mutableStateOf(false) }
    var shareProfile by remember(state.selectedRoomId) { mutableStateOf(false) }
    var showPins by remember(state.userId, state.selectedRoomId) { mutableStateOf(false) }
    val room = state.selectedRoom
    var showSealedStatus by remember(activityRepository,state.userId,room?.id,room?.contactKeyRevision) { mutableStateOf(false) }
    val sealedAvailable = activityRepository != null &&
        state.canOpenSealedTexts(BuildConfig.PRODUCTION_SERVER_URL, DIRECTORY_PIN.isNotBlank())
    var showSealed by remember(activityRepository, state.userId, room?.id, room?.peerId, room?.contactKeyRevision,
        room?.contactComparison, room?.automaticContactCheck, room?.sharedTextMillis, room?.sharedTimerUnavailable,
        room?.canPost, sealedAvailable) { mutableStateOf(false) }
    val drafts = LocalTextDrafts.current
    val session = drafts?.generation
    val draftAudience = remember(drafts, state.userId, room, state.canSend, state.verification?.userId) {
        if (drafts != null && drafts.owner == state.userId && state.canSend)
            room?.textDraftAudience(drafts.owner, state.verification?.userId) else null
    }
    val editor = remember(drafts, session, state.userId, state.selectedRoomId, draftAudience,
        state.canSend, room?.peerId, room?.contactKeyRevision, room?.contactKeyChanged) {
        MessengerTextDraftEditor()
    }
    val chatKeyboard = rememberChatKeyboard(state.userId, state.selectedRoomId, editor) { editor.text = "" }
    val draft = editor.text
    var showFormatting by remember(editor) { mutableStateOf(false) }
    var showSchedule by remember(editor) { mutableStateOf(false) }
    var hideGameActions by rememberGamesHidden()
    var planMessage by remember(editor, state.userId, state.verification) { mutableStateOf<String?>(null) }
    var together by remember(editor, room?.members, room?.contactKeyChanged, state.verification?.userId) {
        mutableStateOf<TogetherSession?>(null)
    }
    var showPoll by remember(state.selectedRoomId) { mutableStateOf(false) }
    var showMembers by remember(state.selectedRoomId) { mutableStateOf(false) }
    var confirmExit by remember(state.selectedRoomId, state.selectedRoom?.membership) { mutableStateOf<MessengerMembership?>(null) }
    var sharedPage by remember(editor) { mutableStateOf<Pair<String, String?>?>(null) }
    val list = rememberLazyListState()
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var options by remember(state.selectedRoomId) { mutableStateOf(false) }
    var replyTo by remember(editor) { mutableStateOf<String?>(null) }
    var muteSettings by remember(state.selectedRoomId) { mutableStateOf(false) }
    val maximum = maximumChosen()
    var searching by remember(state.userId, state.selectedRoomId, room?.membership, actions != null, maximum) { mutableStateOf(false) }
    var searchAnchor by remember(state.userId, state.selectedRoomId, maximum) { mutableStateOf<Pair<String, String?>?>(null) }
    var editId by remember(state.selectedRoomId) { mutableStateOf<String?>(null) }
    var forwardId by remember(state.selectedRoomId) { mutableStateOf<String?>(null) }
    var showTimer by remember(state.selectedRoomId) { mutableStateOf(false) }
    var nextTimer by remember(editor) { mutableStateOf<ChatTimerChoice?>(null) }
    var showDefaultTimer by remember(state.userId, state.selectedRoomId) { mutableStateOf(false) }
    var showSharedTimer by remember(state.userId, state.selectedRoomId, room?.peerVerified) { mutableStateOf(false) }
    var showIncomingTimer by remember(state.userId, state.selectedRoomId, room?.peerVerified, room?.members, state.verification) { mutableStateOf(false) }
    var personalTimers by remember(state.userId, state.selectedRoomId, activityRepository) {
        mutableStateOf(if (activityRepository == null) PersonalTextTimers(ChatTimerChoice(null), null) else null)
    }
    val defaultTimer = personalTimers?.effective
    var timerError by remember(state.userId, state.selectedRoomId) { mutableStateOf<String?>(null) }
    var savingTimer by remember(state.userId, state.selectedRoomId) { mutableStateOf(false) }
    var reloadTimer by remember(state.userId, state.selectedRoomId) { mutableIntStateOf(0) }
    val sharedTimer = room?.sharedTextMillis?.let { ChatExpiry.fromMillis(it) }
    val sharedUnavailable = room?.sharedTimerUnavailable == true ||
        (room != null && room.sharedTextMillis != 0L && sharedTimer == null)
    val timerReview = if (savingTimer || sharedUnavailable) null else personalTimers?.review(nextTimer, sharedTimer)
    val effectiveTimer = timerReview?.selected
    var locationAudience by remember(state.userId, state.selectedRoomId, room?.members, room?.peerVerified) {
        mutableStateOf<MessengerRoom?>(null)
    }
    val chatScope = rememberCoroutineScope()
    if (drafts != null && session != null && draftAudience != null) SideEffect {
        drafts.sync(draftAudience, editor, session, defaultTimer, reply = replyTo != null,
            timerOverride = nextTimer != null, imported = sharedPage != null || packageDraft != null || chatKeyboard.active,
            inheritsAccountTimer = personalTimers?.roomOverride == null)
    }
    media?.selection?.let { pane ->
        CompositionLocalProvider(LocalConversationKeyboard provides chatKeyboard) { pane() }
        return
    }
    media?.shares?.let { shares ->
        val replacing = draft.isNotBlank() || (shares.routed != null && room != null && drafts?.has(room) == true)
        SharedTextReview(shares, state, replacing) { text, title ->
            replyTo = null; editor.text = text; sharedPage = text to title
        }
    }
    LaunchedEffect(state.selectedRoomId, packageDraft) {
        if (packageDraft != null) {
            if (room?.isGroup == false && state.canSend && messengerTransferName(packageDraft) != null) {
                replyTo = null
                editor.text = packageDraft
            }
            consumedDraft()
        }
    }
    val account = state.userId
    val roomId = state.selectedRoomId
    var safetyTarget by remember(account, roomId) { mutableStateOf<SafetyTarget?>(null) }
    if (room != null && activityRepository != null) safetyTarget?.let { target ->
        MessengerSafetyDialog(activityRepository, state, room, target) {
            if (target.eventId == null || target.eventId == replyTo) replyTo = null
            safetyTarget = null
        }
    }
    if (activityRepository != null && account != null && roomId != null && room?.peerVerified == true &&
        !room.selfNotes && state.connection == MessengerConnection.Synced) {
        LifecycleResumeEffect(activityRepository, account, roomId) {
            val timerWatch = chatScope.launch {
                while (true) {
                    activityRepository.refreshSharedTimer(account, roomId)
                    kotlinx.coroutines.delay(30_000)
                }
            }
            onPauseOrDispose { timerWatch.cancel() }
        }
    }
    LaunchedEffect(activityRepository, account, roomId, reloadTimer) {
        if (activityRepository != null && account != null && roomId != null) {
            personalTimers = activityRepository.personalTextTimers(account, roomId)
            timerError = if (personalTimers == null) "Couldn’t read the timer for this conversation." else null
        }
    }
    val deliveryAudience = remember(account, room) { room?.groupDeliveryAudience(account) }
    var privacyOpen by remember(account, roomId, deliveryAudience) { mutableStateOf(false) }
    var sharing by remember(account, roomId, deliveryAudience) { mutableStateOf<ChatSharing?>(null) }
    var lastEditAt by remember(editor) { mutableLongStateOf(0L) }
    LaunchedEffect(activityRepository, account, roomId, deliveryAudience) {
        if (activityRepository != null && account != null && roomId != null)
            sharing = activityRepository.chatSharing(account, roomId)
    }
    if (privacyOpen && activityRepository != null && account != null && roomId != null && sharing != null) {
        ChatSharingDialog(requireNotNull(sharing), direct = room?.isGroup == false && room.peerId != null,
            group = room?.isGroup == true, eligibleGroup = deliveryAudience != null, change = { new ->
            activityRepository.setChatSharing(account, roomId, new, deliveryAudience).also { saved -> if (saved) sharing = new }
        }, close = { privacyOpen = false })
    }
    if (showProtection && room != null && room.encrypted && room.membership == MessengerMembership.Joined) {
        val checkCode: (() -> Unit)? = if (activityRepository != null && account != null && room.peerId != null &&
            !room.isGroup && !room.selfNotes) ({ showProtection = false; showContactCode = true }) else null
        ChatProtectionDialog(room, state.connection == MessengerConnection.Synced, checkCode) { showProtection = false }
    }
    if (showSealedStatus && activityRepository != null && room != null && account != null && !room.selfNotes) {
        SealedDeliveryDialog(activityRepository,account,room) { showSealedStatus = false }
    }
    if (showSealed && sealedAvailable && account != null && room != null) {
        val persistentTimer = if (savingTimer || sharedUnavailable) null else personalTimers?.review(null, sharedTimer)?.selected
        key(activityRepository, account, room.id, room.peerId, room.contactKeyRevision) {
            SealedTextsDialog(account, room, activityRepository, persistentTimer, nextTimer != null) { showSealed = false }
        }
    }
    if (showContactCode && activityRepository != null && account != null && room?.peerId != null &&
        room.encrypted && room.membership == MessengerMembership.Joined && !room.selfNotes && !room.isGroup &&
        state.connection == MessengerConnection.Synced && state.verification == null) {
        key(account, room.id, room.peerId, room.contactKeyChanged, room.peerVerified, room.contactKeyRevision) {
            ContactCodeDialog(account, room, activityRepository) { showContactCode = false }
        }
    }
    LaunchedEffect(state.connection, state.verification, room?.peerId) {
        if (state.connection != MessengerConnection.Synced || state.verification != null || room?.peerId == null)
            showContactCode = false
    }
    var jump by remember(inbox, account, roomId, maximum) {
        mutableStateOf(inbox?.searchJump?.takeIf { !maximum && it.room == roomId && account == inbox.owner })
    }
    LaunchedEffect(inbox, maximum) {
        if (maximum && inbox != null) inbox.searchJump?.let(inbox::consumeJump)
    }
    var highlight by remember(account, roomId, maximum) { mutableStateOf<InboxJump?>(null) }
    var unavailableResult by remember(account, roomId, maximum) { mutableStateOf(false) }
    LaunchedEffect(jump) {
        jump?.let {
            inbox?.consumeJump(it)
            // A redaction or cache change can remove a result as its chat opens.
            kotlinx.coroutines.delay(5_000L)
            if (jump === it) {
                unavailableResult = true
                jump = null
            }
        }
    }
    LaunchedEffect(highlight) {
        if (highlight != null) { kotlinx.coroutines.delay(4_000L); highlight = null }
    }
    val localReader = rememberLocalTextReader(state)
    var readingAttempt by remember(account, roomId) { mutableIntStateOf(0) }
    val activity = chatActivityStatus(activityRepository, state, list, sharing ?: ChatSharing(),
        together == null && !localReader.active && jump == null && LocalChatArchive.current?.opening == null && LocalChatArchive.current?.requestedChat == null &&
            LocalChatArchive.current?.unlocked?.pending == null && !showContactCode && !showSealed && !showSealedStatus && locationAudience == null && !privacyOpen && !showPoll && !options && !searching && !showMembers && !muteSettings && !showTimer && !showDefaultTimer && !showIncomingTimer && !showSharedTimer &&
            !coloursOpen && !shareProfile && !privateContact && safetyTarget == null && !showPins && !showSchedule && !showFormatting && confirmExit == null && editId == null && forwardId == null && media?.openedId == null, lastEditAt, readingAttempt)
    val archiveAccess = LocalChatArchive.current
    val unlockedHistory = archiveAccess?.unlocked
    val timeline = rememberChatTimeline(state, activityRepository, unlockedHistory)
    val restoredFocus = rememberRestoredChatFocus(state, activityRepository, unlockedHistory, timeline, searching) {
        unavailableResult = true
    }
    val latestMessage = state.messages.lastOrNull()
    fun goToPinnedMessage(index: Int) {
        val id = state.messages.getOrNull(index)?.id ?: return
        val position = timeline.chatPosition(id)
        if (position >= 0) chatScope.launch { list.scrollToItem(position + 1) }
    }
    // Follow new replies even at the visible-message limit and after the keyboard resizes the list.
    fun resultPosition(target: InboxJump): Int {
        if (account == null) return -1
        return target.match(account, room, timeline, state.verification?.userId, inbox?.repository?.safetyPolicy(account))
    }
    val jumpPosition = jump?.let(::resultPosition) ?: -1
    LaunchedEffect(state.selectedRoomId, timeline.size, latestMessage, viewportSize, searching, jump, jumpPosition,
        restoredFocus.pending, restoredFocus.position, maximum) {
        if (searching) { jump = null; highlight = null; unavailableResult = false }
        if (!searching && timeline.isNotEmpty() && viewportSize.height > 0) {
            if (restoredFocus.pending != null) {
                jump = null
                highlight = null
                if (restoredFocus.position < 0) return@LaunchedEffect
                val id = timeline[restoredFocus.position].id
                searchAnchor = id to latestMessage?.id
                unavailableResult = false
                restoredFocus.consume(id)
            } else if (jump != null) {
                if (jumpPosition < 0) return@LaunchedEffect
                val id = timeline[jumpPosition].id
                searchAnchor = id to latestMessage?.id
                highlight = jump
                jump = null
            }
            val anchor = searchAnchor?.takeIf { it.second == latestMessage?.id }?.first
            val index = if (anchor != null) timeline.chatPosition(anchor) else -1
            if (index >= 0) list.scrollToItem(index + 1) else {
                searchAnchor = null
                list.animateScrollToItem(timeline.size)
            }
        }
    }
    if (room != null && inbox?.value != null) {
        if (privateContact && room.canUsePrivateContact()) PrivateContactDialog(inbox, room) { privateContact = false }
        if (coloursOpen) ChatColours(inbox, room.id) { coloursOpen = false }
        if (shareProfile && !maximumChosen() && room.peerId != null && state.canSend) ShareProfileDialog(inbox, room) { shareProfile = false }
    }
    val canUseTogether = state.canSend && account != null && room != null && !room.selfNotes &&
        !room.contactKeyChanged && state.verification == null && !localReader.active &&
        media?.openedId == null && media?.shares?.routed == null && packageDraft == null &&
        sharedPage == null && replyTo == null && messengerTransferName(draft) == null
    val covered = LocalHoldToRead.current
    val activityMessages = if (covered) emptyList() else state.messages
    val threads = remember(canUseTogether, activityMessages) {
        if (canUseTogether) togetherThreads(activityMessages) else emptyList()
    }
    val sharedDays = remember(canUseTogether, activityMessages) {
        if (canUseTogether) sharedDays(activityMessages) else emptyList()
    }
    fun startTogether(thread: TogetherThread? = null, day: SharedDay? = null, arcadeKey: String? = null,
                      route: TogetherPage? = null) {
        if (canUseTogether && !state.busy && editor.text == draft)
            together = TogetherSession(editor.revision, draft).also {
                if (thread != null) it.open(thread)
                if (day != null) it.openDay(day)
                if (arcadeKey != null && !hideGameActions && !covered) {
                    it.arcadeKey = arcadeKey
                    it.page = TogetherPage.Arcade
                } else if (route != null && (route != TogetherPage.Arcade || !hideGameActions)) it.page = route
            }
    }
    val lifeRoute = inbox?.lifeRoute
    LaunchedEffect(lifeRoute, editor, state.busy, canUseTogether) {
        if (inbox != null && lifeRoute != null && !state.busy) {
            if (lifeRoute.room != roomId || lifeRoute.store != inbox.repository.historyStoreId(inbox.owner) ||
                android.os.SystemClock.elapsedRealtime() > lifeRoute.until) inbox.lifeRoute = null
            else if (canUseTogether) {
                inbox.lifeRoute = null
                startTogether(route = lifeRoute.page)
            }
        }
    }
    val sourceForDay = if (inbox == null || covered || !canUseTogether || planMessage == null) null
        else activityMessages.firstOrNull { it.id == planMessage && it.canBecomeDayItem() }
    if (sourceForDay != null && inbox != null)
        key(sourceForDay.id, sourceForDay.text) { MessageToDay(inbox, state, sourceForDay) { planMessage = null } }
    else if (planMessage != null) SideEffect { planMessage = null }
    val dayRoute = inbox?.dayRoute
    LaunchedEffect(dayRoute, editor, state.busy) {
        if (inbox != null && dayRoute != null && !state.busy) {
            inbox.dayRoute = null
            if (dayRoute.room == roomId && dayRoute.store == inbox.repository.historyStoreId(inbox.owner) &&
                android.os.SystemClock.elapsedRealtime() <= dayRoute.until && canUseTogether) {
                together = TogetherSession(editor.revision, draft).apply {
                    dayPick = dayRoute.id
                    page = TogetherPage.MyDay
                }
            }
        }
    }
    if (!canUseTogether && together != null) SideEffect { together = null }
    if (canUseTogether) together?.let { active ->
        val ready = editor.revision === active.revision && editor.text == active.original &&
            !state.busy && media?.transferring != true && effectiveTimer != null && session == drafts?.generation
        TogetherDialog(active, threads, activityMessages, ready, effectiveTimer?.duration != null,
            days = sharedDays, destination = room?.title.orEmpty(),
            earlier = if (account != null && room?.inboxReadable(account, state.verification?.userId) == true)
                actions?.earlierSearch else null, busy = state.busy,
            showGames = !hideGameActions, toggleGames = { hideGameActions = !hideGameActions },
            mute = if (room != null) ({ together = null; muteSettings = true }) else null,
            privacy = if (activityRepository != null && sharing != null) ({ together = null; privacyOpen = true }) else null,
            close = { together = null }, jump = { event ->
                val position = state.messages.indexOfFirst { it.id == event && it.togetherVisible() }
                together = null
                if (position >= 0) {
                    searchAnchor = event to latestMessage?.id
                    goToPinnedMessage(position)
                }
            }, place = { text ->
                if (ready && active === together && active.revision === editor.revision && editor.text == active.original &&
                    session == drafts?.generation && (active.replaces || editor.text.isEmpty()) &&
                    text.isNotBlank() && text.encodeToByteArray().size <= 4096 && messengerTransferName(text) == null &&
                    (arcadePost(text) == null || (!hideGameActions &&
                        arcadeReviewIssue(text, activityMessages.filter { it.togetherVisible() }) == null)) &&
                    (effectiveTimer?.duration == null || !isLifeActivity(text))) {
                    editor.text = text
                    lastEditAt = 0L
                    together = null
                }
            })
    }
    val pattern = if (inbox?.value?.wallpapers?.get(roomId) == null) Modifier.conversationBackdrop() else Modifier
    val display = androidx.compose.ui.platform.LocalConfiguration.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val fontScale = density.fontScale
    val compact = display.screenWidthDp < 360 || fontScale > 1.3f
    val showAvatar = display.screenWidthDp >= 320 && fontScale <= (if (compact) 1.1f else 1.3f) &&
        !(compact && (room?.firstContact == true || room?.isGroup == true))
    val ime = WindowInsets.ime
    val keyboardOpen by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val short = display.screenHeightDp < 480 || keyboardOpen
    Column(Modifier.fillMaxSize().background(palette.backdrop).then(pattern).then(chatWallpaper(inbox, roomId)).imePadding()) {
        val focusedResult = if (!maximum && searching && actions != null) key(account, roomId) {
            ChatSearchBar(state, actions, list, viewportSize, timeline) { selected ->
                searchAnchor = selected?.let { it to latestMessage?.id }
                searching = false
            }
        } else restoredFocus.highlight ?: highlight?.takeIf { resultPosition(it) >= 0 }?.event
        if (!searching) Row(Modifier.fillMaxWidth().background(
            Brush.horizontalGradient(listOf(VxRaised, Surface, Surface)))
            .padding(horizontal = 4.dp, vertical = if (short) 2.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back to messages", tint = VxWhite) }
            val alias = room?.privateNickname(inbox?.value?.privateContacts.orEmpty())
            val heading = alias ?: room?.title ?: "Conversation"
            if (showAvatar && (!compact || LocalInstantLock.current == null)) VxAvatar(heading, room?.id.orEmpty(), size = if (compact || short) 36.dp else 42.dp,
                group = room?.isGroup == true, notes = room?.selfNotes == true)
            val checkNeeded = room?.contactComparison?.requiresCheck == true || room?.contactKeyChanged == true
            val protection = room?.automaticStatus(state.connection == MessengerConnection.Synced)
            Column(Modifier.weight(1f).clickable(enabled = room?.encrypted == true && room.membership == MessengerMembership.Joined,
                onClickLabel = "Encryption details") { showProtection = true }
                .heightIn(min = 48.dp).padding(start = if (showAvatar && (!compact || LocalInstantLock.current == null)) 10.dp else 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                Text(heading, color = VxWhite, fontSize = if (compact) 17.sp else 18.sp, lineHeight = 22.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(when {
                    room?.contactComparison?.requiresCheck == true -> room.contactCheckLabel()
                    room?.contactKeyChanged == true -> "Contact key changed"
                    activity.typing > 0 -> if (room?.isGroup == true) {
                        if (activity.typing == 1) "One member is typing…" else "${activity.typing} members are typing…"
                    } else "Typing…"
                    protection != null && compact && room?.isGroup == true -> protection
                    protection != null && room?.isGroup == true -> protection + " · " + groupSummary(room)
                    protection != null && room?.firstContact == true -> protection + " · " + room.contactCheckLabel()
                    protection != null && alias != null -> protection + " · " + room?.peerId.orEmpty()
                    protection != null -> protection
                    room?.isGroup == true -> if (room.membership == MessengerMembership.Invited) "Group invitation" else groupSummary(room)
                    room?.selfNotes == true -> "Personal encrypted chat"
                    alias != null -> room?.peerId.orEmpty()
                    else -> room?.contactCheckLabel() ?: "Contact not verified"
                }, color = when {
                    checkNeeded -> VxCoral
                    activity.typing > 0 || (protection != null && room?.automaticReady == true) -> Accent
                    else -> Muted
                }, fontSize = 12.sp, lineHeight = 16.sp, maxLines = if (checkNeeded || protection != null) 2 else 1,
                    overflow = TextOverflow.Ellipsis)
            }
            MessengerLockButton()
            if (room?.isGroup == true) TextButton(onClick = { showMembers = true },
                contentPadding = PaddingValues(horizontal = 6.dp)) { Text("Members") }
            else if (room?.encrypted == true && !room.selfNotes && room.membership == MessengerMembership.Joined)
                IconButton(onClick = {
                    if ((room.peerVerified || room.contactComparison.requiresCheck) && activityRepository != null)
                        showContactCode = true else verify()
                }, enabled = (!room.peerVerified && !room.contactComparison.requiresCheck) || state.connection == MessengerConnection.Synced) {
                    val statusColor = when {
                        checkNeeded -> VxCoral
                        room.peerVerified -> Accent
                        else -> Muted
                    }
                    Box(Modifier.size(38.dp).background(statusColor.copy(alpha = 0.1f), CircleShape)
                        .border(1.dp, statusColor.copy(alpha = 0.2f), CircleShape), Alignment.Center) {
                        Icon(if (room.peerVerified && !room.firstContact && !checkNeeded) Icons.Outlined.CheckCircle else Icons.Outlined.Lock,
                            if (room.peerVerified || room.contactComparison.requiresCheck) "Check contact code" else "Verify contact",
                            modifier = Modifier.size(21.dp), tint = statusColor)
                    }
                }
            if (room?.membership == MessengerMembership.Joined) Box {
                IconButton(onClick = { options = true }) { Icon(Icons.Outlined.MoreVert, "Conversation options") }
                DropdownMenu(expanded = options, onDismissRequest = { options = false },
                    shape = RoundedCornerShape(20.dp), containerColor = VxRaised) {
                    if (canUseTogether) DropdownMenuItem(colors = vxMenuItemColors(),
                        text = { Text("Together · play & plan") },
                        leadingIcon = { Icon(Icons.Outlined.Star, null, tint = VxSky) },
                        enabled = !state.busy, onClick = { options = false; startTogether() })
                    if (actions != null) {
                        DropdownMenuItem(colors = vxMenuItemColors(), text = { Text(if (room.pinned) "Unpin conversation" else "Pin conversation") },
                            leadingIcon = { Icon(Icons.Outlined.Star, null, tint = Accent) },
                            enabled = !state.busy, onClick = { options = false; actions.setPinned(!room.pinned) })
                        if (!maximum) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Search conversation") },
                            leadingIcon = { Icon(Icons.Outlined.Search, null, tint = Accent) }, onClick = { options = false; searching = true })
                        if (inbox?.value != null && room.canUsePrivateContact())
                            DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Nickname and note") },
                                leadingIcon = { Icon(Icons.Outlined.Edit, null, tint = Accent) },
                                onClick = { options = false; privateContact = true })
                        HorizontalDivider(color = Muted.copy(alpha = 0.18f))
                        if (timeline.size > state.messages.size) DropdownMenuItem(colors = vxMenuItemColors(), text = {
                            Text("First restored message (" + (timeline.size - state.messages.size) + ")")
                        }, leadingIcon = { Icon(Icons.Outlined.DateRange, null, tint = VxSky) }, onClick = {
                            options = false
                            val first = timeline.indexOfFirst { it is ChatTimelineItem.Restored }
                            if (first >= 0) {
                                searchAnchor = timeline[first].id to latestMessage?.id
                                chatScope.launch { list.scrollToItem(first + 1) }
                            }
                        })
                        if (timeline.size > state.messages.size && latestMessage != null)
                            DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Latest live message") },
                                leadingIcon = { Icon(Icons.Outlined.DateRange, null, tint = VxSky) }, onClick = {
                                    options = false
                                    searchAnchor = null
                                    val latest = timeline.chatPosition(latestMessage.id)
                                    if (latest >= 0) chatScope.launch { list.scrollToItem(latest + 1) }
                                })
                        if (archiveAccess?.available == true && activityRepository != null && account != null) {
                            val blocks by activityRepository.blockSync.collectAsStateWithLifecycle()
                            val consent = if (unlockedHistory == null) RestoredChatScope.active(state,
                                activityRepository.historyStoreId(account), activityRepository.safetyPolicy(account),
                                blocks.current) else null
                            if (unlockedHistory != null || consent != null) DropdownMenuItem(colors = vxMenuItemColors(),
                                text = { Text(when {
                                    unlockedHistory == null -> "Show restored messages here"
                                    unlockedHistory.consent.onlyRoom != null -> "Hide restored messages"
                                    archiveAccess.saved -> "Hide restored messages until next unlock"
                                    else -> "Hide restored messages in all chats"
                                }) }, leadingIcon = { Icon(Icons.Outlined.Lock, null, tint = VxSky) },
                                enabled = unlockedHistory != null || !state.busy, onClick = {
                                    options = false
                                    if (unlockedHistory != null) archiveAccess.lock()
                                    else if (consent != null && activityRepository.consentCurrent(consent)) {
                                        archiveAccess.lock()
                                        archiveAccess.requestedChat = consent
                                    }
                                })
                        }
                        if (actions.pinMessage != null) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Pinned messages") },
                            leadingIcon = { Icon(Icons.Outlined.Star, null, tint = VxSky) },
                            onClick = { options = false; showPins = true })
                        if (activityRepository != null) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Scheduled messages") },
                            leadingIcon = { Icon(Icons.Outlined.DateRange, null, tint = VxSky) },
                            onClick = { options = false; showSchedule = true })
                        if (state.canSend && !chatKeyboard.active && messengerTransferName(draft) == null) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Format text") },
                            leadingIcon = { Icon(Icons.Outlined.Edit, null, tint = VxSky) },
                            onClick = { options = false; showFormatting = true })
                        if (activityRepository != null) HorizontalDivider(color = Muted.copy(alpha = 0.18f))
                        if (activityRepository != null && room.peerVerified && room.encrypted && !room.selfNotes)
                            DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Shared message timer") },
                                onClick = { options = false; showSharedTimer = true })
                        if (activityRepository != null) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Default timer for my texts") },
                            onClick = { options = false; showDefaultTimer = true })
                        if (activityRepository != null && account != null && room.allowsIncomingTimers(account))
                            DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Timers for incoming messages") },
                                onClick = { options = false; showIncomingTimer = true })
                        DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Timer for next text") }, enabled = timerReview != null,
                            onClick = { options = false; showTimer = true })
                    }
                    if (actions != null) HorizontalDivider(color = Muted.copy(alpha = 0.18f))
                    if (inbox?.value != null) {
                        DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Chat appearance") },
                            leadingIcon = { Icon(Icons.Outlined.Settings, null, tint = Accent) }, onClick = { options = false; coloursOpen = true })
                        if (state.canSend && room.peerId != null && !maximumChosen())
                            DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Share my profile") },
                                leadingIcon = { Icon(Icons.Outlined.Share, null, tint = Accent) }, onClick = { options = false; shareProfile = true })
                    }
                    if (sharing != null && state.canSend && !room.selfNotes) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Chat privacy") },
                        leadingIcon = { Icon(Icons.Outlined.Lock, null, tint = Accent) },
                        onClick = { options = false; privacyOpen = true })
                    if (activityRepository != null && !maximumChosen()) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Share current location") },
                        leadingIcon = { Icon(Icons.Outlined.LocationOn, null, tint = Accent) },
                        enabled = state.canSend && !state.busy && state.connection == MessengerConnection.Synced,
                        onClick = { options = false; locationAudience = room })
                    if (room.isGroup && polls != null) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("New poll") },
                        leadingIcon = { Icon(Icons.Outlined.CheckCircle, null, tint = Accent) },
                        enabled = state.canSend && !state.busy && state.connection == MessengerConnection.Synced,
                        onClick = { options = false; showPoll = true })
                    if (room.encrypted) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Encryption details") },
                        leadingIcon = { Icon(Icons.Outlined.Lock, null, tint = Accent) },
                        onClick = { options = false; showProtection = true })
                    if (room.firstContact && room.peerVerified && !room.isGroup && !room.selfNotes && !checkNeeded)
                        DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Verify contact") },
                            enabled = state.connection == MessengerConnection.Synced && !state.busy,
                            onClick = { options = false; verify() })
                    if (activityRepository != null && room.peerId != null && !room.isGroup && !room.selfNotes && room.encrypted)
                        DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Contact security code") },
                            leadingIcon = { Icon(Icons.Outlined.Lock, null, tint = Accent) },
                            enabled = state.connection == MessengerConnection.Synced && !state.busy,
                            onClick = { options = false; showContactCode = true })
                    if (activityRepository != null && !room.selfNotes && room.encrypted)
                        DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Sealed delivery") },
                            leadingIcon = { Icon(Icons.Outlined.Lock,null,tint = Accent) },
                            enabled = !state.busy, onClick = { options = false; showSealedStatus = true })
                    if (sealedAvailable) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Key log and separate inbox") },
                        leadingIcon = { Icon(Icons.Outlined.Email, null, tint = Accent) },
                        enabled = !state.busy, onClick = { options = false; showSealed = true })
                    if (activityRepository != null) DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Chat safety") },
                        leadingIcon = { Icon(Icons.Outlined.Info, null, tint = Accent) },
                        onClick = { options = false; safetyTarget = SafetyTarget() })
                    DropdownMenuItem(colors = vxMenuItemColors(), text = { Text("Notifications") },
                        leadingIcon = { Icon(Icons.Outlined.Notifications, null, tint = Accent) }, onClick = { options = false; muteSettings = true })
                }
            }
        }
        if (unavailableResult && !searching) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("This search result is no longer available.", color = VxMuted,
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
                TextButton(onClick = { unavailableResult = false }) { Text("Dismiss") }
            }
        }
        if (room != null && room.contactComparison.requiresCheck) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
                .background(Color(0xFF392333), RoundedCornerShape(16.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(when (room.contactComparison) {
                    ContactComparison.Changed -> "A contact code changed. Compare both phones in person."
                    ContactComparison.Disagreement -> "This phone and the server reported different keys. Compare both phones again."
                    else -> "Could not check both account keys. Reconnect and check again."
                } + " Sending is paused.", modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
                if (activityRepository != null) TextButton(onClick = { showContactCode = true },
                    enabled = !state.busy && state.connection == MessengerConnection.Synced) { Text("Check code") }
            }
        } else if (room?.contactKeyChanged == true) {
            Text("This contact’s encryption key changed. Sending is paused. Verify the new key with them in person or over a trusted channel.",
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
                    .background(Color(0xFF392333), RoundedCornerShape(16.dp)).padding(12.dp),
                color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
        }
        // Make room for replies above the keyboard. Group controls retain their conference state.
        if (!keyboardOpen || room?.isGroup == true) callControls()
        if (!searching) PinnedChatMessages(state.messages) { index -> goToPinnedMessage(index) }
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth().testTag("conversation_messages")
            .onSizeChanged { viewportSize = it }, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            item {
                // Keep the complete recovery warning reachable without taking space from replies when typing.
                Column(Modifier.fillMaxWidth()) {
                    if (state.recoveredWithKey && room?.encrypted == true && room.membership == MessengerMembership.Joined) {
                        Text(RECOVERED_HISTORY_NOTE, color = Muted, fontSize = 12.sp,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                    }
                    val noticeShape = RoundedCornerShape(18.dp)
                    Row(Modifier.align(Alignment.CenterHorizontally).padding(vertical = 6.dp).widthIn(max = 440.dp)
                        .background(Surface.copy(alpha = 0.96f), noticeShape)
                        .border(1.dp, VxSky.copy(alpha = 0.14f), noticeShape).padding(12.dp, 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (room?.encrypted == true) Icon(Icons.Outlined.Lock, null,
                            Modifier.background(Accent.copy(alpha = 0.1f), CircleShape).padding(7.dp).size(16.dp), tint = Accent)
                        Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(room?.chatProtectionNotice(state.connection == MessengerConnection.Synced)
                                ?: "This conversation cannot be used for private messages.",
                                color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
                            room?.chatIdentityNotice()?.let { Text(it, color = VxSky, fontSize = 12.sp, lineHeight = 17.sp) }
                        }
                    }
                }
            }
            // Keep one lazy item per event so pinned, search and restored-history indices stay aligned.
            items(count = timeline.size, key = { timeline[it].id }) { position ->
                val row = timeline[position]
                if (row is ChatTimelineItem.Restored) {
                    if (activityRepository != null && unlockedHistory != null)
                        RestoredChatBubble(row.line, focusedResult == row.id, activityRepository, unlockedHistory)
                    return@items
                }
                val msg = (row as ChatTimelineItem.Live).message
                val previous = (timeline.getOrNull(position - 1) as? ChatTimelineItem.Live)?.message
                val sameDay = previous != null && chatDay(previous.timestampMillis) == chatDay(msg.timestampMillis)
                val continuation = sameDay && previous.own == msg.own && previous.sender == msg.sender &&
                    msg.timestampMillis - previous.timestampMillis in 0L..180_000L
                val next = (timeline.getOrNull(position + 1) as? ChatTimelineItem.Live)?.message
                val continuesBelow = next != null && next.own == msg.own && next.sender == msg.sender &&
                    next.timestampMillis - msg.timestampMillis in 0L..180_000L &&
                    chatDay(next.timestampMillis) == chatDay(msg.timestampMillis)
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (msg.own) Alignment.End else Alignment.Start) {
                    if (!sameDay && msg.timestampMillis > 0L) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            HorizontalDivider(Modifier.weight(1f), color = VxSky.copy(alpha = 0.16f))
                            Text(chatDateLabel(msg.timestampMillis), modifier = Modifier.background(Surface, CircleShape)
                                .padding(horizontal = 14.dp, vertical = 5.dp),
                                color = Muted, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
                            HorizontalDivider(Modifier.weight(1f), color = VxSky.copy(alpha = 0.16f))
                        }
                    } else if (!continuation) Spacer(Modifier.height(5.dp))
                    val shape = RoundedCornerShape(
                        topStart = if (!msg.own && continuation) 6.dp else 21.dp,
                        topEnd = if (msg.own && continuation) 6.dp else 21.dp,
                        bottomStart = if (!msg.own && continuesBelow) 6.dp else 21.dp,
                        bottomEnd = if (msg.own && continuesBelow) 6.dp else 21.dp)
                    val result = if (focusedResult == msg.id)
                        Modifier.testTag("focused_search_result").border(2.dp, Accent, shape) else Modifier
                    val base = if (msg.own) palette.bubble else VxRaised
                    val edge = if (msg.own) Accent else VxSky
                    val sheen = remember(edge, msg.own) {
                        Brush.verticalGradient(listOf(edge.copy(alpha = if (msg.own) 0.09f else 0.035f), Color.Transparent))
                    }
                    val canAct = actions != null && state.allowsMessageActions(msg)
                    val beginReply: (() -> Unit)? = if (canAct && msg.isReplyTargetAt(System.currentTimeMillis())) {
                        {
                            if (msg.isReplyTargetAt(System.currentTimeMillis())) {
                                if (searching) searchAnchor = msg.id to latestMessage?.id
                                searching = false
                                replyTo = msg.id
                            }
                        }
                    } else null
                    Surface(color = base, contentColor = VxWhite, shape = shape,
                        modifier = Modifier.padding(start = if (msg.own) 22.dp else 0.dp, end = if (msg.own) 0.dp else 22.dp)
                            .widthIn(max = 410.dp).swipeReply(roomId, msg, beginReply)
                            .then(result).border(1.dp, edge.copy(alpha = if (msg.own) 0.14f else 0.08f), shape)) {
                        Column(Modifier.background(sheen).padding(horizontal = 14.dp).padding(top = 11.dp, bottom = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            if (room?.isGroup == true) Text(if (msg.own) "You" else msg.sender,
                                color = Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            if (room?.isGroup == true && !msg.own && account != null && hasGroupMention(msg.text, account))
                                Text("Mentioned you", color = Accent, fontSize = 12.sp)
                            msg.replyToId?.let { id ->
                                val summary = remember(id, state.messages) { replySummary(state.messages.firstOrNull { it.id == id }) }
                                Row(Modifier.padding(bottom = 4.dp).height(IntrinsicSize.Min)
                                    .clip(RoundedCornerShape(4.dp, 12.dp, 12.dp, 4.dp)).background(Ink.copy(alpha = 0.45f))) {
                                    Spacer(Modifier.width(3.dp).fillMaxHeight().background(Accent))
                                    Text(if (LocalHoldToRead.current) "Reply preview hidden" else "Reply to $summary", color = Accent, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 2,
                                        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(10.dp, 7.dp))
                                }
                            }
                            val attachment = msg.attachment
                            val dayCard = if (canUseTogether && !searching && "\nVP1 " in msg.text && msg.togetherVisible())
                                sharedDays.firstOrNull { msg.id in it.events } else null
                            val activityCard = if (canUseTogether && !searching && "\nVX1 " in msg.text &&
                                msg.togetherVisible()) threads.firstOrNull { it.contains(msg.id) } else null
                            val transfer = remember(msg.text, attachment) { if (attachment == null) messengerTransferName(msg.text) else null }
                            if (msg.waitingForRead) {
                                WaitingTimedText(msg.id, readingAttempt, group = room?.isGroup == true) { readingAttempt++ }
                            } else if (msg.openWindowMillis > 0L) {
                                PrivateTextButton(localReader, state, activityRepository, msg)
                            } else if (msg.location != null) {
                                MessengerLocationCard(msg.location, timed = msg.expiresAt != null)
                            } else if (msg.poll != null) {
                                MessengerPollCard(msg.poll, enabled = polls != null && state.canSend && !state.busy &&
                                    state.connection == MessengerConnection.Synced,
                                    end = if (msg.own) polls?.end?.let { finish -> { finish(msg.id) } } else null) { choices, done ->
                                    if (polls != null) polls.vote(msg.id, choices, done) else done(false)
                                }
                            } else if (attachment?.viewOnce == true) {
                                Text(if (LocalHoldToRead.current) "View once" else attachment.name, fontWeight = FontWeight.SemiBold)
                                if (msg.openedHere) Text("Opened", color = Muted, fontSize = 12.sp)
                                else if (!msg.own && media != null && room.allowsMediaRead() && msg.delivery == MessengerDelivery.Received) {
                                    TextButton(onClick = { media.preview(msg) }, enabled = !media.transferring) { Text("Open once") }
                                }
                            } else if (attachment != null) {
                                Text(if (LocalHoldToRead.current) "Attachment" else safeMediaName(attachment.name), fontWeight = FontWeight.SemiBold)
                                Text(mediaDetails(attachment), color = Muted, fontSize = 12.sp)
                                if (msg.text.isNotBlank()) StyledChatText(msg.text, formatted = false)
                                if (media != null && room.allowsMediaRead() && msg.delivery in setOf(MessengerDelivery.Received, MessengerDelivery.Sent)) {
                                    if (media.openedId == msg.id) {
                                        media.reader(msg)
                                    } else Row {
                                        TextButton(onClick = { media.preview(msg) }, enabled = !media.transferring,
                                            modifier = Modifier.testTag("media_open_" + msg.id)) { Text("Open") }
                                        if (msg.canExportAttachment()) TextButton(onClick = { media.save(msg) },
                                            enabled = !media.transferring) { Text("Save a copy…") }
                                    }
                                }
                            } else if (transfer != null) {
                                Text(if (LocalHoldToRead.current) "Private package" else transfer, fontWeight = FontWeight.SemiBold)
                                TextButton(onClick = { openPackage(msg.text) }) { Text("Open in Hardened tools") }
                            } else if (!covered && !hideGameActions && canUseTogether && !searching &&
                                msg.togetherVisible() && "\nVA1 " in msg.text && arcadePost(msg.text) != null) {
                                StyledChatText(msg.text.substringBeforeLast("\nVA1 "), formatted = false)
                                TextButton(onClick = { startTogether(arcadeKey = arcadePost(msg.text)?.key) }) { Text("Open game room") }
                            } else if (dayCard != null) {
                                DayBubble(dayCard, msg.text) { startTogether(day = dayCard) }
                            } else if (activityCard != null && !(hideGameActions && activityCard.card.kind.game)) {
                                TogetherBubble(activityCard, msg.text) { startTogether(activityCard) }
                            } else StyledChatText(msg.text)
                            if (attachment == null && transfer == null && msg.location == null && msg.poll == null &&
                                !LocalHoldToRead.current && !msg.callRecord && msg.expiresAt == null && !msg.text.contains("||")) MessengerSiteCard(msg.text, msg.sitePreview)
                            if (!msg.own && msg.groupRequest != null && activityRepository != null)
                                GroupRequestButton(msg, state, activityRepository)
                            ReactionCounts(msg, canAct) { emoji, active -> actions?.react?.invoke(msg.id, emoji, active) }
                            msg.expiresAt?.takeUnless { it == Long.MAX_VALUE }?.let { deadline ->
                                val label = remember(deadline) {
                                    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                                        java.text.DateFormat.MEDIUM).format(Date(deadline))
                                }
                                Text("Hides at $label", fontSize = 11.sp, color = Muted)
                            }
                            Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                                val readers = activity.readCounts[msg.id] ?: 0
                                val caption = messageCaption(msg, readers, room?.isGroup == true)
                                val captionTint = when {
                                    msg.delivery == MessengerDelivery.Failed -> Color(0xFFFFB9BC)
                                    msg.own -> Color(0xFFD4EAFA)
                                    else -> Muted
                                }
                                if (msg.automaticProtected) Icon(Icons.Outlined.Lock, if (msg.sealedDelivery) "Sealed delivery" else "Automatically encrypted",
                                    Modifier.padding(end = 4.dp).size(14.dp), tint = if (msg.sealedDelivery) Accent else captionTint)
                                Column(Modifier.weight(1f, fill = false), horizontalAlignment = Alignment.End) {
                                    if (msg.forwarded || msg.edited) Text(when {
                                        msg.forwarded && msg.edited -> "Forwarded · Edited"
                                        msg.forwarded -> "Forwarded"
                                        else -> "Edited"
                                    }, color = captionTint, fontSize = 11.sp, lineHeight = 15.sp)
                                    if (room?.isGroup == true && msg.own && account != null && msg.delivery == MessengerDelivery.Sent)
                                        GroupReceiptCaption(account, room, msg, activity, sharing?.read == true, caption, captionTint)
                                    else Text(caption, fontSize = 12.sp, lineHeight = 16.sp, color = captionTint)
                                }
                                val safety = activityRepository != null && !state.busy &&
                                    msg.delivery in setOf(MessengerDelivery.Received, MessengerDelivery.Sent)
                                if (canAct || safety) MessageActionsMenu(msg, reply = beginReply,
                                    plan = if (inbox != null && !covered && canUseTogether && msg.canBecomeDayItem())
                                        ({ planMessage = msg.id }) else null,
                                    active = canAct, safety = if (safety) ({ safetyTarget = SafetyTarget(msg.id) }) else null,
                                    react = { emoji, active -> actions?.react?.invoke(msg.id, emoji, active) },
                                    edit = { editId = msg.id }, forward = { forwardId = msg.id },
                                    pin = actions?.pinMessage?.let { change ->
                                        { duration -> change(msg.id, !msg.messagePinned, duration) }
                                    })
                            }
                            if (msg.own && msg.delivery == MessengerDelivery.Failed) {
                                TextButton(onClick = { retry(msg.id) }, enabled = !state.busy,
                                    modifier = Modifier.align(Alignment.End), contentPadding = PaddingValues(0.dp)) { Text("Retry") }
                            }
                        }
                    }
                }
            }
        }
        if (!searching && activityRepository != null && account != null && room?.membership == MessengerMembership.Joined)
            EncryptionOutboxButton(activityRepository, account, room.id) { showSchedule = true }
        if (searching) Unit else if (room?.membership == MessengerMembership.Invited) {
            Column(Modifier.fillMaxWidth().background(Surface, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                val inviterVerified = !room.isGroup || room.members.any { it.membership == MessengerMembership.Joined && it.verified }
                if (!inviterVerified) Text("Open Members and verify the person who invited you in a direct conversation.",
                    modifier = Modifier.padding(bottom = 8.dp), color = Muted, fontSize = 14.sp)
                Button(onClick = join, enabled = !state.busy && room.encrypted && inviterVerified, modifier = Modifier.fillMaxWidth()) { Text("Accept invitation") }
                if (activityRepository != null) TextButton(onClick = { safetyTarget = SafetyTarget() }, enabled = !state.busy) {
                    Text("Block or report")
                }
                TextButton(onClick = { confirmExit = MessengerMembership.Invited }, enabled = !state.busy) { Text("Decline invitation") }
            }
        } else if (room?.contactComparison?.requiresCheck == true) {
            // The warning above the message list already provides a recheck action.
            Unit
        } else if (!state.canSend) {
            Column(Modifier.fillMaxWidth().background(Surface, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(when {
                    room?.encrypted != true -> "Sending is blocked in this conversation."
                    room.isGroup && account != null && activityRepository?.safetyPolicy(account)?.blocked?.let { blocked ->
                        room.members.any { it.userId in blocked }
                    } == true -> "This group is paused while it includes someone you blocked."
                    room.isGroup && state.connection != MessengerConnection.Synced -> "Group messaging is available when this phone is connected and synced."
                    room.isGroup && !room.canPost -> "This group currently allows only admins to post."
                    room.isGroup && room.members.none { it.userId != state.userId && it.membership == MessengerMembership.Joined } -> "You can send when another member joins and their keys are ready."
                    room.isGroup -> "Open Members to check which contacts need a key review."
                    room.contactKeyChanged -> "This contact’s keys changed. Check them together before sending."
                    else -> "Checking this contact’s keys. Sending stays paused until the check succeeds."
                }, fontSize = 14.sp, color = Muted)
                if (room?.isGroup == true) TextButton(onClick = { showMembers = true }) { Text("View members") }
                else if (room?.encrypted == true && room.peerId != null) Button(onClick = verify, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Verify contact") }
            }
        } else {
            replyTo?.let { target ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)
                    .background(VxRaised, RoundedCornerShape(18.dp)).padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Spacer(Modifier.size(3.dp, 26.dp).background(Accent, CircleShape))
                    Text(if (LocalHoldToRead.current) "Reply preview hidden" else "Reply to " + replySummary(state.messages.firstOrNull { it.id == target }),
                        modifier = Modifier.weight(1f), color = Accent, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { replyTo = null }) { Text("Cancel reply") }
                }
            }
            if (messengerTransferName(draft) == null) {
                if (sharedUnavailable) {
                    TextButton(onClick = { showSharedTimer = true }) { Text("Shared timer unavailable. Check settings") }
                } else if (defaultTimer == null && timerError != null) {
                    TextButton(onClick = { reloadTimer++ }) { Text("Couldn’t read your text timer. Retry") }
                } else if (timerReview != null && (nextTimer != null || defaultTimer?.duration != null || sharedTimer != null)) {
                    TextButton(onClick = { showTimer = true }) {
                        Text(effectiveTimer?.duration?.let { "Next text disappears after ${it.label}" } ?: "Next text timer is off")
                    }
                    if (effectiveTimer?.duration != null && state.connection != MessengerConnection.Synced)
                        Text("Reconnect to send a timed text.", style = MaterialTheme.typography.bodySmall)
                }
            }
            val link = remember(draft) { localSiteUri(draft) }
            val timedActivity = remember(draft, effectiveTimer) { effectiveTimer?.duration != null && isLifeActivity(draft) }
            val staleMove = remember(draft, activityMessages) { arcadeReviewIssue(draft, activityMessages) }
            if (staleMove != null) Text(staleMove, color = VxMuted)
            if (timedActivity) Text("Activities need ordinary messages. Your timer is still on.", color = VxMuted)
            var preview by remember(account, roomId, draft, replyTo, effectiveTimer, room?.members, state.connection, room?.sharedTimerUnavailable) {
                mutableStateOf<SitePreview?>(null)
            }
            if (!maximumChosen() && link != null && replyTo == null && effectiveTimer != null && effectiveTimer.duration == null &&
                room != null && !room.sharedTimerUnavailable && account != null && activityRepository != null && messengerTransferName(draft) == null &&
                state.connection == MessengerConnection.Synced) {
                PreviewComposer(link, sharedPage?.takeIf { it.first == draft }?.second, preview) { preview = it }
            }
            if (room?.isGroup == true) GroupMentionSuggestions(room, account, draft) { editor.text = it }
            val composerShape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
            Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(VxRaised, Surface)), composerShape)
                .padding(horizontal = if (compact) 6.dp else 12.dp, vertical = if (short) 5.dp else 10.dp),
                verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (media != null) IconButton(onClick = media.attach, enabled = !state.busy && !media.transferring && replyTo == null,
                    modifier = Modifier.padding(bottom = 4.dp).size(48.dp),
                    colors = IconButtonDefaults.iconButtonColors(containerColor = Accent.copy(alpha = 0.12f),
                        contentColor = Accent)) {
                    Icon(Icons.Outlined.Add, "Attach media or file", Modifier.size(25.dp))
                }
                if (canUseTogether && !compact && !short && draft.isEmpty())
                    TogetherShortcut(!state.busy && media?.transferring != true, !hideGameActions) { startTogether() }
                val draftPackage = remember(draft) { messengerTransferName(draft) }
                if (draftPackage != null) Column(Modifier.weight(1f)) {
                    Text(draftPackage, fontWeight = FontWeight.SemiBold)
                    Text("To ${room?.peerId ?: room?.title.orEmpty()}", color = Muted, fontSize = 12.sp)
                    TextButton(onClick = { editor.text = ""; sharedPage = null }) { Text("Remove package") }
                } else key(editor) {
                    CompositionLocalProvider(androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides null) {
                        val changeText: (String) -> Unit = {
                            if (it != editor.text && it.encodeToByteArray().size <= 4096) {
                                editor.text = it
                                if (it.isEmpty()) sharedPage = null
                                lastEditAt = if (it.isBlank()) 0L else android.os.SystemClock.elapsedRealtime()
                            }
                        }
                        SecureComposer(chatKeyboard, draft, changeText, Modifier.weight(1f)) {
                        OutlinedTextField(draft, changeText, placeholder = { Text("Write a message", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = VxWhite, unfocusedTextColor = VxWhite,
                                focusedContainerColor = Ink, unfocusedContainerColor = Ink, cursorColor = Accent,
                                focusedBorderColor = Accent.copy(alpha = 0.8f), unfocusedBorderColor = VxSky.copy(alpha = 0.2f),
                                focusedPlaceholderColor = Muted, unfocusedPlaceholderColor = Muted),
                            modifier = Modifier.weight(1f), shape = RoundedCornerShape(26.dp),
                            maxLines = if (short || fontScale > 1.3f) 2 else 5)
                        }
                    }
                }
                FilledIconButton(onClick = {
                    val sent = editor.revision ?: return@FilledIconButton
                    val text = sent.text
                    if (text.isBlank() || text != draft || session != drafts?.generation) return@FilledIconButton
                    val card = preview
                    val target = replyTo
                    val overrideAtSend = nextTimer
                    val accepted = {
                        if (draftPackage == null) chatKeyboard.sent()
                        if (draftPackage == null && nextTimer === overrideAtSend) nextTimer = null
                        if (editor.revision === sent && replyTo == target) {
                            sent.clear(); replyTo = null; sharedPage = null; lastEditAt = 0L
                        }
                    }
                    val duration = effectiveTimer?.duration
                    if (draftPackage == null && actions?.reviewed != null) {
                        if (timerReview != null) actions.reviewed.invoke(text, target, card, timerReview, accepted)
                    } else if (duration != null && draftPackage == null) actions?.timed?.invoke(text, duration, target, accepted)
                    else if (target == null && card != null && account != null && room != null && activityRepository != null)
                        chatScope.launch { if (activityRepository.sendWithPreview(account, room, text, card)) accepted() }
                    else if (target == null) send(text, accepted) else actions?.reply?.invoke(target, text, accepted)
                }, enabled = draft.isNotBlank() && !timedActivity && staleMove == null && !state.busy && (draftPackage != null || effectiveTimer != null) &&
                    ((replyTo == null && (draftPackage != null || effectiveTimer?.duration == null)) ||
                        state.connection == MessengerConnection.Synced),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent, contentColor = Ink,
                        disabledContainerColor = Muted.copy(alpha = 0.12f), disabledContentColor = VxDisabled),
                    modifier = Modifier.padding(bottom = 2.dp).size(52.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.Send, "Send message", Modifier.size(23.dp))
                }
            }
        }
    }
    if (!maximumChosen()) locationAudience?.takeIf { state.canSend && room?.sameLocationAudience(it) == true }?.let { audience ->
        if (activityRepository != null && account != null) {
            ShareMessengerLocationDialog(audience.title, close = { locationAudience = null }) { fix, done ->
                chatScope.launch { done(activityRepository.sendLocation(account, audience, fix) != null) }
            }
        }
    }
    if (showPins && actions != null) PinHistoryDialog(state, actions, close = { showPins = false }) { index ->
        showPins = false
        goToPinnedMessage(index)
    }
    if (showFormatting && state.canSend && !chatKeyboard.active) ChatFormattingDialog(draft, close = { showFormatting = false }) {
        editor.text = it
        if (it.isEmpty()) sharedPage = null
        showFormatting = false
    }
    if (showSchedule && activityRepository != null && account != null && room != null) {
        val original = draft
        val scheduled = editor.revision
        val originalTimer = nextTimer
        ScheduledMessagesDialog(activityRepository, account, room, state, original, timerReview, replyTo != null,
            close = { showSchedule = false }) {
            if (editor.revision === scheduled) { scheduled?.clear(); sharedPage = null; lastEditAt = 0L }
            if (nextTimer === originalTimer) nextTimer = null
            showSchedule = false
        }
    }
    if (polls != null && showPoll && room?.isGroup == true) NewMessengerPollDialog(close = { showPoll = false }, create = polls.create)
    if (actions != null) {
        state.messages.find { it.id == editId }?.let { ChatEditDialog(it, actions, chatKeyboard) { editId = null } }
        state.messages.find { it.id == forwardId }?.let { message ->
            ChatForwardDialog(message, state.rooms.filter { it.isForwardDestination(room?.id) }, actions) { forwardId = null }
        }
    }
    if (showTimer) ChatExpiryDialog(effectiveTimer?.duration, false, false, null,
        select = { nextTimer = it; showTimer = false },
        inherit = if (nextTimer != null) ({ nextTimer = null; showTimer = false }) else null,
        close = { showTimer = false })
    if (showSharedTimer && activityRepository != null && account != null && room?.peerVerified == true &&
        room.encrypted && !room.selfNotes && room.membership == MessengerMembership.Joined)
        SharedTimerDialog(activityRepository, account, room) { showSharedTimer = false }
    if (showIncomingTimer && activityRepository != null && account != null && room != null && room.allowsIncomingTimers(account))
        IncomingTimerDialog(activityRepository, account, room.id, group = room.isGroup) { showIncomingTimer = false }
    if (showDefaultTimer && activityRepository != null && account != null && roomId != null) {
        val settings = personalTimers
        val status = settings?.let {
            val fallback = it.accountDefault.duration?.label ?: "Off"
            if (it.roomOverride == null) "Using account default · $fallback"
            else "This chat · ${it.effective.duration?.label ?: "Off"}\nAccount default · $fallback"
        }
        fun saveTimer(choice: ChatTimerChoice?) {
            if (savingTimer || settings == null) return
            savingTimer = true
            chatScope.launch {
                try {
                    val saved = activityRepository.setTextTimer(account, roomId, choice)
                    personalTimers = activityRepository.personalTextTimers(account, roomId)
                    if (saved && personalTimers?.roomOverride == choice && personalTimers != null) {
                        nextTimer = null
                        timerError = null
                        showDefaultTimer = false
                    } else timerError = "Couldn’t confirm the timer. Reopen the conversation to check it."
                } finally { savingTimer = false }
            }
        }
        ChatExpiryDialog(defaultTimer?.duration, true, savingTimer, timerError, select = { saveTimer(it) },
            inherit = if (settings?.roomOverride != null) ({ saveTimer(null) }) else null,
            close = { showDefaultTimer = false }, editable = settings != null, personalStatus = status)
    }
    if (room != null && muteSettings) AlertDialog(onDismissRequest = { muteSettings = false }, title = { Text("Conversation notifications") },
        text = { MessengerChatMuteOption(room.id) }, confirmButton = { TextButton(onClick = { muteSettings = false }) { Text("Done") } })
    if (room?.isGroup == true && showMembers) GroupMembersDialog(room, state, repository = activityRepository,
        close = { showMembers = false }, direct = { id -> showMembers = false; openDirect(id) },
        leave = { showMembers = false; confirmExit = MessengerMembership.Joined },
        invite = { contact, complete -> inviteMember(room.id, contact, complete) })
    if (room != null && confirmExit == room.membership && (room.isGroup || room.membership == MessengerMembership.Invited)) {
        val invited = room.membership == MessengerMembership.Invited
        AlertDialog(onDismissRequest = { confirmExit = null },
            title = { Text(if (invited) "Decline invitation?" else "Leave group?") },
            text = { Text(if (invited) "Decline the invitation to ${room.title}?" else "You’ll need another invitation to rejoin ${room.title}.") },
            confirmButton = { TextButton(onClick = {
                confirmExit = null
                if (invited) declineInvitation(room.id) else leaveGroup(room.id)
            }, enabled = !state.busy) {
                Text(if (invited) "Decline" else "Leave")
            } }, dismissButton = { TextButton(onClick = { confirmExit = null }) { Text("Cancel") } })
    }
}

private fun chatDay(timestamp: Long): java.time.LocalDate =
    java.time.Instant.ofEpochMilli(timestamp).atZone(java.time.ZoneId.systemDefault()).toLocalDate()

private fun chatDateLabel(timestamp: Long): String {
    val date = chatDay(timestamp)
    val today = java.time.LocalDate.now()
    return when (date) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> date.format(java.time.format.DateTimeFormatter.ofPattern(
            if (date.year == today.year) "EEE, d MMM" else "d MMM yyyy", Locale.getDefault()))
    }
}

private fun groupSummary(room: MessengerRoom): String {
    val joined = room.members.count { it.membership == MessengerMembership.Joined }
    val invited = room.members.count { it.membership == MessengerMembership.Invited }
    return if (invited > 0) "Group · $joined joined · $invited invited" else "Group · $joined joined"
}

@Composable
private fun VxInboxHeading(title: String) {
    val screen = androidx.compose.ui.platform.LocalConfiguration.current
    val gutter = if (screen.screenWidthDp < 360 || screen.fontScale > 1.25f) 14.dp else 20.dp
    Row(Modifier.fillMaxWidth().padding(horizontal = gutter).padding(top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
            letterSpacing = .15.sp, color = Muted)
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f))
    }
}

@Composable
private fun VxRoomPanel(room: MessengerRoom, recent: InboxRecent?, contacts: Map<String, PrivateContact>, state: MessengerState,
    inbox: InboxController?, selection: InboxSelection, open: (String) -> Unit, decline: (String) -> Unit,
    featured: Boolean, modifier: Modifier) {
    val alias = room.privateNickname(contacts)
    val invited = room.membership == MessengerMembership.Invited
    val warning = !room.encrypted || (!room.isGroup && !room.selfNotes &&
        (room.contactComparison.requiresCheck || room.contactKeyChanged || room.contactComparison == ContactComparison.Changed))
    val verified = !warning && !invited && !room.isGroup && !room.selfNotes && room.peerVerified && !room.firstContact
    val shape = RoundedCornerShape(if (featured || invited) 20.dp else 16.dp)
    val hasDraft = !warning && LocalTextDrafts.current?.has(room, state.verification?.userId) == true
    val canChoose = inbox != null && inbox.owner == state.userId && room.membership == MessengerMembership.Joined
    val chosen = canChoose && room.id in selection.ids.orEmpty()
    val panel = when {
        chosen -> Modifier.background(VxPanel).background(Accent.copy(alpha = .13f)).border(1.5.dp, Accent, shape)
        featured -> Modifier.background(VxPanel).background(Brush.linearGradient(
            listOf(Accent.copy(alpha = .11f), Color.Transparent))).border(1.dp, Accent.copy(alpha = .18f), shape)
        invited -> Modifier.background(VxPanel).border(1.dp, VxSky.copy(alpha = .28f), shape)
        else -> Modifier
    }
    Column(modifier.padding(vertical = if (invited) 5.dp else 0.dp).clip(shape).then(panel)) {
        val rowAction = when {
            selection.active -> Modifier.semantics { if (canChoose) selected = chosen }
                .clickable(enabled = canChoose && !selection.running, role = Role.Checkbox) { selection.toggle(room.id) }
            canChoose -> Modifier.combinedClickable(onClick = { open(room.id) }, onLongClickLabel = "Select chat",
                onLongClick = { selection.toggle(room.id) })
            else -> Modifier.clickable { open(room.id) }
        }
        Row(Modifier.fillMaxWidth().then(rowAction).heightIn(min = if (featured) 96.dp else 78.dp)
            .padding(start = 12.dp, end = 2.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box {
                VxAvatar(alias ?: room.title, room.id, if (featured) 52.dp else 50.dp,
                    group = room.isGroup, notes = room.selfNotes)
                if (room.unread) Box(Modifier.align(Alignment.TopEnd).size(15.dp).clip(CircleShape)
                    .background(Accent).border(2.dp, if (featured || chosen) VxPanel else Ink, CircleShape)
                    .semantics { contentDescription = "Unread" })
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).padding(end = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(alias ?: room.title, modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, color = VxWhite,
                        fontWeight = if (room.unread) FontWeight.Bold else FontWeight.SemiBold,
                        fontSize = if (featured) 18.sp else 17.sp, lineHeight = 22.sp, letterSpacing = (-.2).sp)
                    if (verified) Icon(Icons.Outlined.CheckCircle, "Contact verified", Modifier.size(16.dp), tint = Accent)
                    else if (room.automaticReady && !warning && !invited && room.peerVerified)
                        Icon(Icons.Outlined.Lock, "Automatic encryption ready", Modifier.size(15.dp), tint = VxDisabled)
                }
                if (hasDraft) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(Icons.Outlined.Edit, null, Modifier.size(14.dp), tint = VxSky)
                    Text("Draft", color = VxSky, style = MaterialTheme.typography.labelMedium)
                }
                if (alias != null && recent?.line == null) Text(room.peerId.orEmpty(), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = VxMuted)
                if (recent?.line != null && !warning && !invited && inbox?.previewsHidden == false)
                    InboxRecentText(recent, bright = room.unread || featured)
                else Text(when {
                    invited && !room.encrypted -> "Unencrypted invitation"
                    room.isGroup && invited -> "Group invitation"
                    invited -> "Conversation invitation"
                    !room.encrypted -> "Messaging blocked · room is not encrypted"
                    room.selfNotes -> "Your encrypted notes"
                    room.isGroup -> groupSummary(room)
                    warning || verified || room.firstContact -> room.contactCheckLabel()
                    else -> "Checking contact keys"
                }, color = when {
                    warning -> MaterialTheme.colorScheme.error
                    invited -> VxSky
                    room.unread -> VxWhite
                    else -> Muted
                }, fontSize = 14.sp, lineHeight = 19.sp)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (recent != null) Text(inboxTimeLabel(recent.time, System.currentTimeMillis()),
                    modifier = Modifier.widthIn(max = 74.dp).padding(horizontal = 4.dp),
                    color = if (room.unread) Accent else VxDisabled,
                    fontWeight = if (room.unread) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                if (selection.active) {
                    Box(Modifier.size(48.dp), Alignment.Center) {
                        if (chosen) Icon(Icons.Outlined.CheckCircle, null, Modifier.size(26.dp), tint = Accent)
                        else if (canChoose) Box(Modifier.size(22.dp).border(1.5.dp, VxMuted, CircleShape))
                    }
                } else if (inbox != null && room.membership == MessengerMembership.Joined) {
                    RoomInboxMenu(room, inbox)
                } else if (!room.encrypted && invited) {
                    TextButton(onClick = { decline(room.id) }, enabled = !state.busy) { Text("Decline") }
                } else Spacer(Modifier.width(2.dp))
            }
        }
        if (inbox != null && invited && !selection.active) {
            // Reviewing a request must never trigger the navigation or acceptance gesture above.
            HorizontalDivider(color = VxRaised)
            Box(Modifier.fillMaxWidth().padding(horizontal = 18.dp), contentAlignment = Alignment.CenterEnd) {
                InboxRequestReview(room, state, inbox)
            }
        }
    }
}

@Composable
private fun NewChatDialog(initialContact: String?, close: () -> Unit, newGroup: () -> Unit, create: (String) -> Unit,
    state: MessengerState, repository: MatrixRepository, openAdmin: (String) -> Unit) {
    var contact by remember(initialContact, state.userId) { mutableStateOf(initialContact.orEmpty()) }
    val groupLink = remember(contact) { parseGroupLink(contact.trim()) }
    if (groupLink != null) {
        GroupRequestDialog(groupLink, state, repository, openAdmin, close)
        return
    }
    val account = state.userId ?: return
    key(account, initialContact) {
        StartContactDialog(account, repository, contact, initialContact != null, { contact = it }, newGroup, create, close)
    }
}

@Composable
private fun ProfileDialog(userId: String, safetyRepository: MatrixRepository, updateCheck: UpdateCheck, recoveryReady: Boolean, setupRecovery: () -> Unit, openAppLock: () -> Unit,
    mediaSettings: () -> Unit, tools: () -> Unit, history: () -> Unit,
    alertsRunning: Boolean, alertsRequested: Boolean, alertsAllowed: Boolean, toggleAlerts: () -> Unit,
    close: () -> Unit, signOut: () -> Unit, deleteAccount: () -> Unit) {
    val context = LocalContext.current
    val invitation = vellivexInvitation(userId)
    val qr = remember(userId) {
        val bits = invitationQrCode(userId)
        createBitmap(bits.width, bits.height).also { bitmap ->
            for (y in 0 until bits.height) for (x in 0 until bits.width) bitmap[x, y] = if (bits[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }.asImageBitmap()
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = SecureFlagPolicy.SecureOn)) {
        CompositionLocalProvider(LocalContentColor provides VxWhite) {
            Column(Modifier.fillMaxSize().background(Ink).safeDrawingPadding(),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.widthIn(max = 660.dp).fillMaxWidth().heightIn(min = 60.dp)
                    .padding(start = 4.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = close) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Done") }
                    Text("Your Vellivex ID", Modifier.weight(1f).padding(horizontal = 6.dp),
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = signOut, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Sign out", color = VxCoral)
                    }
                }
                HorizontalDivider(color = VxMuted.copy(alpha = .13f))
                Column(Modifier.weight(1f).widthIn(max = 660.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp))
                        .background(Brush.linearGradient(listOf(Color(0xFF173753), VxPanel)))
                        .border(1.dp, VxBlue.copy(alpha = .18f), RoundedCornerShape(24.dp))
                        .padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        val contactCode: @Composable () -> Unit = {
                            Image(qr, "QR code for your public contact ID", Modifier.size(166.dp)
                                .clip(RoundedCornerShape(15.dp)).background(Color.White).padding(9.dp),
                                filterQuality = androidx.compose.ui.graphics.FilterQuality.None)
                        }
                        val shareId: @Composable () -> Unit = {
                            Text(userId, textAlign = TextAlign.Center, fontSize = 14.sp,
                                lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
                            if (!maximumChosen()) Button(onClick = {
                                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, invitation)
                                }, "Share your Vellivex ID"))
                            }, modifier = Modifier.heightIn(min = 48.dp),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
                                Icon(Icons.Outlined.Share, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Share invitation", textAlign = TextAlign.Center)
                            }
                        }
                        val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            if (maxWidth >= 386.dp && fontScale <= 1.20f) {
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                    contactCode()
                                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(14.dp)) { shareId() }
                                }
                            } else {
                                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    contactCode()
                                    shareId()
                                }
                            }
                        }
                        Text("Your invitation contains your contact ID. Your email and encryption keys stay private.",
                            color = VxMuted, fontSize = 13.sp, lineHeight = 19.sp, textAlign = TextAlign.Center)
                    }
                    if (recoveryReady) {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            key(userId) { ContactDirectoryEntry(userId, safetyRepository) }
                            LocalInbox.current?.let { LocalProfileButton(it) }
                        }
                    }
                    VxProfileHeading("Privacy and storage")
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(VxPanel)) {
                        VxProfileTile("App Lock", VxBlue, Modifier.fillMaxWidth(), openAppLock) {
                            Icon(Icons.Outlined.Lock, null)
                        }
                        if (recoveryReady) {
                            VxProfileTile("Hardened tools", VxBlue, Modifier.fillMaxWidth(), tools) {
                                Icon(Icons.Outlined.Star, null)
                            }
                            VxProfileTile("Media and storage", VxSky, Modifier.fillMaxWidth(), mediaSettings) {
                                Icon(Icons.Outlined.Settings, null)
                            }
                            VxProfileTile("Chat backups", VxSky, Modifier.fillMaxWidth(), history) {
                                Icon(Icons.Outlined.Email, null)
                            }
                        } else VxProfileTile("Set up recovery", VxSky, Modifier.fillMaxWidth(), setupRecovery) {
                            Icon(Icons.Outlined.CheckCircle, null)
                        }
                    }
                    if (recoveryReady) {
                        VxProfileHeading("Recovery and safety")
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(VxPanel).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Outlined.CheckCircle, null, Modifier.size(20.dp), tint = VxBlue)
                                Text("Recovery is set up", color = VxWhite, fontWeight = FontWeight.SemiBold)
                            }
                            Text("Keep your saved key somewhere private. $RECOVERED_HISTORY_NOTE",
                                color = Muted, fontSize = 14.sp, lineHeight = 21.sp)
                            HorizontalDivider(color = VxMuted.copy(alpha = .12f))
                            MessengerSafetySettings(userId, safetyRepository)
                        }
                        val alertStatus = when {
                            !alertsRequested -> "Background alerts are off"
                            !alertsAllowed -> "Android is blocking message and call alerts"
                            alertsRunning -> "Background alerts are on"
                            else -> "Background alerts are paused"
                        }
                        VxProfileHeading("Notifications")
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(VxPanel).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(alertStatus, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                                color = if (alertsRequested && !alertsAllowed) VxCoral else VxWhite)
                            Text("Alerts say “New Vellivex message”. Android controls sound, banners and lock-screen display. Reopen Messenger after force-stopping it.",
                                color = Muted, fontSize = 14.sp, lineHeight = 21.sp)
                            Text("Enable background alerts to ring for incoming calls while Messenger is in the background.",
                                fontSize = 14.sp, lineHeight = 21.sp)
                            OutlinedButton(onClick = toggleAlerts, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                Text(if (alertsRequested) "Stop background alerts" else "Enable background alerts",
                                    textAlign = TextAlign.Center)
                            }
                            HorizontalDivider(color = VxMuted.copy(alpha = .12f))
                            MessengerNotificationOptions()
                            MessengerAlertReadiness(alertsRequested, alertsRunning)
                        }
                        MessengerUpdateCard(updateCheck)
                    }
                    HorizontalDivider(color = VxMuted.copy(alpha = .12f))
                    TextButton(onClick = deleteAccount, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Delete account", color = VxCoral)
                    }
                    Text("Vellivex Messenger ${BuildConfig.VERSION_NAME}\nFree core messaging", color = Muted,
                        fontSize = 12.sp, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun VxProfileHeading(title: String) {
    Text(title, Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp).semantics {
        this[androidx.compose.ui.semantics.SemanticsProperties.Heading] = Unit
    }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = VxBlue)
}

@Composable
private fun VxProfileTile(title: String, tint: Color, modifier: Modifier, action: () -> Unit, icon: @Composable () -> Unit) {
    Row(modifier.clickable(role = Role.Button, onClick = action).heightIn(min = 64.dp)
        .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(13.dp)).background(tint.copy(alpha = .12f)), Alignment.Center) {
            CompositionLocalProvider(LocalContentColor provides tint, content = icon)
        }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = VxWhite)
        Text("›", Modifier.clearAndSetSemantics {}, color = VxMuted, fontSize = 25.sp)
    }
}

@Composable
private fun VerificationDialog(v: MessengerVerification, busy: Boolean, checkCode: Boolean, confirmed: Boolean,
    accept: () -> Unit, confirm: () -> Unit, reject: () -> Unit, cancel: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, title = { Text("Verify your contact") },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(v.userId, color = Muted, fontSize = 12.sp)
            when (v.stage) {
                MessengerVerificationStage.Incoming -> Text(if (checkCode)
                    "Check the contact security code together before starting a fresh verification."
                    else "Your contact wants to verify this conversation. Compare the code in person or over a call you trust.")
                MessengerVerificationStage.Waiting -> Text("Waiting for your contact…")
                MessengerVerificationStage.Compare -> {
                    Text("Do these symbols or numbers match exactly on both phones?")
                    if (v.symbols.isNotEmpty()) Text(v.symbols.joinToString("  "), fontSize = 28.sp, textAlign = TextAlign.Center, lineHeight = 42.sp)
                    if (v.numbers.isNotEmpty()) Text(v.numbers.joinToString("  "), fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text("Compare every item in order with the other person. If either account key changes, start again.",
                        color = Muted, fontSize = 13.sp)
                }
                MessengerVerificationStage.Done -> Text(when {
                    checkCode -> "Check the saved contact code before sending."
                    confirmed -> "Contact verified. You can now send private messages."
                    else -> "Waiting for this phone to confirm your contact. Check the conversation before sending."
                })
                MessengerVerificationStage.Failed -> Text(if (checkCode)
                    "Verification stopped. Open Contact security code and check both phones in person."
                    else "Verification did not complete. Try again with your contact.")
            }
        } },
        confirmButton = {
            when (v.stage) {
                MessengerVerificationStage.Incoming -> TextButton(onClick = accept, enabled = !busy && !checkCode) { Text("Compare codes") }
                MessengerVerificationStage.Compare -> TextButton(onClick = confirm,
                    enabled = !busy && !checkCode && v.completeChallenge()) { Text("They match") }
                MessengerVerificationStage.Done, MessengerVerificationStage.Failed -> TextButton(onClick = cancel) { Text("Done") }
                else -> Unit
            }
        }, dismissButton = { if (v.stage != MessengerVerificationStage.Done && v.stage != MessengerVerificationStage.Failed) TextButton(
            onClick = if (v.stage == MessengerVerificationStage.Compare) reject else cancel,
            enabled = !busy,
        ) {
            Text(if (v.stage == MessengerVerificationStage.Compare) "They don't match" else "Cancel")
        } })
}

private fun connectionText(connection: MessengerConnection): String = when (connection) {
    MessengerConnection.SignedOut -> "Signed out"
    MessengerConnection.Connecting -> "Connecting…"
    MessengerConnection.Syncing -> "Catching up…"
    MessengerConnection.Synced -> "Connected"
    MessengerConnection.Offline -> "Offline · waiting for a connection"
}

private fun messageCaption(message: MessengerMessage, readers: Int = 0, group: Boolean = false): String {
    val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(message.timestampMillis))
    return if (!message.own) time else "$time · " + when (message.delivery) {
        MessengerDelivery.Queued -> "Queued"
        MessengerDelivery.Sent -> when {
            readers > 0 -> if (group) "Read by $readers" else "Read"
            group && message.groupDeliveredTo.isNotEmpty() -> "Delivered to " + message.groupDeliveredTo.size
            !group && message.deviceDelivered -> if (message.attachment == null) "Delivered" else "Message delivered"
            else -> "Sent to server"
        }
        MessengerDelivery.Failed -> "Not sent"
        MessengerDelivery.Received -> "Received"
    }
}
