package com.vellivex.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MessengerBackgroundSyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val messenger get() = application as MessengerApplication
    private val repository get() = messenger.repository
    private val notifications get() = requireNotNull(getSystemService(NotificationManager::class.java))
    @Volatile private var foreground = false
    private var lastAccount: String? = null
    private var lastRoom: String? = null
    private var postedCall: String? = null
    private var listensForDevice = false
    private var listensForNetwork = false
    private val connectivity get() = getSystemService(ConnectivityManager::class.java)
    private val reconnect = AlertRestoreWakeups()
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private var lastUsable: Network? = null
        @Volatile var blocked: Network? = null
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (capabilities.permitsInternet()) {
                if (network != lastUsable) reconnect.networkReturned()
                lastUsable = network
            } else if (network == lastUsable) lastUsable = null
        }
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            // Android can restore this app's access without changing networks.
            if (blocked) this.blocked = network
            else if (this.blocked == network) {
                this.blocked = null
                reconnect.networkReturned()
            }
        }
        override fun onLost(network: Network) {
            if (blocked == network) blocked = null
            if (lastUsable == network) lastUsable = null
        }
    }
    private val deviceState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    MessengerPrivateClipboard.clearOwned(context)
                    redactPostedPreview()
                }
                Intent.ACTION_SCREEN_ON -> reconnect.check()
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED ->
                    if (getSystemService(PowerManager::class.java)?.isDeviceIdleMode == false)
                        reconnect.networkReturned()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) messenger.alertPreferences.setEnabled(false)
        if (messenger.emergency.phase().blocksMessenger) {
            messenger.emergency.resumePending()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == MessengerGroupCallNotifications.DECLINE) {
            val id = MessengerGroupCallNotifications.takeDecline(intent)
            if (foreground && id != null) scope.launch {
                val state = repository.state.value
                val self = state.userId ?: return@launch
                val event = repository.incomingGroupCall.value ?: return@launch
                if (event.call.id == id && repository.incomingCall.value == null &&
                    state.allowsRinging(event, System.currentTimeMillis()) && canRing(self, event.call.roomId))
                    repository.declineGroupCall(id)
            }
            if (!foreground) stopSelf()
            return if (foreground) START_STICKY else START_NOT_STICKY
        }
        if (intent?.action == MessengerCallNotifications.ACTION_DECLINE) {
            val callId = MessengerCallNotifications.declineRequest(intent)
            if (foreground && callId != null) scope.launch {
                val invite = repository.incomingCall.value ?: return@launch
                if (invite.callId == callId && repository.state.value.allowsRinging(invite, System.currentTimeMillis()) &&
                    canRing(invite.callee, invite.roomId)) repository.declineIncomingCall(callId)
            }
            if (!foreground) stopSelf()
            return if (foreground) START_STICKY else START_NOT_STICKY
        }
        val state = repository.state.value
        if ((intent != null && intent.action != ACTION_START) || !messenger.alertPreferences.enabled.value ||
            repository.alertSync.value == AlertSyncHealth.AuthRejected ||
            (!state.hasSavedSession && state.userId == null) || !canShowNotifications(this)
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (foreground) return START_STICKY

        val connection = repository.state.value.connection
        val serviceType = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        try {
            ServiceCompat.startForeground(this, SYNC_STATUS_NOTIFICATION_ID, statusNotification(connection), serviceType)
        } catch (_: SecurityException) {
            stopSelf()
            return START_NOT_STICKY
        } catch (_: IllegalStateException) {
            stopSelf()
            return START_NOT_STICKY
        }
        foreground = true
        // An earlier process may have stopped before replacing its unlocked preview.
        redactPostedPreview()
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        ContextCompat.registerReceiver(this, deviceState, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        listensForDevice = true

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repository.backgroundMessageEvents.collect { event ->
                val readingThisChat = appVisible.value && repository.state.value.selectedRoomId == event.roomId &&
                    getSystemService(PowerManager::class.java)?.isInteractive == true &&
                    getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
                val account = repository.state.value.userId
                if (!readingThisChat && account != null && event.account == account &&
                    repository.safetyAllows(account, event.roomId, event.sender, event.id, event.timestamp) &&
                    repository.state.value.rooms.any { it.id == event.roomId && it.peerVerified } &&
                    messenger.alertPreferences.enabled.value && messenger.alertPreferences.messagesAllowedNow() &&
                    !messenger.alertPreferences.isMuted(account, event.roomId)) {
                    publishIncomingMessage(event)
                }
            }
        }
        scope.launch {
            combine(repository.incomingCall, appVisible, messenger.alertPreferences.alertRevision,
                repository.state, MessengerCallNotifications.actionRevision) { call, visible, _, current, _ ->
                if (call != null && current.allowsRinging(call, System.currentTimeMillis()) &&
                    current.permitsIncomingAnswer(call) && canRing(call.callee, call.roomId))
                    call to (visible || MessengerCallNotifications.handled(call)) else null
            }.distinctUntilChanged().collect { pending ->
                if (pending == null || pending.second) {
                    // The previous process may have left an expired card with no live ticket.
                    notifications.cancel(MessengerCallNotifications.ID)
                    postedCall = null
                    // Opening the foreground activity must not invalidate a just-tapped Answer.
                    if (pending == null) MessengerCallNotifications.invalidate()
                    else MessengerCallNotifications.retainOnly(pending.first)
                } else {
                    val call = pending.first
                    // The flow can conflate a hang-up followed immediately by
                    // a verified redial. Reset only the old card's alert state.
                    if (postedCall != null && postedCall != call.callId) notifications.cancel(MessengerCallNotifications.ID)
                    postNotification(MessengerCallNotifications.ID, MessengerCallNotifications.notification(this@MessengerBackgroundSyncService, call))
                    postedCall = call.callId
                }
            }
        }
        scope.launch {
            combine(repository.incomingGroupCall, repository.incomingCall, appVisible, messenger.alertPreferences.alertRevision,
                repository.state) { event, direct, visible, _, current ->
                val self = current.userId
                if (self != null && direct == null && event != null &&
                    current.allowsRinging(event, System.currentTimeMillis()) && canRing(self, event.call.roomId))
                    Triple(event.call, self, visible) else null
            }.distinctUntilChanged().collect { pending ->
                if (pending == null || pending.third) {
                    notifications.cancel(MessengerGroupCallNotifications.ID)
                    if (pending == null) MessengerGroupCallNotifications.invalidate()
                    else MessengerGroupCallNotifications.retainOnly(pending.first, pending.second)
                } else {
                    val (call, self) = pending
                    postNotification(MessengerGroupCallNotifications.ID,
                        MessengerGroupCallNotifications.notification(this@MessengerBackgroundSyncService, call, self))
                }
            }
        }
        scope.launch {
            combine(repository.state, appVisible) { state, visible -> state to visible }.collect { (state, visible) ->
                val room = lastRoom ?: return@collect
                val target = MessengerQuickReply.target()
                if (lastAccount != state.userId || state.recovery != MessengerRecovery.Ready ||
                    state.rooms.none { it.id == room && it.peerVerified && it.encrypted } ||
                    (visible && state.selectedRoomId == room && MessengerQuickReply.unlocked(this@MessengerBackgroundSyncService))) {
                    notifications.cancel(INCOMING_MESSAGE_NOTIFICATION_ID)
                    clearLastMessage()
                } else if (target != null && (!target.matches(state) ||
                        !repository.safetyAllows(target.account, target.room, target.sender, target.event, target.sentAt))) {
                    redactPostedPreview()
                }
            }
        }
        scope.launch {
            messenger.alertPreferences.alertRevision.collect {
                val account = lastAccount
                val room = lastRoom
                if (!messenger.alertPreferences.messagesAllowedNow() ||
                    (account != null && room != null && messenger.alertPreferences.isMuted(account, room))) {
                    notifications.cancel(INCOMING_MESSAGE_NOTIFICATION_ID)
                    clearLastMessage()
                } else if (account != null && (room == null || !messenger.alertPreferences.previews ||
                        messenger.emergency.lock.enabled ||
                        messenger.alertPreferences.alertDetails(account, room) != ChatAlertDetails.Inherit)) {
                    redactPostedPreview()
                }
            }
        }
        scope.launch {
            repository.state.map { Triple(it.hasSavedSession, it.connection, it.needsSessionRestore) }
                .distinctUntilChanged().collect { (saved, phase, needsRestore) ->
                    if (!saved || !notificationsAllowed(this@MessengerBackgroundSyncService)) {
                        stopSelf()
                    } else {
                        postNotification(SYNC_STATUS_NOTIFICATION_ID, statusNotification(phase, needsRestore))
                        reconnect.check()
                    }
                }
        }
        active.value = true
        maintainConnection()
        return START_STICKY
    }

    private fun canRing(account: String, room: String): Boolean =
        !messenger.emergency.lock.quietUntilPin && messenger.calls.current == null && !messenger.calls.groupCallActive &&
            messenger.alertPreferences.enabled.value && !messenger.emergency.phase().blocksMessenger &&
            repository.alertSync.value != AlertSyncHealth.AuthRejected &&
            messenger.alertPreferences.callsAllowedNow() && !messenger.alertPreferences.isMuted(account, room) &&
            channelEnabled(notifications, MessengerCallNotifications.CHANNEL)

    private fun NetworkCapabilities.permitsInternet(): Boolean =
        hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            !hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)

    private fun restoreState(): AlertRestoreState {
        val state = repository.state.value
        val health = repository.alertSync.value
        if (!foreground || health == AlertSyncHealth.AuthRejected || !state.hasSavedSession ||
            !messenger.alertPreferences.enabled.value || messenger.emergency.phase().blocksMessenger ||
            !notificationsAllowed(this)) return AlertRestoreState.Stop
        if (state.userId != null && health == AlertSyncHealth.Managed) return AlertRestoreState.Ready
        if (state.busy) return AlertRestoreState.Busy
        // Do not depend on Android's connectivity probe. It can be disabled by the user.
        val online = try {
            val manager = connectivity
            manager == null || manager.activeNetwork?.let {
                it != networkCallback.blocked && manager.getNetworkCapabilities(it)?.permitsInternet() == true
            } == true
        } catch (_: SecurityException) { true }
        if (!online) return AlertRestoreState.Offline
        return if (state.userId == null) AlertRestoreState.Try else AlertRestoreState.Restart
    }

    private fun maintainConnection() {
        try {
            connectivity?.registerDefaultNetworkCallback(networkCallback)
            listensForNetwork = connectivity != null
        } catch (_: RuntimeException) {
            // A bounded timer still handles recovery when callbacks are unavailable.
        }
        scope.launch {
            combine(repository.alertSync, messenger.alertPreferences.enabled) { health, enabled -> health to enabled }
                .collect { (health, enabled) ->
                    if (!enabled || health == AlertSyncHealth.AuthRejected) stopSelf()
                    reconnect.check()
                }
        }
        scope.launch {
            maintainAlertSession(
                state = ::restoreState,
                restore = repository::restore,
                restart = { repository.restartAlertSync { restoreState() == AlertRestoreState.Restart } },
                elapsed = SystemClock::elapsedRealtime,
                waitForChange = reconnect::waitForChange,
            )
            stopSelf()
        }
    }

    private fun releaseNetworkListener() {
        if (!listensForNetwork) return
        listensForNetwork = false
        try {
            connectivity?.unregisterNetworkCallback(networkCallback)
        } catch (_: IllegalArgumentException) {
            // The OS has already dropped this registration.
        }
    }

    override fun onDestroy() {
        if (listensForDevice) unregisterReceiver(deviceState)
        releaseNetworkListener()
        scope.cancel()
        reconnect.close()
        clearLastMessage()
        if (foreground) {
            foreground = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            notifications.cancel(INCOMING_MESSAGE_NOTIFICATION_ID)
            notifications.cancel(MessengerCallNotifications.ID)
            notifications.cancel(MessengerGroupCallNotifications.ID)
            MessengerGroupCallNotifications.invalidate()
            MessengerCallNotifications.invalidate()
        }
        active.value = false
        super.onDestroy()
    }

    private fun statusNotification(phase: MessengerConnection, restoreNeeded: Boolean = false): Notification {
        val status = if (restoreNeeded) "Waiting to reconnect" else when (phase) {
            MessengerConnection.Synced -> "Connected"
            MessengerConnection.Offline -> "Waiting for a connection"
            else -> "Connecting"
        }
        val stop = PendingIntent.getService(
            this,
            SYNC_STATUS_NOTIFICATION_ID,
            Intent(this, MessengerBackgroundSyncService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, SYNC_STATUS_CHANNEL)
            .setSmallIcon(R.drawable.ic_messenger_notification)
            .setContentTitle("Vellivex background alerts")
            .setContentText(status)
            .setContentIntent(openAppIntent(this, SYNC_STATUS_NOTIFICATION_ID))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setLocalOnly(true)
            .setAllowSystemGeneratedContextualActions(false)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(true)
            .addAction(NotificationCompat.Action.Builder(0, "Stop", stop).setAuthenticationRequired(true).build())
            .build()
    }

    private var replyExpiry: kotlinx.coroutines.Job? = null

    private fun clearLastMessage() {
        replyExpiry?.cancel()
        MessengerQuickReply.invalidate()
        lastAccount = null
        lastRoom = null
        previewRoom = null
    }

    // Serialize the last privacy check and reply ticket creation with preference
    // writes. A change can then revoke the ticket even before the collector runs.
    private fun publishIncomingMessage(event: VerifiedMessageEvent): Unit = synchronized(messenger.alertPreferences) {
        // The event may have expired while queued. Leave a newer card untouched.
        val now = System.currentTimeMillis()
        val pending = repository.timerRefreshPending(event.roomId)
        val policy = repository.safetyPolicy(event.account) ?: return@synchronized
        // A creator update may have arrived since decryption. Never put the
        // original content or a quick-reply action on a newly timed card.
        val deadline = listOfNotNull(event.expiresAt, policy.sharedDeadline(event.roomId, event.timestamp)).minOrNull()
        if (deadline != null && deadline <= now) return@synchronized
        val timeout = deadline?.let { if (it == Long.MAX_VALUE) 0L else it - now }
        replyExpiry?.cancel()
        MessengerQuickReply.invalidate()
        // A chat can be hidden after decryption but before the notification is posted.
        val preview = if (!messenger.screenGuard.blocked && !pending && deadline == null &&
            MessengerQuickReply.unlocked(this) && event.preview != null)
            messenger.alertPreferences.previewForVerifiedText(event.account, event.roomId, event.preview,
                messenger.emergency.lock.enabled) else null
        val reply = event.reply?.takeIf { target ->
            preview != null && messenger.alertPreferences.quickReplies && target.account == event.account &&
                target.room == event.roomId && target.sender == event.sender && target.event == event.id &&
                target.sentAt == event.timestamp && target.fresh(System.currentTimeMillis()) &&
                target.matches(repository.state.value)
        }
        lastAccount = event.account
        lastRoom = event.roomId
        val notification = incomingNotification(this, preview, reply = reply, timedFor = timeout, sentAt = event.timestamp)
        val hasPreview = notification.visibility == Notification.VISIBILITY_SECRET
        previewRoom = event.roomId.takeIf { hasPreview }
        postNotification(INCOMING_MESSAGE_NOTIFICATION_ID, notification)
        val expiry = notification.timeoutAfter
        if (hasPreview && reply != null) replyExpiry = scope.launch {
            kotlinx.coroutines.delay(expiry)
            if (MessengerQuickReply.target() === reply) redactPostedPreview()
        }
    }

    private fun redactPostedPreview() {
        MessengerQuickReply.invalidate()
        val mayBeQueued = previewRoom != null
        previewRoom = null
        val previous = notifications.activeNotifications.firstOrNull { it.id == INCOMING_MESSAGE_NOTIFICATION_ID }
        if (previous?.notification?.visibility != Notification.VISIBILITY_SECRET) {
            // A notify() submitted just before screen-off may still be queued.
            if (mayBeQueued) notifications.cancel(INCOMING_MESSAGE_NOTIFICATION_ID)
            return
        }
        postNotification(INCOMING_MESSAGE_NOTIFICATION_ID, incomingNotification(this, null, quietUpdate = true))
    }

    @SuppressLint("MissingPermission") // Checked below, including channel and app-level settings.
    private fun postNotification(id: Int, notification: Notification) {
        if (messenger.emergency.phase().blocksMessenger || !notificationsAllowed(this)) {
            stopSelf()
            return
        }
        try {
            if (id != SYNC_STATUS_NOTIFICATION_ID && messenger.emergency.lock.quietUntilPin) return
            notifications.notify(id, notification)
            // A concurrent manual lock may have just removed all posted alerts.
            if (id != SYNC_STATUS_NOTIFICATION_ID && messenger.emergency.lock.quietUntilPin) notifications.cancel(id)
        } catch (_: SecurityException) {
            // Permission can be withdrawn between the check and posting.
            stopSelf()
        }
    }

    companion object {
        @Volatile internal var previewRoom: String? = null
            private set
        const val SYNC_STATUS_CHANNEL = "vellivex_sync_status"
        const val INCOMING_MESSAGES_CHANNEL = "vellivex_incoming_messages"
        const val SYNC_STATUS_NOTIFICATION_ID = 1001
        const val INCOMING_MESSAGE_NOTIFICATION_ID = 1002
        private const val ACTION_START = "com.vellivex.messenger.action.START_BACKGROUND_SYNC"
        private const val ACTION_STOP = "com.vellivex.messenger.action.STOP_BACKGROUND_SYNC"
        private val active = MutableStateFlow(false)
        val running: StateFlow<Boolean> = active.asStateFlow()
        private val appVisible = MutableStateFlow(false)

        fun setAppVisible(visible: Boolean) {
            appVisible.value = visible
        }

        fun canShowNotifications(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false
            // Recreating a channel with lower importance can lower an untouched channel.
            // Preserve both the old Alpha10 channel and any system/user adjustments.
            val missing = listOf(
                MessengerCallNotifications.channel(),
                NotificationChannel(SYNC_STATUS_CHANNEL, "Background connection", NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(INCOMING_MESSAGES_CHANNEL, "Incoming messages", NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true) },
            ).filter { manager.getNotificationChannel(it.id) == null }
            if (missing.isNotEmpty()) manager.createNotificationChannels(missing)
            return notificationsAllowed(context)
        }

        /** Call from a visible activity after the user enables background alerts. */
        fun start(context: Context): Boolean {
            val app = context.applicationContext as MessengerApplication
            if (app.emergency.phase().blocksMessenger || !canShowNotifications(context)) return false
            app.alertPreferences.setEnabled(true)
            return resumeIfEnabled(context)
        }

        internal fun resumeIfEnabled(context: Context): Boolean {
            val app = context.applicationContext as MessengerApplication
            if (!app.alertPreferences.enabled.value || !MessengerSessionStore(app, "default").exists() ||
                app.emergency.phase().blocksMessenger || !canShowNotifications(context)) return false
            return try {
                val intent = Intent(context, MessengerBackgroundSyncService::class.java).setAction(ACTION_START)
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (_: SecurityException) {
                false
            } catch (_: IllegalStateException) {
                false
            }
        }

        fun stop(context: Context) {
            (context.applicationContext as MessengerApplication).alertPreferences.setEnabled(false)
            context.stopService(Intent(context, MessengerBackgroundSyncService::class.java))
        }

        internal fun incomingNotification(context: Context, preview: String?, quietUpdate: Boolean = false,
            reply: QuickReplyTarget? = null, timedFor: Long? = null, sentAt: Long? = reply?.sentAt): Notification {
            // Zero is an unread local timer with no fixed deadline. It still gets
            // a generic, phone-only alert with no reply action.
            val blocked = (context.applicationContext as? MessengerApplication)?.screenGuard?.blocked == true
            val exposure = messageAlertExposure(preview != null, timedFor, sentAt, System.currentTimeMillis(), blocked)
            val snippet = preview.takeIf { exposure.showText }
            fun builder(text: String) = NotificationCompat.Builder(context, INCOMING_MESSAGES_CHANNEL)
                .setSmallIcon(R.drawable.ic_messenger_notification)
                .setContentTitle("New Vellivex message")
                .setContentText(text)
                .setContentIntent(openAppIntent(context, INCOMING_MESSAGE_NOTIFICATION_ID))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setLocalOnly(true)
                .setAllowSystemGeneratedContextualActions(false)
                .setOnlyAlertOnce(quietUpdate)
                .setAutoCancel(true)
            val generic = "Open Vellivex to view it."
            val publicVersion = builder(generic).setVisibility(NotificationCompat.VISIBILITY_PUBLIC).build()
            // SECRET keeps an already-posted snippet off a secure keyguard even before the screen-off
            // broadcast arrives. Replace it with a normal generic alert once the device is locked.
            return builder(snippet ?: generic)
                .setVisibility(if (snippet == null) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_SECRET)
                .apply {
                    if (exposure.timeoutMillis > 0L) setTimeoutAfter(exposure.timeoutMillis)
                    if (snippet != null && reply != null && reply.sentAt == sentAt && !quietUpdate) {
                        setContentTitle(reply.label)
                        addAction(MessengerQuickReply.action(context, reply))
                    }
                }
                .setPublicVersion(publicVersion).build()
        }

        private fun openAppIntent(context: Context, requestCode: Int): PendingIntent = PendingIntent.getActivity(
            context,
            requestCode,
            Intent(context, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        fun settingsIntent(context: Context, channel: String = INCOMING_MESSAGES_CHANNEL): Intent {
            val manager = context.getSystemService(NotificationManager::class.java)
            return if (manager?.areNotificationsEnabled() == true && manager.getNotificationChannel(channel) != null) {
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, channel)
            } else {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        }

        internal fun channelEnabled(manager: NotificationManager, channel: String): Boolean =
            manager.getNotificationChannel(channel)?.importance?.let { it > NotificationManager.IMPORTANCE_NONE } == true

        private fun notificationsAllowed(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false
            return (Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
                manager.areNotificationsEnabled() &&
                (channelEnabled(manager, INCOMING_MESSAGES_CHANNEL) || channelEnabled(manager, MessengerCallNotifications.CHANNEL))
        }
    }
}
