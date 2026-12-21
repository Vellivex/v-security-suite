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
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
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
    private var foreground = false
    private var lastAccount: String? = null
    private var lastRoom: String? = null
    private var postedCall: String? = null
    private var listensForScreenOff = false
    private var listensForNetwork = false
    private val connectivity get() = getSystemService(ConnectivityManager::class.java)
    private val reconnect = Channel<Unit>(Channel.CONFLATED)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private var lastUsable: Network? = null
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (capabilities.permitsInternet()) {
                if (network != lastUsable) reconnect.trySend(Unit)
                lastUsable = network
            } else if (network == lastUsable) lastUsable = null
        }
        override fun onLost(network: Network) {
            if (lastUsable == network) lastUsable = null
        }
    }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) redactPostedPreview()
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
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        listensForScreenOff = true

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repository.backgroundMessageEvents.collect { event ->
                val readingThisChat = appVisible.value && repository.state.value.selectedRoomId == event.roomId &&
                    getSystemService(PowerManager::class.java)?.isInteractive == true &&
                    getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
                val account = repository.state.value.userId
                if (!readingThisChat && account != null && event.account == account &&
                    repository.safetyAllows(account, event.roomId, event.sender, event.id, event.timestamp) &&
                    repository.state.value.rooms.any { it.id == event.roomId && it.peerVerified } &&
                    !messenger.alertPreferences.isMuted(account, event.roomId)) {
                    publishIncomingMessage(account, event.roomId, event.preview)
                }
            }
        }
        scope.launch {
            combine(repository.incomingCall, appVisible, messenger.alertPreferences.revision,
                repository.state, MessengerCallNotifications.actionRevision) { call, visible, _, current, _ ->
                if (call != null && current.allowsRinging(call, System.currentTimeMillis()) &&
                    current.permitsIncomingAnswer(call) && canRing(call.callee, call.roomId))
                    call to (visible || MessengerCallNotifications.handled(call)) else null
            }.distinctUntilChanged().collect { pending ->
                if (pending == null || pending.second) {
                    if (postedCall != null) notifications.cancel(MessengerCallNotifications.ID)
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
            combine(repository.incomingGroupCall, repository.incomingCall, appVisible, messenger.alertPreferences.revision,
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
            messenger.alertPreferences.revision.collect {
                val account = lastAccount
                val room = lastRoom
                if (account != null && room != null && messenger.alertPreferences.isMuted(account, room)) {
                    notifications.cancel(INCOMING_MESSAGE_NOTIFICATION_ID)
                    clearLastMessage()
                } else if (account != null && (!messenger.alertPreferences.previews || messenger.emergency.lock.enabled)) {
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
                    }
                }
        }
        active.value = true
        if (state.userId == null) restoreWhenConnected()
        return START_STICKY
    }

    private fun canRing(account: String, room: String): Boolean =
        messenger.calls.current == null && !messenger.calls.groupCallActive &&
            messenger.alertPreferences.enabled.value && !messenger.emergency.phase().blocksMessenger &&
            !messenger.alertPreferences.isMuted(account, room) &&
            channelEnabled(notifications, MessengerCallNotifications.CHANNEL)

    private fun NetworkCapabilities.permitsInternet(): Boolean =
        hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            !hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)

    private fun restoreState(): AlertRestoreState {
        val state = repository.state.value
        if (!foreground || !state.hasSavedSession || !messenger.alertPreferences.enabled.value ||
            messenger.emergency.phase().blocksMessenger || !notificationsAllowed(this)) return AlertRestoreState.Stop
        if (state.userId != null) return AlertRestoreState.Ready
        if (state.busy) return AlertRestoreState.Busy
        // Do not depend on Android's connectivity probe. It can be disabled by the user.
        val online = try {
            val manager = connectivity
            manager == null || manager.activeNetwork?.let { manager.getNetworkCapabilities(it)?.permitsInternet() } == true
        } catch (_: SecurityException) { true }
        return if (online) AlertRestoreState.Try else AlertRestoreState.Offline
    }

    private fun restoreWhenConnected() {
        try {
            connectivity?.registerDefaultNetworkCallback(networkCallback)
            listensForNetwork = connectivity != null
        } catch (_: RuntimeException) {
            // A bounded timer still handles recovery when callbacks are unavailable.
        }
        scope.launch {
            try {
                val restored = restoreAlertSession(::restoreState, repository::restore) { timeout ->
                    withTimeoutOrNull(timeout) { reconnect.receiveCatching().getOrNull() } != null
                }
                if (!restored) stopSelf()
            } finally {
                // Once a session is open, the Matrix SDK owns subsequent connectivity changes.
                releaseNetworkListener()
            }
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
        if (listensForScreenOff) unregisterReceiver(screenOff)
        releaseNetworkListener()
        reconnect.close()
        scope.cancel()
        clearLastMessage()
        if (foreground) {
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
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun clearLastMessage() {
        lastAccount = null
        lastRoom = null
    }

    private fun publishIncomingMessage(account: String, room: String, candidate: String?) {
        val keyguard = getSystemService(KeyguardManager::class.java)
        val canPreview = keyguard?.isDeviceSecure == true && !keyguard.isKeyguardLocked &&
            getSystemService(PowerManager::class.java)?.isInteractive == true
        val preview = if (canPreview && candidate != null)
            messenger.alertPreferences.previewForVerifiedText(candidate, messenger.emergency.lock.enabled) else null
        lastAccount = account
        lastRoom = room
        postNotification(INCOMING_MESSAGE_NOTIFICATION_ID, incomingNotification(this, preview))
    }

    private fun redactPostedPreview() {
        val previous = notifications.activeNotifications.firstOrNull { it.id == INCOMING_MESSAGE_NOTIFICATION_ID }
        if (previous?.notification?.visibility != Notification.VISIBILITY_SECRET) return
        postNotification(INCOMING_MESSAGE_NOTIFICATION_ID, incomingNotification(this, null, quietUpdate = true))
    }

    @SuppressLint("MissingPermission") // Checked below, including channel and app-level settings.
    private fun postNotification(id: Int, notification: Notification) {
        if (messenger.emergency.phase().blocksMessenger || !notificationsAllowed(this)) {
            stopSelf()
            return
        }
        try {
            notifications.notify(id, notification)
        } catch (_: SecurityException) {
            // Permission can be withdrawn between the check and posting.
            stopSelf()
        }
    }

    companion object {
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

        internal fun incomingNotification(context: Context, preview: String?, quietUpdate: Boolean = false): Notification {
            fun builder(text: String) = NotificationCompat.Builder(context, INCOMING_MESSAGES_CHANNEL)
                .setSmallIcon(R.drawable.ic_messenger_notification)
                .setContentTitle("New Vellivex message")
                .setContentText(text)
                .setContentIntent(openAppIntent(context, INCOMING_MESSAGE_NOTIFICATION_ID))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setOnlyAlertOnce(quietUpdate)
                .setAutoCancel(true)
            val generic = "Open Vellivex to view it."
            val publicVersion = builder(generic).setVisibility(NotificationCompat.VISIBILITY_PUBLIC).build()
            // SECRET keeps an already-posted snippet off a secure keyguard even before the screen-off
            // broadcast arrives. Replace it with a normal generic alert once the device is locked.
            return builder(preview ?: generic)
                .setVisibility(if (preview == null) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_SECRET)
                .setLocalOnly(preview != null)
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
