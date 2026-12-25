package com.vellivex.messenger

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.BackupState
import org.matrix.rustcomponents.sdk.BackupSteadyStateListener
import org.matrix.rustcomponents.sdk.BackupUploadState
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.ClientDelegate
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.CreateRoomParameters
import org.matrix.rustcomponents.sdk.EnableRecoveryProgress
import org.matrix.rustcomponents.sdk.EnableRecoveryProgressListener
import org.matrix.rustcomponents.sdk.EncryptedMessage
import org.matrix.rustcomponents.sdk.Encryption
import org.matrix.rustcomponents.sdk.ErrorKind
import org.matrix.rustcomponents.sdk.EventOrTransactionId
import org.matrix.rustcomponents.sdk.EventSendState
import org.matrix.rustcomponents.sdk.IdentityStatusChange
import org.matrix.rustcomponents.sdk.IdentityStatusChangeListener
import org.matrix.rustcomponents.sdk.LatestEventValue
import org.matrix.rustcomponents.sdk.JoinRule
import org.matrix.rustcomponents.sdk.Membership
import org.matrix.rustcomponents.sdk.MembershipState
import org.matrix.rustcomponents.sdk.MessageType
import org.matrix.rustcomponents.sdk.MsgLikeKind
import org.matrix.rustcomponents.sdk.PowerLevels
import org.matrix.rustcomponents.sdk.RecoveryState
import org.matrix.rustcomponents.sdk.RequestConfigOverride
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.ReceiptThread
import org.matrix.rustcomponents.sdk.ReceiptType
import org.matrix.rustcomponents.sdk.TypingNotificationsListener
import org.matrix.rustcomponents.sdk.RoomInfo
import org.matrix.rustcomponents.sdk.RoomHistoryVisibility
import org.matrix.rustcomponents.sdk.RoomListServiceState
import org.matrix.rustcomponents.sdk.RoomListServiceStateListener
import org.matrix.rustcomponents.sdk.RoomMessageLikeEvent
import org.matrix.rustcomponents.sdk.RoomMessageLikeEventsListener
import org.matrix.rustcomponents.sdk.RoomPreset
import org.matrix.rustcomponents.sdk.RoomVisibility
import org.matrix.rustcomponents.sdk.SecretStorageKey
import org.matrix.rustcomponents.sdk.SendTarget
import org.matrix.rustcomponents.sdk.SessionVerificationController
import org.matrix.rustcomponents.sdk.SessionVerificationControllerDelegate
import org.matrix.rustcomponents.sdk.SessionVerificationData
import org.matrix.rustcomponents.sdk.SessionVerificationRequestDetails
import org.matrix.rustcomponents.sdk.ShieldState
import org.matrix.rustcomponents.sdk.SlidingSyncVersionBuilder
import org.matrix.rustcomponents.sdk.SqliteStoreBuilder
import org.matrix.rustcomponents.sdk.SyncService
import org.matrix.rustcomponents.sdk.SyncServiceState
import org.matrix.rustcomponents.sdk.SyncServiceStateObserver
import org.matrix.rustcomponents.sdk.TaskHandle
import org.matrix.rustcomponents.sdk.Timeline
import org.matrix.rustcomponents.sdk.TimelineDiff
import org.matrix.rustcomponents.sdk.TimelineItem
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.TimelineListener
import org.matrix.rustcomponents.sdk.VerificationState
import org.matrix.rustcomponents.sdk.VerificationStateListener
import uniffi.matrix_sdk.BackupDownloadStrategy
import uniffi.matrix_sdk_base.EncryptionState
import uniffi.matrix_sdk_common.BackgroundTaskFailureReason
import uniffi.matrix_sdk_crypto.CollectStrategy
import uniffi.matrix_sdk_crypto.DecryptionSettings
import uniffi.matrix_sdk_crypto.TrustRequirement
import uniffi.matrix_sdk_crypto.UtdCause
import uniffi.ruma_events.StateEventType
import uniffi.ruma_events.MessageLikeEventType

// The SDK retries the same encrypted event with its original Matrix transaction ID.
private const val MEDIA_EVENT_RETRY_LIMIT = 3uL

private fun releaseIdentityObserver(handle: TaskHandle) {
    try { handle.cancel() } finally { handle.close() }
}

internal data class VerifiedMessageEvent(val id: String, val roomId: String, val preview: String? = null,
    val account: String, val sender: String, val timestamp: Long, val reply: QuickReplyTarget? = null,
    val expiresAt: Long? = null)

class MatrixRepository internal constructor(
    context: Context,
    private val sessionNamespace: String,
    private val newSdkClientBuilder: () -> ClientBuilder,
    allowLegacyConferenceFixture: Boolean = false,
    sealedFixture: SealedTestMailbox? = null,
) {
    // The upgrade fixture uses the original constructor while the preceding APK is still installed.
    constructor(context: Context, sessionNamespace: String = "default") :
        this(context, sessionNamespace, { ClientBuilder() })

    private val appContext = context.applicationContext
    private val primarySession = sessionNamespace == "default"
    init {
        require(sealedFixture == null || (BuildConfig.DEBUG && !primarySession &&
            sessionNamespace.startsWith("sealed-fixture-") && !allowLegacyConferenceFixture))
    }
    private val sealedFixture = if (BuildConfig.DEBUG) sealedFixture else null
    private val legacyConferenceFixture = BuildConfig.DEBUG && !primarySession && allowLegacyConferenceFixture
    private val mediaTransfers = Mutex()
    private val auth = MessengerEmailAuth(context.applicationContext)
    private val sessionStore = MessengerSessionStore(context.applicationContext, sessionNamespace)
    private val erasure = MessengerErasure(context.applicationContext, sessionNamespace)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private val mutableState = MutableStateFlow(MessengerState(hasSavedSession = sessionStore.exists()))
    val state: StateFlow<MessengerState> = mutableState.asStateFlow()
    private val mutableAlertSync = MutableStateFlow(AlertSyncHealth.Managed)
    internal val alertSync: StateFlow<AlertSyncHealth> = mutableAlertSync.asStateFlow()
    private val mutableBlockSync = MutableStateFlow(BlockSyncStatus())
    internal val blockSync: StateFlow<BlockSyncStatus> = mutableBlockSync.asStateFlow()
    private val mutableRestoredGuard = MutableStateFlow<RestoredCopyGuard.Snapshot?>(null)
    internal val restoredGuard = mutableRestoredGuard.asStateFlow()
    private val mutableBackgroundMessageEvents =
        MutableSharedFlow<VerifiedMessageEvent>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** In-process routing only. Neither identifier is included in an Android notification. */
    internal val backgroundMessageEvents: SharedFlow<VerifiedMessageEvent> = mutableBackgroundMessageEvents.asSharedFlow()

    // Room-only invalidations for a visible inbox or active search. No events
    // are replayed, stored in settings, or used to generate notifications.
    private val mutableInboxChanges = MutableSharedFlow<String>(extraBufferCapacity = 128, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val inboxChanges: SharedFlow<String> = mutableInboxChanges.asSharedFlow()


    private val groupInvitations = MessengerIncomingGroupCalls(scope) { event ->
        val self = state.value.userId
        if (self != null && self != event.sender && event.call.members.any { it.userId == self })
            MessengerGroupCallTransport(appContext, self, sessionNamespace) else null
    }
    internal val incomingGroupCall = groupInvitations.incoming

    internal suspend fun declineGroupCall(id: String) {
        val self = state.value.userId ?: return
        val event = groupInvitations.take(id) ?: return
        if (self == event.sender || event.call.members.none { it.userId == self }) return
        // Taking the invitation dismisses its UI and can cancel the effect that initiated the decline.
        withContext(NonCancellable + Dispatchers.IO) {
            try { MessengerGroupCallTransport(appContext, self, sessionNamespace).decline(event.call) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Dismissal stays local if the call already ended or the server is offline. */ }
        }
    }

    internal suspend fun openGroupCallInvitation(event: MessengerGroupCallEvent): MessengerRoom? =
        operation(null, "Could not open the verified group call.") {
            val c = requireConnection()
            val self = c.client.userId()
            if (groupInvitations.incoming.value != event || self == event.sender || event.call.members.none { it.userId == self }) return@operation null
            c.client.getRoom(event.call.roomId)?.use { room ->
                val fresh = currentGroupCallRoom(c, room) ?: return@use null
                if (!event.call.current() || !event.call.binding.matches(fresh) ||
                    !MessengerGroupCallTransport(appContext, self, sessionNamespace).invitationOpen(event.call) ||
                    groupInvitations.take(event.call.id) != event) return@use null
                if (opened?.room?.id != fresh.id || opened?.matches(fresh) != true) {
                    updateSdkRoomSubscriptions(c, state.value.rooms, fresh.id)
                    closeTimeline(fresh.id)
                    attachTimeline(c, room, fresh)
                }
                mutableState.update { it.copy(selectedRoomId = fresh.id) }
                fresh
            }
        }

    // Never cache an entitlement or a contact decision in a draft, notification or outbox.
    internal fun maximumRestricted(owner: String) = VGuardMaximum.restricted(appContext, owner)

    private fun maximumDelivery(owner: String): MaximumDelivery = when {
        !maximumRestricted(owner) -> MaximumDelivery.Regular
        VGuardMaximum.suspended(appContext, owner) -> MaximumDelivery.Suspended
        else -> MaximumDelivery.VerifiedOnly
    }

    private fun requireStandardAction(c: Connection, reason: String) {
        if (maximumRestricted(c.client.userId())) fail(reason)
    }

    private fun requireMaximumDelivery(c: Connection, room: MessengerRoom, content: JSONObject? = null) {
        val owner = c.client.userId()
        val mode = maximumDelivery(owner)
        mode.block(owner, room, content)?.let { fail(it) }
        // checkCanSendTo refreshes this set, including changes during the sealed handshake.
        if (mode != MaximumDelivery.Regular && room.peerId?.let { it in c.firstContacts } == true)
            fail(MAXIMUM_CONTACT_BLOCK)
    }

    private val incomingCalls = MessengerIncomingCalls(scope, { invite ->
        MessengerCallRelay(appContext, invite.callee, sessionNamespace).isRinging(invite.callId)
    })
    internal val incomingCall: StateFlow<MessengerCallInvite?> = incomingCalls.incoming
    internal fun consumeIncomingCall(callId: String): Boolean {
        val invite = incomingCalls.take(callId) ?: return false
        val current = state.value
        if (!current.permitsIncomingAnswer(invite)) return false
        val room = current.rooms.singleOrNull { it.id == invite.roomId } ?: return false
        return maximumDelivery(invite.callee).block(invite.callee, room) == null
    }

    internal suspend fun declineIncomingCall(callId: String): Boolean {
        val invite = incomingCalls.take(callId) ?: return false
        // Finish notifying the caller even if dismissing this invitation cancels its UI effect.
        return withContext(NonCancellable + Dispatchers.IO) {
            try {
                MessengerCallRelay(appContext, invite.callee, sessionNamespace).end(callId)
                true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { false }
        }
    }

    @Volatile private var connection: Connection? = null
    private var opened: OpenTimeline? = null
    private var challenge: Challenge? = null
    private var closed = false

    suspend fun restore(): Boolean = operation(false, "Could not restore the saved session. Its saved data has been kept on this phone.") {
        if (connection != null) return@operation true
        val saved = sessionStore.read() ?: return@operation false
        try {
            connect(saved)
        } finally {
            saved.storeKey.fill(0)
        }
        true
    }

    suspend fun requestCode(baseUrl: String, email: String): String? =
        operation(null, "Could not request a sign-in code. Check the service address and connection.", requiresFreshSession = true) {
            sendSignInCode(baseUrl, email)
        }

    suspend fun resendCode(): String? = operation(null, "Could not send another sign-in code. Try again.", requiresFreshSession = true) {
        val request = challenge ?: fail("Request a new email code first.")
        sendSignInCode(request.baseUrl, request.email)
    }

    private fun sendSignInCode(baseUrl: String, email: String): String {
        if (connection != null || sessionStore.exists()) {
            fail("Restore or sign out of the saved session before starting another sign-in.")
        }
        val base = auth.checkedBaseUrl(baseUrl)
        val address = email.trim()
        val id = auth.requestCode(base, address)
        challenge = Challenge(base, id, address)
        mutableState.update { it.copy(pendingSignInEmail = address) }
        return id
    }

    suspend fun discardSignInChallenge(): Boolean = operation(false, "Could not change the sign-in email.") {
        if (challenge == null) return@operation false
        challenge = null
        mutableState.update { it.copy(pendingSignInEmail = null) }
        true
    }

    suspend fun verifyCode(code: String): Boolean = operation(false, "Could not complete sign-in. If a session was saved, restore it.", requiresFreshSession = true) {
        if (connection != null || sessionStore.exists()) fail("A saved session already exists.")
        val request = challenge ?: fail("Request a new email code first.")
        val session = auth.verifyCode(request.baseUrl, request.id, code.trim())
        challenge = null
        mutableState.update { it.copy(pendingSignInEmail = null) }
        val stored = sessionStore.newSession(session)
        try {
            sessionStore.write(stored)
            mutableState.update { it.withSavedSessionPresence(true) }
            connect(stored, freshSignIn = true)
        } finally {
            stored.storeKey.fill(0)
        }
        true
    }

    suspend fun prepareRecoveryKey(): String? = operation(null, "Could not create a recovery key. Try again.") {
        val c = requireSessionConnection()
        requireRecoverySetup(c)
        val key = c.pendingRecoveryKey ?: SecretStorageKey().also { c.pendingRecoveryKey = it }
        key.toBase58()
    }

    suspend fun confirmRecoveryKeySaved(lastFour: String): Boolean =
        operation(false, "Could not finish setting up recovery. Keep your key and try again when connected.") {
            val c = requireSessionConnection()
            val key = c.pendingRecoveryKey ?: fail("Create a recovery key first.")
            if (lastFour != key.toBase58().filterNot(Char::isWhitespace).takeLast(4)) {
                fail("Enter the last four characters of your recovery key exactly as shown.")
            }
            requireRecoverySetup(c)
            c.client.encryption().use { encryption ->
                val backupReady = withTimeoutOrNull(RECOVERY_TIMEOUT_MS) {
                    // The supplied key is already saved by the user. Never display or log progress payloads.
                    encryption.enableRecovery(true, key, object : EnableRecoveryProgressListener {
                        override fun onUpdate(status: EnableRecoveryProgress) = Unit
                    })
                    true
                }
                if (backupReady != true) fail("Recovery setup timed out. Keep your recovery key and try again.")
                completeRecovery(c, encryption)
            }
            true
        }

    suspend fun recoverWithKey(key: String): Boolean =
        operation(false, "Could not recover with that key. Check the key and your connection, then try again.") {
            val c = requireSessionConnection()
            if (state.value.recovery != MessengerRecovery.KeyRequired) fail("This session is not waiting for a recovery key.")
            val value = key.trim()
            if (value.length !in 16..192) {
                fail("Could not recover with that key. Check the key and your connection, then try again.")
            }
            c.client.encryption().use { encryption ->
                // Each new installation proves possession of the account recovery key. The SDK
                // must cross-sign this device and verify its usable backup before messages open.
                val recovered = withTimeoutOrNull(RECOVERY_TIMEOUT_MS) {
                    encryption.recover(value)
                    true
                }
                if (recovered != true) fail("Recovery timed out. Try again when you are connected.")
                completeRecovery(c, encryption, recoveredWithKey = true)
            }
            true
        }

    suspend fun checkRecovery(): Unit = operation(Unit, "Could not check recovery. Connect and try again.") {
        val saved = sessionStore.read() ?: fail("Sign in to the messaging service first.")
        try {
            disconnect()
            connect(saved)
        } finally {
            saved.storeKey.fill(0)
        }
    }

    private fun requireRecoverySetup(c: Connection) {
        c.client.encryption().use { encryption ->
            if (encryption.recoveryState() != RecoveryState.DISABLED ||
                encryption.verificationState() != VerificationState.VERIFIED
            ) {
                fail("Recovery settings changed. If you already saved a recovery key, use it to recover this session.")
            }
        }
    }

    private suspend fun completeRecovery(c: Connection, encryption: Encryption, recoveredWithKey: Boolean = false) {
        val ready = withTimeoutOrNull(E2EE_SETUP_TIMEOUT_MS) {
            while (!encryption.recoveryIsUsable()) delay(250)
            true
        }
        if (ready != true) fail("Your recovery key was accepted, but this phone is still waiting for encryption and backup. Keep your key and try again.")
        sessionStore.updateRecoveryConfirmation(c.storeId, true, recoveredWithKey)
        c.recoveryConfirmed = true
        if (recoveredWithKey) mutableState.update { it.copy(recoveredWithKey = true) }
        c.pendingRecoveryKey?.close()
        c.pendingRecoveryKey = null
        refreshStoredRooms(c)
    }

    private fun Encryption.recoveryIsUsable(): Boolean =
        recoveryState() == RecoveryState.ENABLED && verificationState() == VerificationState.VERIFIED &&
            (backupState() == BackupState.ENABLED || backupState() == BackupState.DOWNLOADING)

    suspend fun refreshRooms(): Unit = operation(Unit, "Could not refresh conversations.") {
        refresh(requireConnection())
    }

    // Linearise the setting with scheduled sends, private group fan-out and
    // user actions. Always re-evaluate the rooms, even after a failed commit.
    internal suspend fun setVerifiedOnly(owner: String, value: Boolean): Boolean =
        operation(false, "Could not refresh verified contacts. Check this setting again.") {
            val c = safetySession(owner)
            check(state.value.canReviewContacts(owner))
            val saved = chatPrivacy.setVerifiedOnly(value)
            refresh(c)
            saved && chatPrivacy.verifiedOnly == value
        }

    suspend fun createDirectMessage(userId: String): String? =
        operation(null, "Could not create the encrypted invitation.") {
            val c = requireConnection()
            val peer = matrixUserId(userId)?.takeIf { isOtherLocalUser(c, it) }
                ?: fail("Enter another account ID on this messaging service.")
            createOrFindDirect(c, peer)
        }

    private suspend fun createOrFindDirect(c: Connection, peer: String): String {
        if (peer in c.safety.policy.blocked) fail("Unblock this contact in your profile before sending an invitation.")
        // A replacement encrypted conversation can coexist with a legacy SDK entry.
        val current = state.value.rooms.singleOrNull {
            !it.isGroup && it.encrypted && it.peerId == peer && it.membership == MessengerMembership.Joined
        }
        if (current != null) {
            requireRoom(c,current.id).use { prior ->
                if (roomSnapshot(c,prior)?.peerId == peer) return current.id
            }
        }
        c.client.getDmRoom(peer)?.use { prior ->
            if (roomSnapshot(c, prior)?.let { !it.isGroup && it.encrypted && it.peerId == peer } == true) {
                refresh(c)
                return prior.id()
            }
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val id = createPrivateRoom(c, null, listOf(peer))
        refresh(c)
        return id
    }

    private suspend fun <T> directoryRequest(account: String,
        action: suspend (Connection, MessengerContactDirectory) -> T): DirectoryResult<T> =
        withContext(Dispatchers.IO) {
            gate.withLock {
                fun ready(): Boolean = !closed && erasure.permitsSessionAccess() && state.value.userId == account &&
                    state.value.recovery == MessengerRecovery.Ready && state.value.connection == MessengerConnection.Synced
                if (!ready()) return@withLock DirectoryResult.Failed(DirectoryProblem.Offline)
                try {
                    val c = safetySession(account)
                    val directory = MessengerContactDirectory(c.client.session(), auth)
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val result = action(c, directory)
                    if (connection === c && ready()) DirectoryResult.Ready(result)
                    else DirectoryResult.Failed(DirectoryProblem.Changed)
                } catch (e: CancellationException) { throw e }
                catch (e: DirectoryFailure) { DirectoryResult.Failed(e.reason) }
                catch (_: Exception) { DirectoryResult.Failed(DirectoryProblem.Unconfirmed) }
            }
        }

    internal suspend fun contactSettings(account: String, change: ContactChange? = null) =
        directoryRequest(account) { _, directory -> directory.settings(change) }

    internal suspend fun lookUpContact(account: String, query: ContactLookup) = directoryRequest(account) { c, directory ->
        val peer = directory.resolve(query, checkSupport = true)
        if (!isOtherLocalUser(c, peer)) throw DirectoryFailure(DirectoryProblem.Invalid)
        if (peer in c.safety.policy.blocked) throw DirectoryFailure(DirectoryProblem.Blocked)
        val existing = state.value.rooms.firstOrNull { !it.isGroup && it.encrypted && it.peerId == peer }
        ReviewedContact(account, c.client.session().deviceId, query, peer, existing?.id)
    }

    // Resolve again under the session gate. Never join a room, grant trust, or turn an
    // "open existing" confirmation into permission to send a new invitation.
    internal suspend fun confirmContact(expected: ReviewedContact) =
        directoryRequest(expected.owner) { c, directory ->
            if (c.client.session().deviceId != expected.device || !isOtherLocalUser(c, expected.peer))
                throw DirectoryFailure(DirectoryProblem.Changed)
            if (expected.peer in c.safety.policy.blocked) throw DirectoryFailure(DirectoryProblem.Blocked)
            val peer = directory.resolve(expected.query, checkSupport = false)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (peer != expected.peer || connection !== c || closed || !erasure.permitsSessionAccess() ||
                state.value.connection != MessengerConnection.Synced) throw DirectoryFailure(DirectoryProblem.Changed)
            val existing = expected.existingRoom
            if (existing != null) {
                val room = requireRoom(c, existing).use { roomSnapshot(c, it) }
                if (room == null || room.isGroup || !room.encrypted || room.peerId != peer)
                    throw DirectoryFailure(DirectoryProblem.Changed)
                existing
            } else createOrFindDirect(c, peer)
        }

    internal suspend fun readStickers(account: String): StickerBook? =
        operation(null, "Could not unlock stickers on this phone.") {
            val c = requireConnection()
            check(c.client.userId() == account)
            sessionStore.loadStickers(c.storeId)
        }

    internal suspend fun saveStickers(account: String, before: StickerBook, after: StickerBook): Boolean =
        operation(false, "Could not save stickers on this phone. Reopen Stickers and try again.") {
            val c = requireConnection()
            check(c.client.userId() == account && sessionStore.loadStickers(c.storeId) == before)
            sessionStore.saveStickers(c.storeId, after)
            true
        }

    internal suspend fun lifeOptions(owner: String, store: String, update: LifeOptions? = null): LifeOptions? =
        operation(null, "Could not open your Life settings.") {
            val c = requireConnection()
            check(c.client.userId() == owner && c.storeId == store && historyStoreId(owner) == store &&
                erasure.permitsSessionAccess())
            if (update != null) sessionStore.saveLife(store, update)
            sessionStore.lifeModules(store)
        }

    internal suspend fun loadMyDay(owner: String, store: String): DayBook? =
        operation(null, "Could not open My Day on this phone.") {
            val c = requireConnection()
            check(c.client.userId() == owner && c.storeId == store && historyStoreId(owner) == store)
            sessionStore.loadDay(store)
        }

    internal suspend fun changeMyDay(owner: String, store: String, before: DayItem?, after: DayItem?): DayBook? =
        operation(null, "Could not update My Day. Check this phone’s notification settings and reopen the item.") {
            val c = requireConnection()
            check(c.client.userId() == owner && c.storeId == store && historyStoreId(owner) == store)
            val book = sessionStore.loadDay(store)
            val next = book.updating(before, after)
            val newJob = after?.alarm?.takeIf { it != before?.alarm }
            if (after?.alarm != null && newJob == null) check(before?.time == after.time)
            if (newJob != null) {
                check(primarySession)
                queueDayAlarm(appContext, checkNotNull(after))
            }
            try {
                check(historyStoreId(owner) == store && erasure.permitsSessionAccess())
                sessionStore.saveDay(store, next)
            } catch (e: Exception) {
                if (newJob != null) retireDayAlarm(appContext, newJob)
                throw e
            }
            before?.alarm?.takeIf { it != after?.alarm }?.let { retireDayAlarm(appContext, it) }
            next
        }

    internal suspend fun deliverDayAlarm(id: java.util.UUID): Boolean = withContext(Dispatchers.IO) {
        gate.withLock {
            if (closed || !primarySession || !erasure.permitsSessionAccess()) return@withLock true
            val saved = sessionStore.read() ?: return@withLock true
            try {
                if (!saved.recoveryConfirmed) return@withLock true
                val item = sessionStore.loadDay(saved.storeId).entries.singleOrNull { it.alarm == id.toString() }
                    ?: return@withLock true
                val now = System.currentTimeMillis()
                if (item.time > now) return@withLock false
                if (item.shouldNotify(id, now) && erasure.permitsSessionAccess()) {
                    if (showDayNotification(appContext, id)) {
                        val next = item.nextOccurrence(now)
                        if (next != null && erasure.permitsSessionAccess()) {
                            val changes = sessionStore.loadDay(saved.storeId).updating(item, next)
                            queueDayAlarm(appContext, next)
                            try { sessionStore.saveDay(saved.storeId, changes) }
                            catch (e: Exception) {
                                retireDayAlarm(appContext, requireNotNull(next.alarm))
                                throw e
                            }
                        }
                    }
                }
                true
            } finally { saved.storeKey.fill(0) }
        }
    }

    internal suspend fun readPersonalInbox(account: String): PersonalInbox? =
        operation(null, "Could not unlock local folders and profile.") {
            val c = requireConnection()
            check(c.client.userId() == account)
            sessionStore.loadInbox(c.storeId)
        }

    internal suspend fun savePersonalInbox(account: String, settings: PersonalInbox): Boolean =
        operation(false, "Could not save your folders and profile on this phone.") {
            val c = requireConnection()
            check(c.client.userId() == account)
            sessionStore.saveInbox(c.storeId, settings)
            true
        }

    internal suspend fun personalNotesRoom(): String? = operation(null, "Could not open your encrypted notes.") {
        ensurePersonalNotes(requireConnection())
    }

    private suspend fun ensurePersonalNotes(c: Connection): String {
        refresh(c)
        state.value.rooms.firstOrNull { it.selfNotes }?.id?.let {
            c.pendingNotesId = null
            return it
        }
        if (state.value.connection != MessengerConnection.Synced) fail("Connect to set up Note to Self.")
        // createRoom can finish before sliding sync has the creation and membership
        // events. Keep one pending ID per session, including across a second tap.
        // The repository gate is held here, so read the SDK instead of waiting for
        // a state collector which itself needs the gate. Never trust the ID alone.
        val id = c.pendingNotesId ?: createPrivateRoom(c, SELF_ROOM_TITLE, emptyList())
            .also { c.pendingNotesId = it }
        val ready = withTimeoutOrNull(10_000L) {
            var waitMillis = 100L
            while (true) {
                if (closed || connection !== c || !erasure.permitsSessionAccess() ||
                    state.value.recovery != MessengerRecovery.Ready) return@withTimeoutOrNull false
                val safe = try {
                    c.client.getRoom(id)?.use { roomSnapshot(c, it)?.selfNotes } == true
                } catch (_: ClientException) { false }
                if (safe) {
                    refresh(c)
                    if (state.value.rooms.any { it.id == id && it.selfNotes }) break
                }
                delay(waitMillis)
                waitMillis = minOf(waitMillis * 2, 1_000L)
            }
            true
        }
        if (ready != true) fail("Notes are syncing. Refresh Messages before trying again.")
        c.pendingNotesId = null
        return id
    }

    internal suspend fun inboxSync(owner: String): Boolean? =
        operation<Boolean?>(null, "Could not read inbox privacy.") {
            val c = requireConnection()
            check(c.client.userId() == owner)
            checkNotNull(c.inboxMarks).sync
        }

    internal suspend fun setInboxSync(owner: String, expected: Boolean, enabled: Boolean): Boolean =
        operation(false, "Could not confirm inbox privacy. Reconnect before changing inbox settings.") {
            val c = requireConnection()
            val previous = checkNotNull(c.inboxMarks)
            check(c.client.userId() == owner && previous.sync == expected)
            // Never upload existing overrides when the switch changes.
            val next = previous.syncFuture(enabled)
            storeInboxMarks(c, next)
            true
        }

    private fun storeInboxMarks(c: Connection, next: InboxMarks) {
        // A failed write or authenticated readback must not leave a stale
        // opt-in active in memory after someone asks to stop syncing.
        try {
            sessionStore.saveInboxMarks(c.storeId, next)
            c.inboxMarks = next
        } catch (failure: Exception) {
            c.inboxMarks = null
            throw failure
        }
    }

    internal suspend fun updateSelectedChats(owner: String, batch: InboxBatch): Int? =
        operation<Int?>(null, "Could not confirm the changes. Refresh your chats.") {
            val c = requireConnection()
            val initial = state.value
            check(c.client.userId() == owner && initial.canManageChats(owner) && batch.availableIn(initial.rooms))
            when (batch.action) {
                InboxAction.Archive, InboxAction.Restore ->
                    writeInboxMarks(c, batch.ids, archive = batch.action == InboxAction.Archive, batch = batch)
                InboxAction.Read, InboxAction.Unread ->
                    writeInboxMarks(c, batch.ids, unread = batch.action == InboxAction.Unread, batch = batch)
            }
        }

    internal suspend fun changeInboxStatus(roomId: String, archived: Boolean? = null, unread: Boolean? = null): Boolean =
        operation(false, "Could not update this conversation.") {
            writeInboxMarks(requireConnection(), setOf(roomId), archive = archived, unread = unread) == 0
        }

    // This is the SDK's local latest-event cache. Never fetch a timeline or
    // send an acknowledgement to obtain a local unread baseline.
    private suspend fun latestInboxStamp(room: Room): Long? {
        val latest = try { room.latestEvent() } catch (_: ClientException) { return null }
        return try {
            when {
                latest !is LatestEventValue.Remote -> null
                latest.isOwn -> 0L
                else -> latest.timestamp.toLong().takeIf { it > 0L }
            }
        } finally { latest.destroy() }
    }

    // Called under the repository gate. Missing or unreadable settings must
    // never fall back to sending inbox changes to the service.
    private suspend fun writeInboxMarks(c: Connection, ids: Set<String>, pin: Boolean? = null,
        archive: Boolean? = null, unread: Boolean? = null, batch: InboxBatch? = null): Int {
        val labels = checkNotNull(c.inboxMarks)
        val owner = c.client.userId()
        val changes = linkedMapOf<String, InboxMark>()
        var failed = 0
        for (id in ids) {
            val current = state.value
            check(connection === c && current.userId == owner && erasure.permitsSessionAccess())
            if (batch != null) check(current.canManageChats(owner))
            try {
                val shown = current.rooms.single { it.id == id && it.membership == MessengerMembership.Joined }
                requireRoom(c, id).use { room ->
                    if (labels.sync) {
                        val fresh = checkNotNull(roomSnapshot(c, room))
                        check(fresh.id == id && fresh.membership == MessengerMembership.Joined)
                        if (batch != null && !batch.action.needed(fresh)) return@use
                        if (pin != null) room.setIsFavourite(pin, null)
                        if (archive != null) room.setIsLowPriority(archive, null)
                        if (unread != null) {
                            if (!unread) room.markAsRead(ReceiptType.READ_PRIVATE)
                            room.setUnreadFlag(unread)
                        }
                        changes[id] = labels[id].edit(true, pin, archive, unread)
                    } else {
                        if (batch != null && !batch.action.needed(shown)) return@use
                        val info = room.roomInfo()
                        try {
                            check(info.membership == Membership.JOINED)
                            val count = if (unread == false) info.numUnreadMessages.toULong() else 0uL
                            val time = if (count > 0uL) checkNotNull(latestInboxStamp(room)) else 0L
                            changes[id] = labels[id].edit(false, pin, archive, unread, count, time)
                        } finally { info.destroy() }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (batch == null) throw error
                failed++
            }
        }
        check(connection === c && erasure.permitsSessionAccess())
        if (changes.any { (id, mark) -> labels[id] != mark }) {
            val next = labels.apply(changes)
            storeInboxMarks(c, next)
        }
        if (labels.sync) refresh(c)
        else mutableState.update { current ->
            if (current.userId != owner) current
            else current.copy(rooms = current.rooms.map {
                if (it.id !in changes || it.membership != MessengerMembership.Joined) it else
                    it.copy(pinned = pin ?: it.pinned, archived = archive ?: it.archived, unread = unread ?: it.unread)
            }.sortedWith(compareByDescending<MessengerRoom> { it.pinned }.thenBy { it.title.lowercase() }.thenBy { it.id }))
        }
        return failed
    }

    // Group IDs, names, author labels, membership and revisions exist only in a
    // local encrypted record and in the authenticated inner direct payload.
    private val rosterView = MutableStateFlow<List<PrivateRoster>>(emptyList())
    internal val rosterGroups = rosterView.asStateFlow()
    private val rosterQueue = MutableStateFlow(0)
    internal val pendingPrivateCopies = rosterQueue.asStateFlow()

    internal fun currentPrivateRoster(id: String): PrivateRoster? {
        val c = connection ?: return null
        if (!automaticActive(c) || state.value.userId != c.client.userId()) return null
        return rosterView.value.singleOrNull { it.id == id && !it.paused && it.members.none(c.safety.policy.blocked::contains) }
    }

    // All mutations, including send authorization, run under the repository gate.
    private fun privateBook(c: Connection): PrivateRosterBook {
        check(connection === c && c.recoveryConfirmed && c.blocksReady && !c.authRejected &&
            !closed && erasure.permitsSessionAccess() && state.value.recovery == MessengerRecovery.Ready)
        return (c.privateBook ?: PrivateRosterBook.open(
            sessionStore.protectedStore(c.storeId, PRIVATE_ROSTER_STORE), c.client.userId()
        ).also { c.privateBook = it }).also { it.applyBlocks(c.safety.policy.blocked) }
    }

    // Check fresh inbound evidence even outside the chat, including during
    // an active call. No network lookup or shared list of contacts is needed.
    private suspend fun updatePrivate(c: Connection, book: PrivateRosterBook): List<PrivateRoster> {
        book.applyBlocks(c.safety.policy.blocked)
        val groups = book.groups()
        val owner = c.client.userId()
        var changed = false
        for (group in groups) {
            if (group.keyConflict || !group.direct || group.paused ||
                group.messages.none { it.keyView?.revision == group.revision && it.sender != owner }) continue
            // A temporarily unavailable local identity must not suppress a
            // membership update or a disagreement between other writers.
            val view = try { currentRosterKeys(c,group) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            if (observeRosterKeys(c,book,group,view).different) changed = true
        }
        return publishPrivate(c,book,if (changed) book.groups() else groups)
    }

    private fun publishPrivate(c: Connection, book: PrivateRosterBook,
        source: List<PrivateRoster> = book.groups()): List<PrivateRoster> {
        val blocked = c.safety.policy.blocked
        val groups = source.filter { it.creator !in blocked && (it.paused || it.members.none(blocked::contains)) }
        val left = book.pendingCount()
        if (connection !== c || closed || !erasure.permitsSessionAccess()) return emptyList()
        rosterView.value = groups
        rosterQueue.value = left
        if (left > 0 && automaticActive(c)) drainPrivate(c)
        return groups
    }

    internal suspend fun privateGroups(): List<PrivateRoster> = withContext(Dispatchers.IO) {
        gate.withLock {
            val c = connection ?: return@withLock emptyList()
            try { updatePrivate(c,privateBook(c)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (BuildConfig.DEBUG) recordSetupFailure(e)
                rosterView.value = emptyList()
                emptyList()
            }
        }
    }

    private fun privateDirect(c: Connection, peer: String): MessengerRoom? =
        state.value.rooms.singleOrNull { it.matchesVerifiedDirect(it.id,peer) && it.canPost &&
            it.contactKeyRevision != null && it.peerId !in c.safety.policy.blocked }

    // A v3 member may send to other members even while the creator's
    // phone is off. The creator's authenticated channel must have caught
    // up on membership changes in this connection generation first.
    private fun privateAuthorityReady(c: Connection, peer: String?): Boolean {
        if (peer == null) return true
        val direct = privateDirect(c,peer) ?: return false
        val channel = c.automatic[direct.id]
        if (channel != null && channel.checked?.sameVerifiedContact(direct) == true &&
            channel.ready(setOf(peer)) && channel.privateComplete === channel.privateEpoch) return true
        scheduleAutomatic(c,direct)
        return false
    }

    private fun drainPrivate(c: Connection) {
        if (maximumRestricted(c.client.userId())) return
        if (!c.privateSending.compareAndSet(false,true)) return
        scope.launch {
            var retry = 2_000L
            try {
                while (automaticActive(c)) {
                    if (maximumRestricted(c.client.userId())) break
                    val snapshot = gate.withLock { privateBook(c).nextOutgoing() }
                    if (snapshot.isEmpty()) break
                    val paused = mutableSetOf<String>()
                    var progress = false
                    for (copy in snapshot) {
                        if (!automaticActive(c)) return@launch
                        if (copy.peer in paused) continue
                        try {
                            gate.withLock {
                                val book = privateBook(c)
                                if (!book.current(copy)) return@withLock
                                copy.directGroup?.let { id ->
                                    val group = checkNotNull(currentPrivateRoster(id))
                                    requireConsistentRoster(c,book,group)
                                }
                                if (!privateAuthorityReady(c,copy.authority)) {
                                    paused.add(copy.peer)
                                    return@withLock
                                }
                                val direct = checkNotNull(privateDirect(c,copy.peer))
                                checkCanSendTo(c,direct,true)
                                requireRoom(c,direct.id).use { room ->
                                    val channel = c.automatic[direct.id]
                                    if (channel == null || !channel.ready(setOf(copy.peer)) ||
                                        channel.privateComplete !== channel.privateEpoch ||
                                        c.privateIncoming.isNotEmpty()) {
                                        scheduleAutomatic(c,direct)
                                        paused.add(copy.peer)
                                        return@withLock
                                    }
                                    room.sendProtected(c,copy.content.toString(),
                                        RequestConfigOverride(retryLimit = 0uL, timeout = null), sealedReference = copy.id) { actual ->
                                        check(automaticActive(c) && channel === c.automatic[direct.id] &&
                                            channel.privateComplete === channel.privateEpoch && c.privateIncoming.isEmpty() &&
                                            privateAuthorityReady(c,copy.authority) && book.current(copy) &&
                                            direct.sameVerifiedContact(actual) &&
                                            actual.matchesVerifiedDirect(direct.id,copy.peer) &&
                                            copy.peer !in c.safety.policy.blocked)
                                    }
                                    book.delivered(copy)
                                    progress = true
                                }
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            paused.add(copy.peer)
                            if (BuildConfig.DEBUG) recordSetupFailure(e)
                            val rate = (e as? ClientException.MatrixApi)?.kind as? ErrorKind.LimitExceeded
                            if (rate != null) {
                                retry = maxOf(retry,(rate.retryAfterMs ?: 5000uL).coerceAtMost(300000uL).toLong())
                                break
                            }
                        }
                    }
                    gate.withLock { updatePrivate(c,privateBook(c)) }
                    if (rosterQueue.value == 0) break
                    if (paused.isNotEmpty()) {
                        delay(retry)
                        retry = if (progress) 2_000L else minOf(60_000L,retry * 2)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (BuildConfig.DEBUG) recordSetupFailure(e) }
            finally {
                c.privateSending.set(false)
                if (automaticActive(c) && rosterQueue.value > 0 && !maximumRestricted(c.client.userId())) {
                    delay(5_000L)
                    if (automaticActive(c) && rosterQueue.value > 0) drainPrivate(c)
                }
            }
        }
    }

    // Called only after the direct Signal session has authenticated the inner
    // bytes and Matrix has authenticated the sender, device and room.
    private fun queuePrivate(c: Connection, source: MessengerRoom, sender: String, eventId: String,
        at: Long, content: JSONObject) {
        if (source.isGroup || source.selfNotes || source.peerId != sender || sender == c.client.userId() ||
            !c.privateIncoming.add(eventId)) return
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                gate.withLock {
                    if (!automaticActive(c) || !c.safety.policy.allows(source.id,sender,eventId,at)) return@withLock
                    val current = privateDirect(c,sender) ?: return@withLock
                    if (source.id != current.id || !source.sameVerifiedContact(current)) return@withLock
                    val book = privateBook(c)
                    if (book.receive(sender,content,System.currentTimeMillis())) {
                        updatePrivate(c,book)
                        mutableInboxChanges.tryEmit(source.id)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: PrivateRosterCapacity) {
                // Re-read authenticated receipts after the queue has room.
                gate.withLock {
                    if (automaticActive(c) && privateDirect(c,sender)?.id == source.id) {
                        c.automatic[source.id]?.resumeSnapshots()
                        scheduleAutomatic(c,source)
                    }
                }
            }
            catch (e: Exception) { if (BuildConfig.DEBUG) recordSetupFailure(e) }
            finally { c.privateIncoming.remove(eventId) }
        }
    }

    // Keep slow pagination off the repository gate. The direct binding,
    // safety policy and reconnect generation are checked again before use.
    private fun recoverPrivate(c: Connection, info: MessengerRoom, channel: AutomaticChannels) {
        val sender = info.peerId ?: return
        if (info.isGroup || info.selfNotes || !channel.privateReading.compareAndSet(false,true)) return
        val epoch = channel.privateEpoch
        fun current() = automaticActive(c) && channel === c.automatic[info.id] &&
            epoch === channel.privateEpoch && privateDirect(c,sender)?.let { it.id == info.id && info.sameVerifiedContact(it) } == true
        scope.launch {
            try {
                check(withTimeoutOrNull(30_000L) { c.historyRoomsReady.first { it } } == true)
                val packets = c.privateReaders.withPermit {
                    check(current() && c.historyRoomsReady.value)
                    requireRoom(c,info.id).use { room -> recentPrivatePackets(c,room,sender,channel) }
                }
                var retryContent = false
                gate.withLock {
                    if (!current() || !c.historyRoomsReady.value) return@withLock
                    val book = privateBook(c)
                    val now = System.currentTimeMillis()
                    // The authenticated cache may have reached disk just
                    // before the previous process could update the ledger.
                    val cached = channel.change { it.getValue(sender).pendingRosterEvents(now) }
                    val fresh = channel.change { sessions ->
                        val session = sessions.getValue(sender)
                        val allowed = packets.filter { c.safety.policy.allows(info.id,sender,it.id,it.time) }
                        allowed.sortedBy { it.time }.mapNotNull { event ->
                            // Capture each authenticated frame before later
                            // large messages can evict it from the cache.
                            session.ingest(listOf(event),now)
                            val content = session.clear(event,now) ?: return@mapNotNull null
                            if (content.has(PRIVATE_ROSTER_FIELD)) PendingRosterEvent(event.id,event.time,content)
                            else null
                        }
                    }
                    var changed = false
                    for (entry in (cached + fresh).distinctBy { it.id }.sortedBy { it.at }) {
                        if (!c.safety.policy.allows(info.id,sender,entry.id,entry.at)) continue
                        try {
                            if (book.receive(sender,entry.content,now)) changed = true
                        } catch (full: PrivateRosterCapacity) {
                            // Only defer posts. Never bypass a safety change,
                            // a roster revision or an encrypted store error.
                            val type = entry.content.optJSONObject(PRIVATE_ROSTER_FIELD)?.optString("kind")
                            if (type != "post" && type != "relay" && type != "direct") throw full
                            retryContent = true
                        }
                    }
                    if (!current() || !c.historyRoomsReady.value) return@withLock
                    channel.privateComplete = epoch
                    updatePrivate(c,book)
                    if (changed) mutableInboxChanges.tryEmit(info.id)
                }
                if (retryContent) {
                    // Allow outgoing copies to free space before retrying.
                    delay(30_000L)
                    gate.withLock { if (current()) channel.resumeSnapshots() }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (BuildConfig.DEBUG) recordSetupFailure(failure) }
            finally {
                channel.privateReading.set(false)
                if (channel === c.automatic[info.id] && channel.privateComplete !== channel.privateEpoch) {
                    if (epoch === channel.privateEpoch) delay(10_000L)
                    if (channel === c.automatic[info.id] && channel.privateComplete !== channel.privateEpoch) {
                        channel.nextCheck = 0L
                        scheduleAutomatic(c,info)
                    }
                }
            }
        }
    }

    private suspend fun recentPrivatePackets(c: Connection, room: Room, sender: String,
        channel: AutomaticChannels): List<AutomaticEvent> {
        val entries = linkedMapOf<String,AutomaticEvent>()
        val ids = mutableSetOf<String>()
        val updates = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        room.timeline().use { timeline ->
            val observer = timeline.addListener(object : TimelineListener {
                override fun onUpdate(diff: List<TimelineDiff>) {
                    try {
                        synchronized(entries) {
                            for (change in diff) {
                                val items = when (change) {
                                    is TimelineDiff.Reset -> {
                                        ids.clear()
                                        entries.clear()
                                        change.values.takeLast(512)
                                    }
                                    is TimelineDiff.Append -> change.values.takeLast(512)
                                    is TimelineDiff.PushBack -> listOf(change.value)
                                    is TimelineDiff.PushFront -> listOf(change.value)
                                    is TimelineDiff.Insert -> listOf(change.value)
                                    is TimelineDiff.Set -> listOf(change.value)
                                    else -> emptyList()
                                }
                                for (item in items) {
                                    val event = item.asEvent() ?: continue
                                    try {
                                        if (!event.isRemote) continue
                                        val id = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId ?: continue
                                        if (ids.size >= 512 && id !in ids) continue
                                        ids.add(id)
                                        if (event.isOwn || event.sender != sender || !automaticTimelineOrigin(c,event)) continue
                                        val outer = originalContent(event) ?: continue
                                        val packet = automaticTarget(outer,channel.owner,sender) ?: continue
                                        if (packet.kind == "data" && packet.sender == sender && packet.recipient == channel.owner)
                                            entries[id] = AutomaticEvent(packet,id,event.timestamp.toLong(),Long.MAX_VALUE,false)
                                    } catch (_: Exception) { /* Do not apply unverified data. */ }
                                    finally { event.destroy() }
                                }
                            }
                            if (ids.isNotEmpty()) updates.trySend(Unit)
                        }
                    } finally { diff.forEach(TimelineDiff::destroy) }
                }
            })
            try {
                // A ready direct session has setup frames. An empty initial
                // SDK callback alone is never evidence of a finished scan.
                check(withTimeoutOrNull(5_000L) { updates.receive(); true } == true)
                for (page in 0 until 6) {
                    if (synchronized(entries) { ids.size >= 512 }) break
                    while (updates.tryReceive().isSuccess) { }
                    val end = withTimeoutOrNull(12_000L) { timeline.paginateBackwards(100u) }
                    check(end != null)
                    // A page may contain only filtered state. Wait for the
                    // matching diff before requesting another bounded page.
                    withTimeoutOrNull(if (end) 300L else 1_500L) { updates.receive() }
                    if (end) break
                }
            } finally {
                observer.cancel()
                observer.close()
                updates.close()
            }
        }
        return synchronized(entries) { entries.values.sortedBy { it.time }.takeLast(512) }
    }

    // Private conferences never request a Matrix group or transmit the chat
    // roster to discovery, admission or key lookup. Only active callers' devices
    // are checked against the signed directory on the existing service.
    internal suspend fun privateConferenceService(owner: String): ConferenceService? = withContext(Dispatchers.IO) {
        if (maximumRestricted(owner)) return@withContext null
        val c = gate.withLock {
            connection?.takeIf { automaticActive(it) && it.client.userId() == owner }
        } ?: return@withContext null
        val service = discoverConference(c,auth.checkedBaseUrl(c.client.session().homeserverUrl))
        service?.takeIf { automaticActive(c) && it.permitsPrivateCalls() }
    }

    internal suspend fun openPrivateConference(owner: String, id: String, invite: PrivateCallInvite,
        service: ConferenceService, video: Boolean): MessengerConferenceSession = withContext(Dispatchers.IO) {
        require(service.permitsPrivateCalls() && service == privateConferenceService(owner))
        gate.withLock {
            val c = safetySession(owner)
            requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            val group = checkNotNull(currentPrivateRoster(id))
            requireConsistentRoster(c,privateBook(c),group)
            check(invite.fits(group,owner))
            val host = if (owner != group.creator) group.creator else
                group.members.first { it != owner && privateDirect(c,it) != null }
            val anchor = checkNotNull(privateDirect(c,host))
            checkCanSendTo(c,anchor,true)
            val room = requireRoom(c,anchor.id)
            try {
                val activeMessage = group.messages.single { it.confirmed &&
                    PrivateCallInvite.parse(it.content)?.proofId == invite.proofId }
                fun current(): Boolean {
                    if (maximumRestricted(owner)) return false
                    if (!automaticActive(c) || !invite.current() || state.value.userId != owner) return false
                    val latest = currentPrivateRoster(id) ?: return false
                    if (latest.keyConflict || latest.revision != group.revision || latest.creator != group.creator ||
                        latest.status != PrivateRosterStatus.Joined || latest.members != group.members ||
                        latest.readOnly != group.readOnly) return false
                    if (latest.messages.none { it.confirmed && it.id == activeMessage.id &&
                            it.sender == activeMessage.sender && it.expires > System.currentTimeMillis() }) return false
                    val contact = privateDirect(c,host) ?: return false
                    return anchor.sameVerifiedContact(contact)
                }
                check(current() && room.latestEncryptionState() == EncryptionState.ENCRYPTED)
                val local = ConferenceDevice(owner,c.client.deviceId())
                val http = MessengerCallHttp(appContext,owner,sessionNamespace,group = true)
                val protection = PrivateConferenceKeys(local,invite,group.members,directory = { seats ->
                    gate.withLock {
                        check(current() && seats.size in 1 until CONFERENCE_LIMIT && seats.all {
                            it.user in group.members && it.user != owner && isOtherLocalUser(c,it.user)
                        })
                        requireConsistentRoster(c,privateBook(c),checkNotNull(currentPrivateRoster(id)))
                        val codes = seats.associate { peer ->
                            val code = checkNotNull(sdkContactCode(c,peer.user,true))
                            checkNotNull(verifiedMemberRevision(c,peer.user))
                            peer.user to code
                        }
                        val pairs = MessengerSafetyHttp(auth,c.client.session()).protectedPairs(invite.proofId,codes)
                        check(current())
                        for (seat in seats) {
                            val pair = pairs.getValue(seat.user)
                            check(pair.other == seat.device && pair.mine == local.device &&
                                sdkContactCode(c,seat.user,false)?.qr == codes.getValue(seat.user).qr)
                            checkNotNull(verifiedMemberRevision(c,seat.user))
                            try {
                                sessionStore.protectedStore(c.storeId,automaticTrustRoom(seat.user)).pinAutomaticTrust(pair)
                            } catch (failure: Exception) {
                                flagContact(c,seat.user,ContactComparison.Changed)
                                throw failure
                            }
                        }
                        check(current())
                        pairs
                    }
                }, current = ::current)
                MessengerConferenceSession.open(c.client,room,service,video,false,
                    lease = { withContext(Dispatchers.IO) {
                        check(current())
                        val response = http.conferenceDevices(invite.slot)
                        val rows = response.getJSONArray("devices")
                        check(rows.length() <= CONFERENCE_LIMIT && (0 until rows.length()).all {
                            rows.getJSONArray(it).getString(0) in group.members
                        } && current())
                        response
                    } },
                    protection = protection, privateRoute = PrivateCallRoute(invite) {
                        check(current())
                        http.privateConferenceTicket(invite,service)
                    }, current = ::current)
            } catch (failure: Throwable) {
                room.close()
                throw failure
            }
        }
    }

    internal suspend fun createPrivateGroup(name: String, contacts: List<GroupInviteContact>): String? =
        operation(null,"Could not create this group. Recheck the selected direct chats.") {
            val c = requireConnection()
            val owner = c.client.userId()
            requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            val title = normalizedGroupName(name)?.takeIf(::validPrivateGroupName) ?: fail("Check the group name.")
            val peers = contacts.map { it.id }
            require(validGroupInvitees(owner,peers) && automaticActive(c))
            for (contact in contacts) {
                requireVerifiedContact(c,contact.id,contact)
                check(contact.matches(owner,checkNotNull(privateDirect(c,contact.id))))
            }
            val book = privateBook(c)
            book.create(title,peers,direct = true).also { updatePrivate(c,book) }
        }

    private suspend fun changePrivate(id: String, action: suspend (Connection,PrivateRosterBook,PrivateRoster) -> Unit) =
        operation(false,"The group changed or is unavailable. Check its members and try again.") {
            val c = requireConnection()
            val book = privateBook(c)
            val group = checkNotNull(book.groups().singleOrNull { it.id == id })
            check(automaticActive(c))
            action(c,book,group)
            updatePrivate(c,book)
            true
        }

    internal suspend fun acceptPrivateGroup(id: String) = changePrivate(id) { c,b,g ->
        requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
        check(privateDirect(c,g.creator) != null)
        b.accept(id)
    }
    internal suspend fun leavePrivateGroup(id: String) = changePrivate(id) { _,b,_ -> b.leave(id) }
    internal suspend fun removePrivateMember(id: String, peer: String, revision: Long? = null) =
        changePrivate(id) { _,b,g -> check(revision == null || g.revision == revision); b.remove(id,peer) }
    internal suspend fun privateReadOnly(id: String, peer: String, value: Boolean, revision: Long? = null) =
        changePrivate(id) { _,b,g ->
            check(!g.paused && (revision == null || g.revision == revision))
            b.readOnly(id,peer,value)
        }
    internal suspend fun privateAdmin(id: String, peer: String, value: Boolean, revision: Long) =
        changePrivate(id) { _,b,g ->
            check(g.revision == revision && !g.paused)
            b.admin(id,peer,value)
        }
    internal suspend fun retryPrivateRoster(id: String, revision: Long) =
        changePrivate(id) { _,b,g ->
            check(g.revision == revision && !g.paused)
            b.retryRoster(id)
        }
    internal suspend fun invitePrivateMember(id: String, contact: GroupInviteContact, revision: Long? = null) =
        changePrivate(id) { c,b,g ->
            requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            check(!g.paused && (revision == null || g.revision == revision))
            requireVerifiedContact(c,contact.id,contact)
            check(contact.matches(c.client.userId(),checkNotNull(privateDirect(c,contact.id))))
            b.invite(id,contact.id)
        }

    // Use only already trusted direct contacts. Never submit the roster as a
    // directory query, or learn an identity from a forwarded group message.
    private suspend fun currentRosterKeys(c: Connection, group: PrivateRoster): RosterKeyView? {
        if (!group.direct || group.paused || group.members.size < 3 || !automaticActive(c)) return null
        val owner = c.client.userId()
        val mine = c.client.encryption().use { enc ->
            if (enc.verificationState() != VerificationState.VERIFIED) return@use null
            enc.userIdentity(owner,false)?.use {
                if (it.isVerified() && !it.hasVerificationViolation()) it.masterKey() else null
            }
        } ?: return null
        val keys = mutableMapOf(owner to ContactKeyRevision(mine))
        for (peer in group.members) {
            if (peer == owner) continue
            if (c.contactMonitor.interrupted(peer) || c.comparisonHolds.containsKey(peer)) return null
            keys[peer] = privateDirect(c,peer)?.contactKeyRevision ?: return null
        }
        return if (automaticActive(c)) localRosterView(group,owner,keys) else null
    }

    // The repository gate keeps the group and local directory snapshot
    // together. Never wait for the chat's periodic indicator to block a send.
    private fun observeRosterKeys(c: Connection, book: PrivateRosterBook, group: PrivateRoster,
        view: RosterKeyView?): RosterKeyCheck {
        val now = System.currentTimeMillis()
        val result = compareRosterViews(c.client.userId(),group,view,now)
        if (!result.different || group.keyConflict) return result
        return try {
            book.checkKeys(group.id,group.revision,view,now)
        } catch (failure: Exception) {
            // A stale published roster must not keep a call alive after a
            // detected conflict could not be written to protected storage.
            if (connection === c) rosterView.value = emptyList()
            throw failure
        }
    }

    private suspend fun requireConsistentRoster(c: Connection, book: PrivateRosterBook,
        group: PrivateRoster): RosterKeyView? {
        if (!group.direct) return null
        check(!group.keyConflict)
        val view = currentRosterKeys(c,group)
        if (observeRosterKeys(c,book,group,view).different) {
            publishPrivate(c,book)
            fail("Group keys or roles disagree. Review Members before sharing.")
        }
        return view
    }

    internal suspend fun rosterKeyCheck(id: String, revision: Long): RosterKeyCheck = withContext(Dispatchers.IO) {
        try {
            gate.withLock {
                val c = connection ?: return@withLock RosterKeyCheck()
                val g = currentPrivateRoster(id)?.takeIf { it.revision == revision } ?: return@withLock RosterKeyCheck()
                val book = privateBook(c)
                val result = observeRosterKeys(c,book,g,currentRosterKeys(c,g))
                if (result.different && !g.keyConflict) publishPrivate(c,book)
                result
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { RosterKeyCheck() }
    }

    internal suspend fun postPrivateGroup(id: String, content: JSONObject, expires: Long = Long.MAX_VALUE,
        expectedRevision: Long? = null): Boolean = changePrivate(id) { c,book,g ->
        requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
        val now = System.currentTimeMillis()
        require(g.members.none(c.safety.policy.blocked::contains) &&
            (expectedRevision == null || expectedRevision == g.revision) && g.members.size >= 2)
        require(privatePayloadAllowed(content,c.client.userIdServerName(),now))
        val checkedContent = withRosterKeys(content,requireConsistentRoster(c,book,g))
        check(automaticActive(c))
        book.post(id,checkedContent,System.currentTimeMillis(),minOf(expires,now + PRIVATE_GROUP_LIFETIME))
    }

    internal suspend fun postPrivateMedia(id: String, revision: Long, draft: MessengerMediaDraft,
        caption: String, duration: Long): Boolean = mediaTransfer(false,"Could not send the file to this group.") {
        val c = requireConnection()
        val meta = attachmentMetadata(draft.name,draft.mime,draft.bytes.size.toLong(),draft.voice,draft.durationMillis)
        val upload = MatrixMediaUpload.seal(draft.bytes)
        val url = try {
            // This transfer runs outside the main gate. Check immediately
            // before upload, then recheck before publishing its decryption key.
            gate.withLock {
                val group = checkNotNull(currentPrivateRoster(id))
                check(group.revision == revision && group.canPost(c.client.userId()))
                requireConsistentRoster(c,privateBook(c),group)
            }
            requireStandardAction(c, MAXIMUM_MEDIA_BLOCK)
            checkNotNull(withTimeoutOrNull(120_000L) { c.client.uploadMedia("application/octet-stream",upload.bytes,null) })
        } finally { upload.bytes.fill(0) }
        check(connection === c)
        postPrivateGroup(id,mediaContent(meta,caption,upload.fileAt(url)),
            System.currentTimeMillis() + duration,revision)
    }

    internal suspend fun readPrivateMedia(id: String, message: String): ByteArray? =
        mediaTransfer(null,"Could not read this attachment.") {
            val c = requireConnection()
            fun current() = currentPrivateRoster(id)?.messages?.singleOrNull {
                it.id == message && it.expires > System.currentTimeMillis() && it.sender !in c.safety.policy.blocked
            }
            val item = checkNotNull(current())
            val media = checkNotNull(privateMedia(item,c.client.userIdServerName()))
            val session = c.client.session()
            requireStandardAction(c, MAXIMUM_MEDIA_BLOCK)
            val bytes = downloadMedia(session,auth.checkedBaseUrl(session.homeserverUrl),media.file,media.meta.size,item.expires)
            try {
                requireStandardAction(c, MAXIMUM_MEDIA_BLOCK)
                val again = checkNotNull(current())
                check(connection === c && again.at == item.at && again.sender == item.sender &&
                    privateMedia(again,c.client.userIdServerName())?.file?.sameAs(media.file) == true)
                bytes
            } catch (e: Throwable) { bytes.fill(0); throw e }
        }


    suspend fun createGroup(name: String, invitees: List<String>): String? =
        operation(null, "Could not create the encrypted group.") {
            createVerifiedGroup(requireConnection(), name, invitees)
        }

    internal suspend fun createReviewedGroup(name: String, contacts: List<GroupInviteContact>): String? =
        operation(null, "Could not create the encrypted group.") {
            createVerifiedGroup(requireConnection(), name, contacts.map { it.id }, contacts)
        }

    private suspend fun createVerifiedGroup(c: Connection, name: String, invitees: List<String>,
        reviewed: List<GroupInviteContact>? = null, beforeCreate: suspend () -> Unit = {}): String {
        requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
        val title = normalizedGroupName(name)?.takeIf(::validPrivateGroupName) ?: fail("Enter a group name of up to $GROUP_MAX_NAME_LENGTH characters.")
        if (!validGroupInvitees(c.client.userId(), invitees)) {
            fail("Choose between 2 and ${GROUP_MAX_MEMBERS - 1} different verified contacts.")
        }
        for ((index, id) in invitees.withIndex()) requireVerifiedContact(c, id, reviewed?.get(index))
        if (!legacyServerGroupFixture(c)) {
            // The older link-review path also goes through the private inbox.
            // Both guests still need to accept on their own current phones.
            check(automaticActive(c) && invitees.all { privateDirect(c,it) != null })
            val book = privateBook(c)
            beforeCreate()
            return book.create(title,invitees,direct = true).also { updatePrivate(c,book) }
        }
        val pending = groupDrafts(c)
        beforeCreate()
        val id = createPrivateRoom(c, PRIVATE_GROUP_NAME, invitees)
        c.pendingNames = pending + (id to title)
        try { sessionStore.saveGroupDrafts(c.storeId, checkNotNull(c.pendingNames)) }
        catch (_: Exception) {
            // The room was already created. Never duplicate invitations on a local storage failure.
            mutableState.update { it.copy(error = "Group created. Recheck the group name after someone joins.") }
        }
        refresh(c)
        return id
    }

    // Preserve isolated regression coverage for older homeserver rooms.
    // Real accounts never opt into the old shared membership path.
    private fun legacyServerGroupFixture(c: Connection) =
        BuildConfig.DEBUG && sealedFixture == null && c.client.userIdServerName() == "vellivex-dev.local"

    private suspend fun createPrivateRoom(c: Connection, groupName: String?, peers: List<String>): String {
        // The active device lease needs no Matrix power override. Creating a
        // group must not advertise a call capability in its public room state.
        if (groupName != null && groupName != SELF_ROOM_TITLE && (!legacyServerGroupFixture(c)))
            fail("Create a private group from New conversation instead.")
        val allowLegacyMembership = if (!legacyConferenceFixture || groupName == null || groupName == SELF_ROOM_TITLE) false else try {
            discoverConference(c, auth.checkedBaseUrl(c.client.session().homeserverUrl))?.volatileMembership == false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { false }
        return c.client.createRoom(CreateRoomParameters(
            name = when (groupName) {
                null -> null
                SELF_ROOM_TITLE -> SELF_ROOM_TITLE
                else -> PRIVATE_GROUP_NAME
            },
            isEncrypted = true,
            isDirect = groupName == null,
            visibility = RoomVisibility.Private,
            preset = RoomPreset.PRIVATE_CHAT,
            invite = peers,
            // Omit a creator override, retaining the homeserver's room-version-specific defaults.
            powerLevelContentOverride = PowerLevels(
                usersDefault = null, eventsDefault = null, stateDefault = 100,
                ban = null, kick = null, redact = null, invite = 100, notifications = null,
                users = emptyMap(), events = if (allowLegacyMembership) mapOf(CONFERENCE_MEMBER_EVENT to 0) else emptyMap(),
            ),
            joinRuleOverride = JoinRule.Invite,
            historyVisibilityOverride = RoomHistoryVisibility.Joined,
        ))
    }

    private suspend fun requireVerifiedContact(c: Connection, id: String, reviewed: GroupInviteContact? = null) {
        val owner = c.client.userId()
        val contact = state.value.rooms.firstOrNull {
            it.peerId == id && it.groupInviteContact(owner) != null && (reviewed == null || reviewed.matches(owner, it))
        }
        if (id in c.safety.policy.blocked || contact == null || !isOtherLocalUser(c, id))
            fail("Choose a verified direct contact on this messaging service.")
        // Never let a queued invitation follow a replacement identity, even after a new verification.
        requireRoom(c, contact.id).use { direct ->
            val fresh = roomSnapshot(c, direct)
            if (fresh == null || !contact.sameVerifiedContact(fresh) ||
                reviewed != null && !reviewed.matches(owner, fresh) || !hasJoinedPair(direct) ||
                direct.latestEncryptionState() != EncryptionState.ENCRYPTED)
                fail("The contact changed. Check their identity and review the invitation again.")
        }
    }

    suspend fun inviteGroupMember(roomId: String, userId: String): Boolean =
        operation(false, "Could not invite that contact to the group.") {
            val c = requireConnection()
            inviteVerified(c, roomId, userId)
            refresh(c)
            true
        }

    internal suspend fun inviteReviewedMember(roomId: String, contact: GroupInviteContact): Boolean =
        operation(false, "Could not invite that contact to the group.") {
            val c = requireConnection()
            inviteVerified(c, roomId, contact.id, contact)
            refresh(c)
            true
        }

    private suspend fun inviteVerified(c: Connection, roomId: String, userId: String,
        reviewed: GroupInviteContact? = null, beforeInvite: suspend (Room) -> Unit = {}) {
        requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
        if (!legacyServerGroupFixture(c))
            fail("This older group has a server membership list. Start a new private group.")
        requireRoom(c, roomId).use { room ->
            val info = roomSnapshot(c, room)
            if (info?.canInvite != true || !info.isGroup || info.members.any { it.userId == userId } ||
                room.latestEncryptionState() != EncryptionState.ENCRYPTED) {
                fail("Choose a group you administer with space for another verified contact.")
            }
            requireVerifiedContact(c, userId, reviewed)
            beforeInvite(room)
            room.inviteUserById(userId)
        }
    }

    private suspend fun currentGroupDetails(c: Connection, roomId: String): Pair<GroupDetails, JSONObject> {
        if (state.value.selectedRoomId != roomId || state.value.connection != MessengerConnection.Synced)
            fail("Open the group and wait for sync.")
        return requireRoom(c, roomId).use { room ->
            val snapshot = roomSnapshot(c, room)
            if (snapshot == null || !snapshot.isGroup || snapshot.membership != MessengerMembership.Joined ||
                room.latestEncryptionState() != EncryptionState.ENCRYPTED) fail("Open a joined encrypted group.")
            val user = c.client.userId()
            val info = room.roomInfo()
            try {
                check(snapshot.members.isCompleteGroupRoster(user, info.activeMembersCount, info.joinedMembersCount, info.invitedMembersCount))
                val power = room.stateEvents(StateEventType.RoomPowerLevels).single { it.stateKey.isEmpty() }
                val creator = room.stateEvents(StateEventType.RoomCreate).single { it.stateKey.isEmpty() }.sender
                val json = JSONObject(power.contentJson)
                val roles = GroupPermissions(json, info.creators.orEmpty().toSet() + creator)
                val source = room.profileSource(snapshot, user, editing = true)
                val privateText = source?.let { c.profiles.visible(it, initialGroupName(c, it)) }
                val editable = privateText ?: source?.legacyForEditing()
                val own = room.stateEvents(StateEventType.RoomMember).singleOrNull { it.stateKey == user && it.sender == user }
                val display = own?.let { JSONObject(it.contentJson) }?.takeIf { it.opt("membership") == "join" }
                    ?.opt("displayname") as? String
                val oldLabel = if (snapshot.canReadHistory) groupLabelFromDisplay(display) else null
                GroupDetails(roomId, user, roles, checkNotNull(power.eventId), editable?.description.orEmpty(),
                    snapshot.members, source, editable?.name.orEmpty(), groupLabelReference(display), own?.eventId,
                    sessionStore.groupLinks(c.storeId).current(roomId) != null, oldLabel) to json
            } finally { info.destroy() }
        }
    }

    internal suspend fun groupDetails(roomId: String): GroupDetails? =
        operation(null, "Could not load the current group settings.") {
            currentGroupDetails(requireConnection(), roomId).first
        }

    internal suspend fun editGroup(expected: GroupDetails, change: GroupChange): Boolean =
        operation(false, "Could not update group settings. Reopen the group and try again.") {
            val c = requireConnection()
            if (change.action != GroupEdit.Remove && change.action != GroupEdit.Demote && change.action != GroupEdit.HideOldName)
                requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            val (current, power) = currentGroupDetails(c, expected.roomId)
            if (current.members.any { it.userId in c.safety.policy.blocked } &&
                change.action != GroupEdit.Remove && change.action != GroupEdit.Demote) {
                fail("This group is paused while it includes someone you blocked.")
            }
            if (current.actor != expected.actor || current.revision != expected.revision ||
                current.members != expected.members || current.description != expected.description ||
                !current.roles.allows(current.actor, change, current.members)) fail("Group details changed. Reopen group settings.")
            if (change.action == GroupEdit.HideOldName) {
                val source = current.profile
                if (source == null || source != expected.profile || current.title != expected.title ||
                    !current.permitsProfileChange(change)) fail("Wait for the encrypted group details and reopen group settings.")
                // Repair only the public room name. Never retry a profile send, copy
                // a server-supplied name into an encrypted profile or move its pointer.
                requireRoom(c, current.roomId).use { room ->
                    val fresh = checkNotNull(roomSnapshot(c, room))
                    checkCanSendTo(c, fresh, requireJoinedPeer = true)
                    val permissions = room.roomInfo()
                    try {
                        check(permissions.powerLevels?.canOwnUserSendState(StateEventType.RoomName) == true)
                    } finally { permissions.destroy() }
                    check(!closed && erasure.permitsSessionAccess() && state.value.connection == MessengerConnection.Synced &&
                        room.profileSource(fresh, source.self, editing = true) == source)
                    room.setName(PRIVATE_GROUP_NAME)
                }
            } else if (change.action == GroupEdit.Title || change.action == GroupEdit.Description) {
                val source = current.profile
                if (source == null || source != expected.profile || current.title != expected.title ||
                    !current.permitsProfileChange(change))
                    fail("Wait for the current encrypted group details and a verified member to join.")
                val text = if (change.action == GroupEdit.Title)
                    GroupProfileText(change.text, if (current.unavailable) "" else current.description)
                    else GroupProfileText(current.title, change.text)
                requireRoom(c, current.roomId).use { room ->
                    publishGroupProfile(c, room, source, text)
                }
            } else if (change.action == GroupEdit.Label) {
                requireRoom(c, current.roomId).use { room ->
                    check(current.ownMembership != null && current.ownMembership == expected.ownMembership &&
                        current.ownLabelReference == expected.ownLabelReference && current.ownLegacyLabel == expected.ownLegacyLabel)
                    if (change.text.isEmpty()) {
                        check(current.ownLabelReference != null || current.editableLabel != null)
                        room.setOwnMemberDisplayName(null)
                        c.pendingOwnLabel[current.roomId] = OwnLabelEdit(current.ownMembership,null)
                    } else {
                        val snapshot = checkNotNull(roomSnapshot(c, room))
                        check(snapshot.members == current.members)
                        checkCanSendTo(c, snapshot, requireJoinedPeer = true)
                        val joins = checkNotNull(checkedGroupProfileJoins(snapshot.members, room.stateEvents(StateEventType.RoomMember)))
                        check(joins[current.actor] == current.ownMembership)
                        val content = groupLabelContent(current.roomId, current.actor, change.text)
                        val event = room.sendProtected(c,content.toString(),
                            RequestConfigOverride(retryLimit = 0uL, timeout = null))
                        check(!closed && erasure.permitsSessionAccess() &&
                            checkedGroupProfileJoins(snapshot.members, room.stateEvents(StateEventType.RoomMember)) == joins)
                        room.setOwnMemberDisplayName(groupLabelPointer(event))
                        c.pendingOwnLabel[current.roomId] = OwnLabelEdit(current.ownMembership,event)
                        c.labels.remember(GroupLabelKey(current.roomId, current.actor, event), change.text)
                    }
                }
            } else {
                val session = c.client.session()
                GroupAdminHttp(auth.checkedBaseUrl(session.homeserverUrl), session, current.roomId).apply(current, change, power)
            }
            refresh(c)
            true
        }

    internal suspend fun manageGroupLink(roomId: String, action: GroupLinkAction): String? =
        groupLinkStatus(roomId, action)?.url

    // Creating a direct chat reveals the two accounts to the service. Only
    // act on the exact member explicitly selected in this account and revision.
    internal suspend fun connectPrivateMember(actor: String, id: String, revision: Long, peer: String, allowCreate: Boolean): String? =
        operation(null, "Recheck the member and group before opening a direct chat.") {
            val c = safetySession(actor)
            val group = privateBook(c).groups().single { it.id == id }
            check(automaticActive(c) && state.value.connection == MessengerConnection.Synced &&
                group.direct && !group.paused && group.revision == revision &&
                group.status == PrivateRosterStatus.Joined && actor in group.members &&
                peer in group.members && isOtherLocalUser(c, peer) && peer !in c.safety.policy.blocked)
            val existing = state.value.rooms.filter { !it.isGroup && it.encrypted && it.peerId == peer }
            // A review gesture must never turn into a new invitation if the
            // direct chat disappears between opening and confirming the dialog.
            if (existing.isEmpty() && allowCreate) createOrFindDirect(c, peer) else existing.single().id
        }

    internal suspend fun rosterLinkStatus(actor: String, id: String, revision: Long, action: GroupLinkAction,
        duration: GroupLinkDuration): GroupLinkStatus? = operation(null, "Check the group and its invitation link.") {
            val c = safetySession(actor)
            if (action == GroupLinkAction.Create || action == GroupLinkAction.CreateOnce)
                requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            val group = privateBook(c).groups().single { it.id == id }
            val links = sessionStore.groupLinks(c.storeId)
            val scope = group.linkScope()
            val binding = group.linkBinding(actor)
            if (action == GroupLinkAction.Revoke) {
                links.revoke(scope)
                return@operation GroupLinkStatus()
            }
            check(group.revision == revision && automaticActive(c))
            val available = group.acceptsRequests(actor) && state.value.connection == MessengerConnection.Synced
            if (action != GroupLinkAction.Read) {
                check(available && links.active(scope) == null)
                links.issue(scope, binding, once = action == GroupLinkAction.CreateOnce, duration = duration)
            }
            val current = links.active(scope)?.takeIf { it.binding == binding } ?: return@operation GroupLinkStatus()
            val url = if (available) GroupLink(actor, current.code).url() else ""
            GroupLinkStatus(url, current.expires, current.once)
        }

    private suspend fun Room.linkBinding(roomId: String, user: String): String {
        val power = stateEvents(StateEventType.RoomPowerLevels).single { it.stateKey.isEmpty() }
        val own = stateEvents(StateEventType.RoomMember).single { it.stateKey == user }
        check(own.sender == user && JSONObject(own.contentJson).optString("membership") == "join")
        return groupLinkBinding(roomId, user, checkNotNull(power.eventId), checkNotNull(own.eventId))
    }

    internal suspend fun groupLinkStatus(roomId: String, action: GroupLinkAction,
        duration: GroupLinkDuration = GroupLinkDuration.Week): GroupLinkStatus? =
        operation(null, "Could not update this invitation link.") {
            val c = requireConnection()
            if (action == GroupLinkAction.Create || action == GroupLinkAction.CreateOnce)
                requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            val store = sessionStore.groupLinks(c.storeId)
            if (action == GroupLinkAction.Revoke) {
                store.revoke(roomId)
                return@operation GroupLinkStatus()
            }
            if (state.value.selectedRoomId != roomId) fail("Open this group before managing its link.")
            val (fresh, binding) = requireRoom(c, roomId).use { room ->
                val snapshot = roomSnapshot(c, room)?.takeIf { it.isGroup && it.membership == MessengerMembership.Joined &&
                    it.encrypted && room.latestEncryptionState() == EncryptionState.ENCRYPTED }
                    ?: fail("Open a joined encrypted group.")
                snapshot to room.linkBinding(roomId, c.client.userId())
            }
            val available = fresh.canInvite && state.value.connection == MessengerConnection.Synced &&
                fresh.members.none { it.userId in c.safety.policy.blocked }
            if (action != GroupLinkAction.Read) {
                if (!available) fail("Check group permissions, verified members and remaining places.")
                store.issue(roomId, binding, once = action == GroupLinkAction.CreateOnce, duration = duration)
            }
            val link = store.active(roomId) ?: return@operation GroupLinkStatus()
            if (link.binding != binding) return@operation GroupLinkStatus()
            // Even a demoted or paused admin can still disable an existing link on this phone.
            val url = if (available) GroupLink(c.client.userId(), link.code).url() else ""
            GroupLinkStatus(url, link.expires, link.once)
        }

    // No existing group is used. The direct chat identifies the host's other
    // verified guest. Neither their name nor their ID is put into the link.
    private suspend fun checkedCallContact(c: Connection, selected: MessengerRoom): MessengerRoom {
        val host = c.client.userId()
        val binding = selected.callRequestBinding(host) ?: fail("Choose a verified direct contact.")
        requireVerifiedContact(c, checkNotNull(selected.peerId))
        return requireRoom(c, selected.id).use { room ->
            val fresh = roomSnapshot(c, room)
            if (fresh == null || fresh.callRequestBinding(host) != binding || !hasJoinedPair(room) ||
                room.latestEncryptionState() != EncryptionState.ENCRYPTED)
                fail("The conversation changed. Check the contact before inviting them.")
            fresh
        }
    }

    internal suspend fun callRequestStatus(host: String, action: GroupLinkAction,
        selected: MessengerRoom? = null): GroupLinkStatus? =
        operation(null, "Could not update this call request link.") {
            val c = safetySession(host)
            if (action == GroupLinkAction.Create || action == GroupLinkAction.CreateOnce)
                requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            val links = sessionStore.groupLinks(c.storeId)
            when (action) {
                GroupLinkAction.Revoke -> {
                    links.revokeCall(host)
                    return@operation GroupLinkStatus()
                }
                GroupLinkAction.Create -> fail("Call requests allow one approval only.")
                GroupLinkAction.CreateOnce -> {
                    if (links.activeCall(host) != null) fail("Disable the active link before creating another.")
                    val contact = checkedCallContact(c, checkNotNull(selected))
                    if (state.value.connection != MessengerConnection.Synced) fail("Reconnect before creating a call link.")
                    links.issueCall(host, checkNotNull(contact.callRequestBinding(host)))
                }
                GroupLinkAction.Read -> Unit
            }
            val link = links.activeCall(host) ?: return@operation GroupLinkStatus()
            val room = state.value.rooms.singleOrNull { it.callRequestBinding(host) == link.binding }
            val available = room?.peerId != null && room.peerId !in c.safety.policy.blocked &&
                state.value.connection == MessengerConnection.Synced
            val url = if (available) GroupLink(host, link.code, link.expires).url() else ""
            GroupLinkStatus(url, link.expires, once = true, companionBinding = link.binding)
        }

    internal suspend fun requestGroupInvite(link: GroupLink, directId: String, requester: String? = null): Boolean =
        operation(false, "Open a verified conversation with the group admin and try again.") {
            val c = requireConnection()
            requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            if (requester != null && requester != c.client.userId()) fail("The signed-in account changed.")
            requireVerifiedContact(c, link.owner)
            if (state.value.connection != MessengerConnection.Synced) fail("Reconnect before requesting an invitation.")
            requireRoom(c, directId).use { direct ->
                val contact = roomSnapshot(c, direct)
                if (contact == null || contact.isGroup || contact.peerId != link.owner)
                    fail("Check the group admin’s contact ID.")
                checkCanSendTo(c, contact, requireJoinedPeer = true)
                if (link.callExpires != null && (!link.current() || contact.callRequestBinding(c.client.userId()) == null ||
                    state.value.connection != MessengerConnection.Synced))
                    fail("Check the host and connection, or ask for a fresh call link.")
                direct.sendProtected(c, link.request().toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
            }
            true
        }

    private suspend fun currentGroupRequest(c: Connection, eventId: String): GroupReview {
        val direct = state.value.selectedRoom?.takeIf { !it.isGroup && it.peerVerified && it.encrypted } ?: fail("Open this request in its verified conversation.")
        val applicant = checkNotNull(direct.peerId)
        val message = state.value.messages.single { it.id == eventId && !it.own && it.sender == applicant && it.delivery == MessengerDelivery.Received }
        val proof = checkNotNull(message.groupRequest)
        val links = sessionStore.groupLinks(c.storeId)
        if (links.decided(eventId)) fail("This request has already been handled.")
        if (proof.callExpires != null) {
            val host = c.client.userId()
            if (state.value.connection != MessengerConnection.Synced) fail("Reconnect to review this call request.")
            val link = links.activeCall(host)?.takeIf { it.code == proof.code && it.expires == proof.callExpires }
                ?: fail("Use the phone that created the link. It may have expired or been disabled.")
            val companion = state.value.rooms.singleOrNull { it.callRequestBinding(host) == link.binding }
                ?: fail("Check the contact you chose for this call and create a new link.")
            return callGroupReview(host, checkedCallContact(c, direct), checkedCallContact(c, companion), eventId, proof, link)
                ?: fail("The two guests must be different verified contacts.")
        }
        val contact = direct.groupInviteContact(c.client.userId()) ?: fail("Verify this contact again.")
        requireVerifiedContact(c, applicant, contact)
        checkCanSendTo(c, direct, requireJoinedPeer = true)
        // Resolve the random request locally. A private roster identifier
        // never becomes a homeserver room, shared URL or direct request field.
        val actor = c.client.userId()
        if (!legacyServerGroupFixture(c)) {
            check(automaticActive(c) && state.value.connection == MessengerConnection.Synced &&
                contact.matches(actor, checkNotNull(privateDirect(c, applicant))))
            val now = System.currentTimeMillis()
            val (roster, active) = privateBook(c).groups(now).mapNotNull { candidate ->
                if (!candidate.acceptsRequests(actor)) return@mapNotNull null
                val active = links.active(candidate.linkScope(), now) ?: return@mapNotNull null
                if (candidate.canReview(actor, applicant, proof, active, now)) candidate to active else null
            }.singleOrNull() ?: fail("Check the host phone, link, available places and pending invitations.")
            return GroupReview(roster.id, roster.title, applicant, eventId, actor, active,
                contact = contact, rosterRevision = roster.revision)
        }
        val group = state.value.rooms.singleOrNull { it.isGroup && it.canInvite && links.current(it.id) == proof.code }
            ?: fail("Use the phone that created this link. Check it is active and the group has space.")
        if (group.members.any { it.userId == applicant }) fail("This contact has already joined or been invited.")
        val binding = requireRoom(c, group.id).use { it.linkBinding(group.id, c.client.userId()) }
        val link = links.active(group.id)?.takeIf { it.code == proof.code && it.binding == binding }
            ?: fail("The link or group permissions changed. Create a new link.")
        return GroupReview(group.id, group.title, applicant, eventId, c.client.userId(), link, contact = contact)
    }

    internal suspend fun reviewGroupRequest(eventId: String): GroupReview? =
        operation(null, "This request is no longer available.") { currentGroupRequest(requireConnection(), eventId) }

    internal suspend fun decideGroupRequest(expected: GroupReview, approve: Boolean): Boolean =
        operation(false, "Could not finish this request. Check the membership list.") {
            val c = requireConnection()
            if (approve) requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            val links = sessionStore.groupLinks(c.storeId)
            if (approve && expected.callCompanion != null) {
                createVerifiedGroup(c, CALL_GROUP_TITLE, listOf(expected.applicant, expected.callCompanion)) {
                    // Check both contacts again at the point of approval and consume
                    // the link before the SDK can send any group invitations.
                    val current = currentGroupRequest(c, expected.eventId)
                    if (current != expected || state.value.connection != MessengerConnection.Synced ||
                        !links.claimCall(expected.actor, expected.link, current.link.binding))
                        fail("The request expired or changed. Check the contacts and the link.")
                    check(links.decide(expected.eventId))
                }
                return@operation true
            }
            if (expected != currentGroupRequest(c, expected.eventId)) fail("This request changed. Check the group before continuing.")
            if (expected.rosterRevision != null) {
                val book = privateBook(c)
                val group = book.groups().single { it.id == expected.roomId }
                check(automaticActive(c) && group.revision == expected.rosterRevision &&
                    group.acceptsRequests(expected.actor) && expected.applicant !in group.pending &&
                    expected.applicant !in group.members && state.value.connection == MessengerConnection.Synced &&
                    checkNotNull(expected.contact).matches(expected.actor, checkNotNull(privateDirect(c, expected.applicant))))
                // Consume under the same gate, before queuing the invitation.
                // A declined request leaves even a one-use link available.
                if (approve) check(links.claim(group.linkScope(), expected.link, group.linkBinding(expected.actor)))
                check(links.decide(expected.eventId))
                if (approve) {
                    book.invite(group.id, expected.applicant)
                    updatePrivate(c, book)
                }
                return@operation true
            }
            if (approve) inviteVerified(c, expected.roomId, expected.applicant, checkNotNull(expected.contact)) { room ->
                val binding = room.linkBinding(expected.roomId, expected.actor)
                if (state.value.connection != MessengerConnection.Synced ||
                    !links.claim(expected.roomId, expected.link, binding)) fail("This link has expired or changed.")
            }
            check(links.decide(expected.eventId))
            refresh(c)
            true
        }

    // The ordinary room list intentionally excludes old groups. Settings can
    // inspect an existing enrollment without opening a timeline, fetching a
    // profile, publishing a roster or sending any message to the room.
    private suspend fun oldGroupEnrollment(c: Connection, room: Room): OldGroupEnrollment? {
        val info = room.roomInfo()
        try {
            if (info.membership != Membership.JOINED || info.isSpace || info.isPublic == true ||
                info.isDirect || info.isDm || info.encryptionState != EncryptionState.ENCRYPTED ||
                info.joinRule != JoinRule.Invite || info.historyVisibility != RoomHistoryVisibility.Joined)
                return null
            val name = info.rawName?.let(::normalizedGroupName)?.takeIf { it != SELF_ROOM_TITLE } ?: return null
            val account = c.client.userId()
            val created = room.stateEvents(StateEventType.RoomCreate).singleOrNull { it.stateKey.isEmpty() }
                ?.timestamp?.toLong() ?: return null
            if (created <= c.conversationStart) return null
            val own = room.stateEvents(StateEventType.RoomMember).singleOrNull { it.stateKey == account } ?: return null
            if (own.sender != account || JSONObject(own.contentJson).optString("membership") != "join") return null
            val event = own.eventId?.takeIf { it.startsWith('$') && it.length in 2..255 } ?: return null
            return OldGroupEnrollment(account,info.id,name,created,event,protectedDigest(c.storeId))
        } finally {
            info.destroy()
        }
    }

    internal suspend fun oldGroupEnrollments(account: String): List<OldGroupEnrollment>? =
        operation<List<OldGroupEnrollment>?>(null,"Reconnect to check older group memberships.") {
            val c = safetySession(account)
            check(automaticActive(c))
            val rooms = c.client.rooms()
            try {
                val found = rooms.mapNotNull { oldGroupEnrollment(c,it) }
                check(automaticActive(c))
                found.sortedByDescending { it.created }
            } finally {
                rooms.forEach(Room::close)
            }
        }

    internal suspend fun leaveOldGroup(expected: OldGroupEnrollment): Boolean =
        operation(false,"Could not confirm leaving this older group. Refresh and check again.") {
            val c = safetySession(expected.account)
            check(automaticActive(c))
            requireRoom(c,expected.room).use { room ->
                // Check again after confirmation, including account, current
                // session, room kind and exact uninterrupted membership.
                check(oldGroupEnrollment(c,room) == expected && automaticActive(c))
                room.leave()
            }
            finishGroupExit(c,expected.room)
            true
        }

    suspend fun leaveGroup(roomId: String): Boolean = operation(false, "Could not leave this group.") {
        val c = requireConnection()
        requireRoom(c, roomId).use { room ->
            if (roomSnapshot(c, room)?.isGroup != true) fail("Choose a group invitation or joined group.")
            room.leave()
        }
        finishGroupExit(c,roomId)
        true
    }

    private suspend fun finishGroupExit(c: Connection, roomId: String) {
        c.profiles.forget(roomId)
        c.labels.forget(roomId)
        c.pendingOwnLabel.remove(roomId)
        receipts(c,roomId).leftRoom()
        archive(c,roomId).clear()
        c.sealedHistory.remove(roomId)
        sessionStore.groupLinks(c.storeId).revoke(roomId)
        discardGroupDraft(c, roomId)
        if (state.value.selectedRoomId == roomId) closeTimeline()
        refresh(c)
    }

    suspend fun setConversationPinned(roomId: String, pinned: Boolean): Boolean =
        operation(false, "Could not update the pinned conversation.") {
            writeInboxMarks(requireConnection(), setOf(roomId), pin = pinned) == 0
        }

    suspend fun declineInvitation(roomId: String): Boolean = declineInvitation(roomId, null)

    internal suspend fun declineInvitation(roomId: String, expected: InboxRequest?): Boolean = operation(false, "Could not decline this invitation.") {
        val c = requireConnection()
        requireRoom(c, roomId).use { room ->
            val pending = roomSnapshot(c, room)
            if (pending?.membership != MessengerMembership.Invited ||
                (expected != null && expected != pending.inboxRequest(c.client.userId()))) {
                fail("This invitation is no longer pending.")
            }
            room.leave()
        }
        if (state.value.selectedRoomId == roomId) closeTimeline()
        refresh(c)
        true
    }

    suspend fun joinRoom(roomId: String): Boolean = operation(
        false,
        "Could not accept the encrypted invitation. Check your connection and try again.",
    ) {
        val c = requireConnection()
        val invite = requireRoom(c, roomId).use { roomSnapshot(c, it) }
        if (invite?.membership != MessengerMembership.Invited || !invite.encrypted) {
            fail("An encrypted invitation from this service is required.")
        }
        if (invite.isGroup) {
            requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            if (!legacyServerGroupFixture(c))
                fail("This is an older server group. Ask the sender for a new private invitation.")
            if (invite.members.none { it.membership == MessengerMembership.Joined && it.verified }) {
                fail("Verify the person who invited you in a direct conversation first.")
            }
        } else {
            preparePeerIdentity(c, requireNotNull(invite.peerId))
        }
        requireRoom(c, roomId).use { it.join() }
        closeTimeline()
        mutableState.update { it.copy(selectedRoomId = roomId) }
        if (invite.isGroup) {
            if (!awaitJoinedGroup(c, roomId)) {
                closeTimeline()
                fail("The group is still syncing. Refresh Messages before opening it.")
            }
        } else refresh(c)
        true
    }

    private suspend fun awaitJoinedGroup(c: Connection, roomId: String): Boolean {
        // The join response can precede the creation event and full encrypted
        // room state. Poll the SDK under the repository gate, never repeat join
        // or admit a room that has not passed the normal history checks.
        fun current() = !closed && connection === c && erasure.permitsSessionAccess() &&
            state.value.recovery == MessengerRecovery.Ready && state.value.selectedRoomId == roomId
        fun accepted(room: MessengerRoom?) = room != null && room.id == roomId &&
            room.isGroup && room.encrypted && room.membership == MessengerMembership.Joined
        return withTimeoutOrNull(10_000L) {
            var waitMillis = 100L
            while (true) {
                if (!current()) return@withTimeoutOrNull false
                val synced = try {
                    c.client.getRoom(roomId)?.use { accepted(roomSnapshot(c, it)) } == true
                } catch (_: ClientException) { false }
                if (synced && current()) {
                    refresh(c)
                    if (current() && accepted(state.value.selectedRoom)) break
                }
                delay(waitMillis)
                waitMillis = minOf(waitMillis * 2, 1_000L)
            }
            true
        } == true
    }

    suspend fun openRoom(roomId: String): Boolean = openRoom(roomId, null)

    internal suspend fun openInboxMessage(target: InboxJump): Boolean = openRoom(target.room, target)

    internal suspend fun openRestoredChat(target: RestoredChatTarget): Boolean = openRoom(target.room, null, target)

    private suspend fun openRoom(roomId: String, target: InboxJump?, restored: RestoredChatTarget? = null): Boolean =
        operation(false, "Could not open the conversation.") {
        val c = requireConnection()
        fun checkSearchAccess(chat: MessengerRoom?) {
            if (target == null && restored == null) return
            val current = state.value
            if (closed || !c.blocksReady || !c.recoveryConfirmed || !erasure.permitsSessionAccess() ||
                current.userId != c.client.userId() || current.selectedRoomId != null ||
                current.recovery != MessengerRecovery.Ready || current.connection == MessengerConnection.SignedOut ||
                chat == null ||
                (target != null && !target.current(c.client.userId(), chat, c.safety.policy, current.verification?.userId)) ||
                (restored != null && !restored.current(current, c.storeId, c.safety.policy, blockSync.value.current, chat)))
                fail("This search result is no longer available.")
        }
        if (target != null || restored != null) checkSearchAccess(state.value.rooms.singleOrNull { it.id == roomId })
        val room = requireRoom(c, roomId)
        room.use {
            val initial = roomSnapshot(c, it) ?: fail("This conversation is unavailable on this service.")
            if (!initial.encrypted) fail("This conversation is not confirmed encrypted.")
            val joined = initial.membership == MessengerMembership.Joined
            val info = if (joined && !initial.isGroup && !initial.selfNotes) {
                val peer = requireNotNull(initial.peerId)
                // Avoid a remote lookup during general inbox refresh or for an unaccepted invitation.
                val refreshSaved = comparisons(c)?.permitsDirectoryRefresh(peer) == true
                val prepare = !refreshSaved && initial.contactComparison == ContactComparison.None && !initial.peerVerified
                if (refreshSaved) {
                    if (state.value.connection == MessengerConnection.Synced && hasJoinedPair(it)) {
                        queryContactCode(c, peer)
                    } else if (peer !in c.comparisonHolds) {
                        c.comparisonHolds[peer] = ContactComparison.Unavailable
                    }
                } else if (prepare) preparePeerIdentity(c, peer)
                // An unavailable locally monitored key can recover through SDK sync.
                // Never turn a transient miss into a sticky directory lookup.
                if (!refreshSaved && !prepare) initial else roomSnapshot(c, it)?.takeIf { fresh ->
                    fresh.encrypted && fresh.peerId == peer && fresh.membership == MessengerMembership.Joined &&
                        !fresh.isGroup && !fresh.selfNotes
                } ?: fail("The contact changed. Open the conversation again.")
            } else initial
            checkSearchAccess(info)
            updateSdkRoomSubscriptions(c, state.value.rooms, info.id.takeIf { joined })
            closeTimeline()
            mutableState.update { s -> s.copy(selectedRoomId = roomId, messages = emptyList(),
                // The inbox may predate a local key change, including an automatic check.
                rooms = if (!joined || info.selfNotes || info.isGroup) s.rooms else s.rooms.map { item ->
                    if (item.id == roomId) info else item
                }) }
            if (joined && (!info.isGroup || info.canReadHistory))
                attachTimeline(c, it, info, target?.depth ?: InboxSearchDepth.Recent)
        }
        true
    }

    suspend fun closeRoom(): Unit = operation(Unit, "Could not close the conversation.") {
        closeTimeline()
        connection?.let { updateSdkRoomSubscriptions(it, state.value.rooms) }
    }

    private suspend fun checkProfileRecipient(c: Connection, owner: String, audience: MessengerRoom, copy: ProfileCopy) {
        val current = state.value
        check(connection === c && !closed && erasure.permitsSessionAccess() && current.userId == owner &&
            current.connection == MessengerConnection.Synced && current.recovery == MessengerRecovery.Ready &&
            audience.sameProfileRecipient(owner, current.rooms.firstOrNull { it.id == audience.id }) &&
            copy.matchesSaved(sessionStore.loadInbox(c.storeId)))
        requireRoom(c, audience.id).use { room ->
            check(hasJoinedPair(room) && room.latestEncryptionState() == EncryptionState.ENCRYPTED &&
                audience.sameProfileRecipient(owner, roomSnapshot(c, room)))
        }
    }

    // A private list lives only in the active dialog. Every copy is a normal encrypted DM.
    // No common room ID, roster, batch ID, send queue or server-side distribution list.
    internal suspend fun sendPrivateCopy(owner: String, reviewed: MessengerRoom, body: String,
        maxAge: ChatExpiry, stillOpen: () -> Boolean): Boolean =
        sendReviewedCopy(owner, reviewed, body, maxAge, null, stillOpen)

    internal suspend fun sendThreadCopy(owner: String, audience: List<MessengerRoom>, reviewed: MessengerRoom,
        post: PrivateThreadPost, body: String, maxAge: ChatExpiry, anchor: PrivateThreadRow?,
        stillOpen: () -> Boolean): Boolean {
        val targets = audience.toList()
        if (reviewed !in targets || !post.thread.covers(owner, targets) || !post.allows(body)) return false
        if (anchor == null && post.thread.creator != owner) return false
        if (anchor != null && (anchor.info.thread != post.thread || anchor.message.sender != post.thread.creator)) return false
        return sendReviewedCopy(owner, reviewed, body, maxAge, post) {
            val state = state.value
            val policy = safetyPolicy(owner)
            stillOpen() && policy != null && state.privateListReady(owner, targets) &&
                targets.all { policy.visibleRoom(it) == it && !timerRefreshPending(it.id) } &&
                (anchor == null || anchor.visible(state, owner, policy, System.currentTimeMillis()))
        }
    }

    private suspend fun sendReviewedCopy(owner: String, reviewed: MessengerRoom, body: String,
        maxAge: ChatExpiry, thread: PrivateThreadPost?, stillOpen: () -> Boolean): Boolean {
        val original = connection ?: return false
        var ageLimit = maxAge
        return sendWithCopyLimit(current = { connection === original && !closed && stillOpen() }) { refused ->
            operation(false, "Could not send this copy. Check the chat and contact before trying again.") {
                val c = safetySession(owner)
                requireStandardAction(c, "Maximum Protection blocks sending copies to multiple chats.")
                if (c !== original) return@operation false
                val peer = checkNotNull(reviewed.peerId)
                fun allowed(): Boolean = connection === c && !closed && erasure.permitsSessionAccess() &&
                    !maximumRestricted(owner) &&
                    stillOpen() && state.value.matchesPrivateCopy(owner, reviewed) &&
                    c.safety.policy.visibleRoom(reviewed) == reviewed
                if (!allowed() || !privateCopyTextAllowed(body) || !isOtherLocalUser(c, peer)) return@operation false
                checkCanSendTo(c, reviewed, requireJoinedPeer = true)
                // A previously compared code already has a saved baseline. Never grant fresh
                // trust, submit the other recipients, or enrol locally checked keys in a lookup.
                if (reviewed.contactComparison == ContactComparison.Same) {
                    if (comparisons(c)?.permitsDirectoryRefresh(peer) != true || queryContactCode(c, peer) == null) {
                        refreshStoredRooms(c)
                        return@operation false
                    }
                }
                if (!allowed()) return@operation false
                val duration = earlierTextTimer(ageLimit, outgoingTextTimer(c, reviewed)) ?: return@operation false
                ageLimit = duration
                val content = if (thread == null) timedTextContent(body, duration).toString()
                    else thread.content(owner, peer, body, duration)?.toString() ?: return@operation false
                checkCanSendTo(c, reviewed, requireJoinedPeer = true)
                requireRoom(c, reviewed.id).use { room ->
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (!allowed()) return@operation false
                    try {
                        room.sendProtected(c, content, RequestConfigOverride(retryLimit = 0uL, timeout = null))
                    } catch (error: ClientException.MatrixApi) {
                        val rate = error.kind as? ErrorKind.LimitExceeded ?: throw error
                        refused(rate.retryAfterMs)
                        return@operation false
                    }
                }
                true
            }
        }
    }

    internal suspend fun sendProfileUpdate(owner: String, audience: MessengerRoom, copy: ProfileCopy): Boolean =
        mediaTransfer(false, "Could not share your profile. Check your connection and verified contact.") {
            val c = operation<Connection?>(null, "Review your profile and verify this contact first.") {
                safetySession(owner).also {
                    checkProfileRecipient(it, owner, audience, copy)
                    if (copy.photo.isNotEmpty()) requireUntimedMediaCopy(it, audience)
                }
            } ?: return@mediaTransfer false
            val label = copy.label(owner)
            require(label.encodeToByteArray().size in 1..1024)
            val content = if (copy.photo.isEmpty()) {
                JSONObject().put("msgtype", "m.text").put("body", label)
            } else {
                // Fresh encryption and a separate upload for every recipient.
                val bytes = copy.photoBytes()
                val meta = attachmentMetadata("profile.jpg", "image/jpeg", bytes.size.toLong(), false, null)
                val upload = try { MatrixMediaUpload.seal(bytes) } finally { bytes.fill(0) }
                val url = try {
                    requireStandardAction(c, MAXIMUM_MEDIA_BLOCK)
                    withTimeoutOrNull(60_000) { c.client.uploadMedia("application/octet-stream", upload.bytes, null) }
                        ?: fail("Profile photo upload timed out.")
                } finally { upload.bytes.fill(0) }
                val file = upload.fileAt(url)
                check(MatrixMediaFile.parse(file, c.client.userIdServerName()) != null)
                mediaContent(meta, label, file)
            }
            content.put(PROFILE_SHARE_FIELD, true)
            operation(false, "Review the conversation and your saved profile before sharing again.") {
                if (connection !== c) fail("The signed-in account changed.")
                if (copy.photo.isNotEmpty()) requireUntimedMediaCopy(c, audience)
                val lifetime = if (copy.photo.isEmpty()) outgoingTextTimer(c, audience) else null
                val outgoing = lifetime?.let { timedTextContent(label, it).put(PROFILE_SHARE_FIELD, true) } ?: content
                checkProfileRecipient(c, owner, audience, copy)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                requireRoom(c, audience.id).use {
                    it.sendProtected(c, outgoing.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
                }
                true
            }
        }

    // The visible conversation is irrelevant to an Android notification. Keep it
    // untouched and never enqueue a background send for a future session.
    internal suspend fun sendQuickReply(target: QuickReplyTarget, text: String, stillActive: () -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            gate.withLock {
                val c = connection ?: return@withLock false
                val app = appContext as MessengerApplication
                fun allowed(): Boolean = primarySession && !closed && connection === c && erasure.permitsSessionAccess() &&
                    !maximumRestricted(target.account) &&
                    !app.emergency.phase().blocksMessenger && !app.emergency.lock.enabled &&
                    c.client.userId() == target.account && target.event in c.notifiedEvents &&
                    target.matches(state.value) && target.fresh(System.currentTimeMillis()) &&
                    c.safety.policy.allows(target.room, target.sender, target.event, target.sentAt) &&
                    c.safety.policy.incomingTimers.deadline(target.room, target.sentAt) == null &&
                    !timerRefreshPending(target.room) && c.safety.policy.sharedDeadline(target.room, target.sentAt) == null &&
                    chatPrivacy.enabled.value && chatPrivacy.quickRepliesAllowed(target.account, target.room) &&
                    chatPrivacy.messagesAllowedNow() &&
                    !chatPrivacy.isMuted(target.account, target.room) &&
                    chatPrivacy.textTimer(target.account, target.room) == ChatTimerChoice(null) && stillActive()
                if (!validQuickReplyText(text) || !allowed()) return@withLock false
                val current = state.value.rooms.singleOrNull { it.id == target.room } ?: return@withLock false
                if (sharedTextTimer(c, current)?.duration != null) return@withLock false
                requireRoom(c, target.room).use { room ->
                    // Do not act on a removed, edited, untrusted or unavailable message.
                    if (target.event.startsWith("\$sealed-")) {
                        val channel = c.automatic[target.room] ?: return@withLock false
                        val rows = channel.sealedRows(System.currentTimeMillis())
                        if (target.event in sealedRemovals(rows) || rows.none {
                            !it.own && it.peer == target.sender && it.id == target.event && it.at == target.sentAt &&
                                isOrdinaryDeliveryText(it.content)
                        } || rows.any { !it.own && it.peer == target.sender &&
                                it.content.optJSONObject("m.relates_to")?.opt("event_id") == target.event }) return@withLock false
                    } else room.timeline().use { timeline ->
                        val source = timeline.getEventTimelineItemByEventId(target.event)
                        try {
                            val kind = (source.content as? TimelineItemContent.MsgLike)?.content?.kind as? MsgLikeKind.Message
                            if (!source.isRemote || source.isOwn || source.sender != target.sender ||
                                source.timestamp.toLong() != target.sentAt || kind?.content?.isEdited != false ||
                                !automaticTimelineOrigin(c,source) ||
                                clearTimeline(c,current,source)?.let(::isOrdinaryDeliveryText) != true) return@withLock false
                        } finally { source.destroy() }
                    }
                    val relation = JSONObject().put("m.in_reply_to", JSONObject().put("event_id", target.event))
                    val content = JSONObject().put("msgtype", "m.text").put("body", text).put("m.relates_to", relation)
                    val info = roomSnapshot(c, room) ?: return@withLock false
                    if (!target.matches(info) || !hasJoinedPair(room) || room.latestEncryptionState() != EncryptionState.ENCRYPTED)
                        return@withLock false
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (!allowed()) return@withLock false
                    room.sendProtected(c, content.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
                    true
                }
            }
        }

    suspend fun sendMessage(text: String): Boolean = submitText(text, null, null, null)

    internal suspend fun sendWithPreview(owner: String, audience: MessengerRoom, text: String, preview: SitePreview) =
        submitText(text, preview, owner, audience)

    internal suspend fun sendReviewedText(owner: String, audience: MessengerRoom, text: String,
        replyTo: String?, preview: SitePreview?, review: TextTimerReview): Boolean =
        submitText(text, preview, owner, audience, review, replyTo)

    private suspend fun submitText(text: String, preview: SitePreview?, owner: String?, audience: MessengerRoom?,
        review: TextTimerReview? = null, replyTo: String? = null): Boolean =
        operation(false, "Could not queue that message. Check the conversation and connection.") {
            val c = requireConnection()
            val selected = opened ?: fail("Open a conversation first.")
            // Verification can complete while this timeline stays open. Check the current
            // selection here and the SDK snapshot again before handing off the message.
            val reviewed = if (maximumRestricted(c.client.userId())) {
                val latest = state.value.selectedRoom?.takeIf(selected::matches) ?: fail(MAXIMUM_CONTACT_BLOCK)
                requireMaximumDelivery(c, latest)
                latest
            } else selected.room
            if (text.isBlank() || !fitsTextOrCipherPackage(text)) {
                fail("Enter a message of at most 4,096 UTF-8 bytes.")
            }
            if ((preview != null || review != null) && (c.client.userId() != owner || audience == null ||
                    !selected.matches(audience) || (!selected.room.isGroup && !selected.room.selfNotes &&
                        !selected.room.sameVerifiedContact(audience))))
                fail("Review who can see this conversation before sending.")
            if (preview != null && (replyTo != null || !preview.validFor(text) || text.encodeToByteArray().size > MAX_TEXT_BYTES))
                fail("Check the link before sending.")
            val duration = if (messengerTransferName(text) == null) outgoingTextTimer(c, selected.room, review) else null
            if (duration != null && isLifeActivity(text)) fail("Activities require an ordinary message. Your timer stays on.")
            if (replyTo != null) {
                val relation = JSONObject().put("m.in_reply_to", JSONObject().put("event_id", replyTo))
                val content = duration?.let { timedTextContent(text, it) } ?: JSONObject().put("msgtype", "m.text").put("body", text)
                sendRelatedContent(selected.room.id, replyTo, content.put("m.relates_to", relation))
                return@operation true
            }
            if (duration != null) {
                requireMediaSend(c, selected)
                requireRoom(c, selected.room.id).use { room ->
                    room.sendProtected(c, timedTextContent(text, duration).toString(),
                        RequestConfigOverride(retryLimit = 0uL, timeout = null))
                }
                return@operation true
            }
            // Re-check the SDK's authoritative room and identity state at the send boundary.
            checkCanSend(c, selected)
            if (state.value.connection != MessengerConnection.Synced) fail("Connect before sending this message.")
            val content = JSONObject().put("msgtype", "m.text").put("body", text).addGroupMentions(selected.room, text)
            if (preview != null) content.put(SITE_PREVIEW_FIELD, preview.encode(text))
            requireRoom(c, selected.room.id).use { room ->
                val target = reviewed
                if (primarySession && !target.selfNotes && preview == null && text.encodeToByteArray().size <= MAX_TEXT_BYTES &&
                    messengerTransferName(text) == null && !legacyServerGroupFixture(c) &&
                    !sealedReadyForText(c,room,target,3_500L)) {
                    queueAfterSetup(c,target,text)
                    mutableState.update { it.copy(error = "Waiting for sealed delivery. The other phone needs to open the updated app. Cancel in Scheduled messages.") }
                    return@operation true
                }
                room.sendProtected(c,content.toString(),RequestConfigOverride(retryLimit = 0uL, timeout = null))
            }
            true
        }

    private suspend fun sealedReadyForText(c: Connection, room: Room, target: MessengerRoom, wait: Long): Boolean {
        val channel = readyAutomatic(c,room,target,wait) ?: return false
        if (legacyServerGroupFixture(c) || target.selfNotes) return true
        val peers = target.automaticPeers(channel.owner)
        if (peers.all { channel.sealedStatus(it).automaticReady }) return true
        val view = sealedSnapshot(c)
        sealedTrust(c,channel,peers,view)
        offerSealed(c,target,room,channel,peers,view)
        return peers.all { channel.sealedStatus(it).automaticReady }
    }

    // Reuse the encrypted outbox. Only ordinary untimed text can be held for
    // the initial connection. Setup never grants authority to send other data.
    private suspend fun queueAfterSetup(c: Connection, target: MessengerRoom, text: String) {
        check(primarySession && automaticActive(c) && opened?.matches(target) == true)
        checkCanSendTo(c,target,true)
        val audience = scheduledAudience(c,target) ?: fail("The recipients changed. Nothing was queued.")
        val choice = chatPrivacy.textTimer(c.client.userId(),target.id) ?: fail("Check the disappearing timer.")
        val shared = sharedTextTimer(c,target)
        if (choice.duration != null || shared?.duration != null) fail("The timer changed. Nothing was queued.")
        val disk = scheduledStorage(c)
        val saved = disk.read()
        if (saved.size >= SCHEDULE_LIMIT) fail("The queue is full. Review Scheduled messages.")
        val item = ScheduledText(java.util.UUID.randomUUID(),target.id,System.currentTimeMillis(),
            text,audience,null,0L,sharedTimerId = shared?.reference,waitingForEncryption = true)
        enqueueText(appContext,item)
        check(automaticActive(c) && opened?.matches(target) == true)
        disk.write(saved + item)
    }

    private fun scheduledStorage(c: Connection) = ScheduledStorage(appContext, sessionNamespace, c.storeId)

    internal suspend fun waitingForEncryption(owner: String, roomId: String): List<OutboxStatus> =
        withContext(Dispatchers.IO) {
            gate.withLock {
                val c = connection ?: return@withLock emptyList()
                if (!primarySession || closed || !c.recoveryConfirmed || !erasure.permitsSessionAccess() ||
                    state.value.userId != owner || state.value.recovery != MessengerRecovery.Ready ||
                    state.value.selectedRoomId != roomId || c.client.userId() != owner) return@withLock emptyList()
                scheduledStorage(c).read().filter { it.room == roomId && it.waitingForEncryption }.map { it.status }
            }
        }

    internal suspend fun scheduledTexts(owner: String): List<ScheduledText>? =
        operation(null, "Could not read the scheduled messages on this phone.") {
            val c = requireConnection()
            check(c.client.userId() == owner)
            scheduledStorage(c).read().sortedBy { it.whenMillis }
        }

    internal suspend fun cancelScheduled(owner: String, expected: ScheduledText): Boolean =
        operation(false, "Could not cancel that scheduled message.") {
            val c = requireConnection()
            check(c.client.userId() == owner)
            val store = scheduledStorage(c)
            val items = store.read()
            if (expected !in items) fail("The scheduled message changed. Check this conversation.")
            // Delete the authority to send before cancellation. A running worker also takes this gate.
            store.write(items - expected)
            runCatching { androidx.work.WorkManager.getInstance(appContext).cancelWorkById(expected.id) }
            true
        }

    internal suspend fun rescheduleText(owner: String, expected: ScheduledText, whenMillis: Long): Boolean =
        operation(false, "Could not change the scheduled time. Check the queue before trying again.") {
            val c = requireConnection()
            check(primarySession && c.client.userId() == owner)
            val store = scheduledStorage(c)
            // This is a local time change only. The worker revalidates the original recipient
            // keys and both timers at delivery. Never take a replacement audience from the UI.
            if (!replaceScheduledTime(store.read(), expected, whenMillis, System.currentTimeMillis(),
                    enqueue = { enqueueText(appContext, it) }, save = store::write)) return@operation false
            runCatching { androidx.work.WorkManager.getInstance(appContext).cancelWorkById(expected.id) }
            true
        }

    internal suspend fun scheduleText(owner: String, room: MessengerRoom, text: String,
        whenMillis: Long, expiry: ChatExpiry?): Boolean =
        saveScheduledText(owner, room, text, whenMillis, expiry, null)

    internal suspend fun scheduleReviewedText(owner: String, room: MessengerRoom, text: String,
        whenMillis: Long, review: TextTimerReview): Boolean =
        saveScheduledText(owner, room, text, whenMillis, null, review)

    private suspend fun saveScheduledText(owner: String, room: MessengerRoom, text: String,
        whenMillis: Long, expiry: ChatExpiry?, review: TextTimerReview?): Boolean =
        operation(false, "Could not save this scheduled message.") {
            val c = requireConnection()
            check(primarySession && c.client.userId() == owner && opened?.matches(room) == true)
            requireMaximumDelivery(c, room)
            if (text.isBlank() || text.encodeToByteArray().size > MAX_TEXT_BYTES || messengerTransferName(text) != null)
                fail("Write a text message of up to 4,096 bytes.")
            if (whenMillis <= System.currentTimeMillis()) fail("Choose a future date and time.")
            if (state.value.connection != MessengerConnection.Synced) fail("Reconnect before scheduling this message.")
            checkCanSendTo(c, room, requireJoinedPeer = true)
            val recipients = scheduledAudience(c, room) ?: fail("Wait for all recipients to join and verify them first.")
            val default = chatPrivacy.textTimer(owner, room.id) ?: fail("Check the disappearing message timer.")
            val store = scheduledStorage(c)
            val existing = store.read()
            if (existing.size >= SCHEDULE_LIMIT) fail("Clear some scheduled messages before adding another.")
            val shared = sharedTextTimer(c, room)
            val selected = if (review == null) earlierTextTimer(expiry, earlierTextTimer(default.duration, shared?.duration))
                else checkedDuration(review, default, shared?.duration)
            val item = ScheduledText(java.util.UUID.randomUUID(), room.id, whenMillis, text, recipients,
                selected, default.duration?.millis ?: 0L, sharedTimerId = shared?.reference)
            // A crash before the write leaves an inert job. No saved message can be orphaned before enqueue.
            enqueueText(appContext, item)
            store.write(existing + item)
            true
        }

    private suspend fun scheduledAudience(c: Connection, room: MessengerRoom): String? {
        if (room.membership != MessengerMembership.Joined || !room.encrypted || !room.peerVerified) return null
        val me = c.client.userId()
        if (maximumDelivery(me).block(me, room) != null) return null
        val recipients = if (room.isGroup) {
            if (!room.canReadHistory || room.members.any { !it.verified || it.membership != MessengerMembership.Joined })
                return null
            room.members.map { it.userId }.filter { it != me }.sorted()
        } else if (room.selfNotes) listOf(me) else listOf(room.peerId ?: return null)
        if (recipients.isEmpty()) return null
        val keys = org.json.JSONArray().put(me).put(room.id)
        if (room.isGroup) keys.put(room.members.single { it.userId == me }.membershipEvent ?: return null)
        c.client.encryption().use { encryption ->
            for (id in recipients) {
                val key = encryption.userIdentity(id, false)?.use { identity ->
                    if (if (id == me) identity.isVerified() && !identity.hasVerificationViolation()
                        else automaticIdentityAccepted(identity, verifiedOnly =
                            requireSas(c, encryption, id, identity.masterKey()))) identity.masterKey() else null
                } ?: return null
                keys.put(id).put(key)
                if (room.isGroup) keys.put(room.members.single { it.userId == id }.membershipEvent ?: return null)
            }
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(keys.toString().encodeToByteArray())
        return android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP)
    }

    /** Disconnection may retry before any side effect. Once an attempt is committed, never
     * resend automatically if Android stops the worker or the server reply is lost. */
    internal suspend fun deliverScheduled(id: java.util.UUID): Boolean = withContext(Dispatchers.IO) {
        val active = gate.withLock {
            if (closed || !primarySession || !erasure.permitsSessionAccess()) return@withContext true
            if (connection == null) {
                val saved = sessionStore.read() ?: return@withContext true
                try {
                    if (ScheduledStorage(appContext, sessionNamespace, saved.storeId).read().none { it.id == id })
                        return@withContext true
                    connect(saved)
                } finally { saved.storeKey.fill(0) }
            }
            requireSessionConnection()
        }
        withTimeoutOrNull(25_000) {
            state.first { it.recovery == MessengerRecovery.Ready && it.connection == MessengerConnection.Synced }
        } ?: return@withContext false
        gate.withLock {
            if (closed || connection !== active || !erasure.permitsSessionAccess()) return@withLock true
            if (state.value.connection != MessengerConnection.Synced || state.value.recovery != MessengerRecovery.Ready)
                return@withLock false
            val store = scheduledStorage(active)
            val items = store.read()
            val item = items.firstOrNull { it.id == id } ?: return@withLock true
            if (item.status != OutboxStatus.Pending) return@withLock true
            val current = active.client.getRoom(item.room)?.use { roomSnapshot(active, it) }
            val allowed = current != null && item.audience == scheduledAudience(active, current)
            val timer = chatPrivacy.textTimer(active.client.userId(), item.room)?.let { it.duration?.millis ?: 0L }
            fun mark(status: OutboxStatus) = store.write(items.map { if (it.id == id) it.copy(status = status) else it })
            val shared = try { if (current != null && allowed) sharedTextTimer(active, current) else null }
                catch (_: MessengerFailure) { mark(OutboxStatus.Held); return@withLock true }
            when (item.action(System.currentTimeMillis(), allowed, timer, shared?.reference)) {
                ScheduleAction.Stop -> return@withLock true
                ScheduleAction.Wait -> return@withLock false
                ScheduleAction.Hold -> { mark(OutboxStatus.Held); return@withLock true }
                ScheduleAction.Send -> Unit
            }
            try {
                checkCanSendTo(active, requireNotNull(current), requireJoinedPeer = true)
            } catch (_: MessengerFailure) {
                mark(OutboxStatus.Held)
                return@withLock true
            }
            val content = item.expiry?.let { timedTextContent(item.body, it) }
                ?: JSONObject().put("msgtype", "m.text").put("body", item.body)
            requireRoom(active, item.room).use { room ->
                // Setup exchanges carry no user message and are safe to repeat.
                // Commit the one-shot attempt only after all recipients are ready.
                if (!sealedReadyForText(active,room,requireNotNull(current),4_000L)) return@withLock false
                val latest = roomSnapshot(active,room)
                val latestDefault = chatPrivacy.textTimer(active.client.userId(),item.room)?.let { it.duration?.millis ?: 0L }
                if (latest == null || !sameRoomRoster(current,latest) ||
                    item.action(System.currentTimeMillis(),scheduledAudience(active,latest) == item.audience,
                        latestDefault,sharedTextTimer(active,latest)?.reference) != ScheduleAction.Send) {
                    mark(OutboxStatus.Held)
                    return@withLock true
                }
                room.sendProtected(active, content.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null)) { ready ->
                    // A directory refresh or an encrypted upload may fail before posting.
                    // Keep those failures retryable. Commit just before the single room send.
                    check(sameRoomRoster(latest,ready) && latest.contactKeyRevision == ready.contactKeyRevision)
                    check(erasure.permitsSessionAccess())
                    mark(OutboxStatus.Unconfirmed)
                }
            }
            store.write(items.filterNot { it.id == id })
            true
        }
    }

    internal suspend fun sendLocation(account: String, audience: MessengerRoom, fix: MessengerLocationFix): String? =
        operation(null, "Could not share this location.") {
            val c = requireConnection()
            val slot = opened?.takeIf { it.ownUserId == account && it.room.sameLocationAudience(audience) }
                ?: fail("The recipients changed. Open the conversation and confirm again.")
            if (state.value.connection != MessengerConnection.Synced) fail("Connect before sharing a location.")
            val shared = sharedTextTimer(c, slot.room)?.duration
            checkCanSend(c, slot, requireJoinedPeer = true)
            if (!appContext.permitsLocationFix(fix)) fail("Check Android location permission and find your location again.")
            if (!fix.fresh(android.os.SystemClock.elapsedRealtime())) fail("Find a recent location before sharing.")
            requireRoom(c, audience.id).use { room ->
                val content = shared?.let { timedLocationContent(fix.point, it) } ?: fix.point.content()
                room.sendProtected(c, content.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
            }
        }

    suspend fun sendReply(roomId: String, messageId: String, text: String): Boolean =
        operation(false, "Could not send this reply.") {
            if (text.isBlank() || !fitsTextOrCipherPackage(text)) fail("Choose a short reply or valid V Cipher package.")
            val relation = JSONObject().put("m.in_reply_to", JSONObject().put("event_id", messageId))
            val slot = opened?.takeIf { it.room.id == roomId } ?: fail("Open the conversation first.")
            val duration = if (messengerTransferName(text) == null) outgoingTextTimer(requireConnection(), slot.room) else null
            val content = duration?.let { timedTextContent(text, it) } ?: JSONObject().put("msgtype", "m.text").put("body", text)
            sendRelatedContent(roomId, messageId, content.put("m.relates_to", relation))
            true
        }

    internal suspend fun sendTimedText(roomId: String, text: String, expiry: ChatExpiry, replyTo: String? = null): Boolean =
        operation(false, "Could not send this disappearing message.") {
            if (text.isBlank() || text.encodeToByteArray().size > MAX_TEXT_BYTES) fail("Enter a message of at most 4,096 UTF-8 bytes.")
            val c = requireConnection()
            val slot = opened?.takeIf { it.room.id == roomId } ?: fail("Open the conversation first.")
            val duration = earlierTextTimer(expiry, outgoingTextTimer(c, slot.room))
            val content = timedTextContent(text, requireNotNull(duration))
            if (replyTo != null) {
                content.put("m.relates_to", JSONObject().put("m.in_reply_to", JSONObject().put("event_id", replyTo)))
                sendRelatedContent(roomId, replyTo, content)
            } else {
                requireMediaSend(c, slot)
                requireRoom(c, roomId).use { it.sendProtected(c, content.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null)) }
            }
            true
        }

    suspend fun editText(roomId: String, messageId: String, text: String): Boolean =
        operation(false, "Could not edit this message.") {
            val original = state.value.messages.firstOrNull { it.id == messageId }
            if (original?.canEdit() != true || !original.automaticProtected || text.isBlank() || text.encodeToByteArray().size > MAX_TEXT_BYTES ||
                messengerTransferName(text) != null) fail("Choose one of your delivered text messages.")
            val replacement = JSONObject().put("msgtype", "m.text").put("body", text)
            val edit = JSONObject().put("msgtype", "m.text").put("body", "* $text").put("m.new_content", replacement)
                .put("m.relates_to", JSONObject().put("rel_type", "m.replace").put("event_id", messageId))
            sendRelatedContent(roomId, messageId, edit)
            true
        }

    internal fun refreshTimedMessages() {
        val slot = opened ?: return
        synchronized(slot) {
            if (slot.closed || (slot.nextExpiry ?: Long.MAX_VALUE) > System.currentTimeMillis()) return
            val refreshed = visibleMessages(slot)
            mutableState.update { if (it.selectedRoomId == slot.room.id) it.copy(messages = refreshed) else it }
        }
    }

    suspend fun loadEarlierMessages(roomId: String): Boolean =
        searchEarlierMessages(roomId, extended = false) == EarlierSearchResult.More

    internal suspend fun searchEarlierMessages(roomId: String, extended: Boolean): EarlierSearchResult =
        operation(EarlierSearchResult.Retry, "Could not load earlier messages. Check the connection and try again.") {
            val slot = opened?.takeIf { it.room.id == roomId } ?: return@operation EarlierSearchResult.Retry
            val c = requireConnection()
            fun allowed(): Boolean {
                val current = state.value
                val chat = current.selectedRoom ?: return false
                if (closed || connection !== c || opened !== slot || !erasure.permitsSessionAccess() ||
                    current.userId != slot.ownUserId || chat.id != roomId) return false
                return !extended || (c.blocksReady && c.recoveryConfirmed && slot.matches(chat) &&
                    current.recovery == MessengerRecovery.Ready && current.connection != MessengerConnection.SignedOut &&
                    c.safety.policy.visibleRoom(chat)?.inboxReadable(slot.ownUserId, current.verification?.userId) == true)
            }
            if (!allowed()) return@operation EarlierSearchResult.Retry
            fun available() = slot.items.count { entry ->
                entry?.visible == true && with(entry.message) {
                    c.safety.policy.allows(roomId, sender, id, timestampMillis)
                }
            }
            val plan = synchronized(slot) { earlierSearchPlan(slot.visibleLimit, available(), slot.reachedStart, extended) }
            val reachedStart = if (plan.request == 0) slot.reachedStart else withTimeoutOrNull(20_000L) {
                slot.timeline.paginateBackwards(plan.request.toUShort())
            } ?: fail("Could not load earlier messages. Check the connection and try again.")
            if (!allowed()) return@operation EarlierSearchResult.Retry
            synchronized(slot) {
                if (slot.closed) return@synchronized EarlierSearchResult.Retry
                slot.reachedStart = reachedStart
                slot.visibleLimit = plan.displayLimit
                val rendered = visibleMessages(slot)
                mutableState.update { if (it.selectedRoomId == roomId) it.copy(messages = rendered) else it }
                earlierSearchResult(slot.visibleLimit, available(), slot.reachedStart)
            }
        }

    private class ForwardPlan(val connection: Connection, val slot: OpenTimeline, val room: MessengerRoom,
        val mediaLimit: SharedMediaLimit?)

    suspend fun forwardMessage(roomId: String, messageId: String, destinationId: String): Boolean {
        val message = state.value.messages.firstOrNull { it.id == messageId && it.canForward() } ?: return false
        val source = message.attachment
        val data = if (source != null) readAttachment(roomId, messageId) ?: return false else null
        var cleaned: MessengerMediaDraft? = null
        return try {
            mediaTransfer(false, "Could not forward this message. Check both conversations and try again.") {
                // Received files were prepared by a different sender. Apply our photo policy again.
                val photo = if (source != null && data != null) privatePhotoDraft(source.name, source.mimeType, data) else null
                cleaned = photo
                val attachment = if (photo != null) attachmentMetadata(photo.name, photo.mime, photo.bytes.size.toLong(), false, null) else source
                val target = operation<ForwardPlan?>(null, "Verify the recipient before forwarding.") {
                    val c = requireConnection()
                    val slot = opened?.takeIf { it.room.id == roomId } ?: fail("Open the original conversation.")
                    requireMediaSend(c, slot)
                    if (state.value.messages.none { it == message && it.canForward() }) fail("The original message changed.")
                    val info = requireRoom(c, destinationId).use { room -> roomSnapshot(c, room) }
                        ?.takeIf { it.isForwardDestination(roomId) } ?: fail("Choose another verified conversation.")
                    checkCanSendTo(c, info, requireJoinedPeer = true)
                    val limit = if (attachment == null) null else SharedMediaLimit.beforeUpload(
                        info.id, attachment, false, null, sharedTextTimer(c, info)?.duration)
                        ?: fail("This file cannot disappear in the destination chat.")
                    ForwardPlan(c, slot, info, limit)
                } ?: return@mediaTransfer false
                val c = target.connection
                val slot = target.slot
                val destination = target.room
                if (attachment != null && target.mediaLimit?.duration != null && attachment.kind == MessengerAttachmentKind.File)
                    require(privateDocumentReady(attachment, requireNotNull(data), null))
                val content = if (data != null && attachment != null) {
                    val upload = MatrixMediaUpload.seal(photo?.bytes ?: data)
                    val url = try {
                        requireStandardAction(c, MAXIMUM_MEDIA_BLOCK)
                        withTimeoutOrNull(120_000) { c.client.uploadMedia("application/octet-stream", upload.bytes, null) }
                            ?: fail("Attachment upload timed out.")
                    } finally { upload.bytes.fill(0) }
                    mediaContent(attachment, message.text, upload.fileAt(url))
                } else JSONObject().put("msgtype", "m.text").put("body", message.text)
                content.put(FORWARDED_FIELD, true)
                operation(false, "The conversation changed. Please verify the recipient.") {
                    if (connection !== c || opened !== slot || state.value.messages.none { it == message && it.canForward() })
                        fail("The original conversation changed.")
                    requireMediaSend(c, slot)
                    val duration = if (attachment == null) outgoingTextTimer(c, destination) else {
                        val limit = target.mediaLimit?.recheck(destination.id, sharedTextTimer(c, destination)?.duration)
                            ?: fail("The shared timer changed. Review the attachment again.")
                        limit.duration
                    }
                    val outgoing = when {
                        duration == null -> content
                        attachment == null -> timedTextContent(message.text, duration).put(FORWARDED_FIELD, true)
                        else -> timedMediaContent(attachment, message.text, content.getJSONObject("file"), duration,
                            c.client.userIdServerName(), forwarded = true)
                    }
                    checkCanSendTo(c, destination, requireJoinedPeer = true)
                    if ((!slot.room.selfNotes && timerRefreshPending(roomId)) ||
                        state.value.messages.none { it == message && it.canForward() })
                        fail("The original message changed.")
                    requireRoom(c, destination.id).use { room ->
                        val retries = if (attachment == null) 0uL else MEDIA_EVENT_RETRY_LIMIT
                        room.sendProtected(c, outgoing.toString(), RequestConfigOverride(retryLimit = retries, timeout = null))
                    }
                    true
                }
            }
        } finally { cleaned?.bytes?.fill(0); data?.fill(0) }
    }

    internal suspend fun createPoll(roomId: String, draft: MessengerPoll): String? =
        operation(null, "Could not send this group poll.") {
            val poll = newMessengerPoll(draft.question, draft.choices, draft.multiple)
                ?: fail("Enter a question and 2–12 different options.")
            sendPollContent(roomId, poll.toStartContent())
        }

    internal suspend fun voteInPoll(roomId: String, eventId: String, selection: List<Int>): String? =
        operation(null, "Could not update your vote.") {
            val poll = state.value.messages.firstOrNull { it.id == eventId && validPollEventId(it.id) }?.poll
                ?: fail("Open a delivered poll in this group.")
            if (poll.closed) fail("This poll has ended.")
            if (!poll.accepts(selection)) fail("Choose valid options in this poll.")
            sendPollContent(roomId, MessengerPollVote(eventId, selection.sorted()).toVoteContent())
        }

    internal suspend fun endPoll(roomId: String, eventId: String): Boolean =
        operation(false, "Could not end this poll.") {
            val owner = requireConnection().client.userId()
            if (state.value.messages.none { it.id == eventId && it.sender == owner && it.own && it.poll?.closed == false })
                fail("Choose an open poll you created.")
            sendPollContent(roomId, pollEndContent(eventId))
            true
        }

    internal suspend fun pinMessage(roomId: String, eventId: String, active: Boolean, duration: Long = 0L): Boolean =
        operation(false, "Could not update this pin.") {
            val message = state.value.messages.firstOrNull { it.id == eventId && it.canPinMessage() }
                ?: fail("Choose a delivered message to pin.")
            if (message.messagePinned == active) return@operation true
            sendRelatedContent(roomId, eventId, MessagePin(eventId, active, duration).content())
            true
        }

    private suspend fun sendPollContent(roomId: String, content: JSONObject): String {
        val c = requireConnection()
        val slot = opened?.takeIf { it.room.id == roomId && it.room.isGroup } ?: fail("Open a private group to use polls.")
        if (state.value.connection != MessengerConnection.Synced) fail("Connect before sending a poll or vote.")
        if (slot.ownUserId !in slot.pollVoters) fail("Verify this group before voting.")
        val shared = sharedTextTimer(c, slot.room)?.duration
        val poll = readPollStart(content)
        val outgoing = if (poll != null && shared != null) timedPollContent(poll, shared) else content
        checkCanSend(c, slot, requireJoinedPeer = true)
        return requireRoom(c, roomId).use { room ->
            val target = readPollVote(content)?.target ?: readPollEnd(content)
            if (target != null && state.value.messages.none {
                    it.id == target && it.poll?.closed == false && it.isReplyTargetAt(System.currentTimeMillis())
                }) fail("This poll is no longer available.")
            // Put the ballot and target together inside the encrypted content. Do not queue votes for a later roster.
            room.sendProtected(c, outgoing.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
        }
    }

    suspend fun setReaction(roomId: String, messageId: String, emoji: String, active: Boolean): Boolean =
        operation(false, "Could not update that reaction.") {
            if (!validChatReaction(emoji)) fail("Choose a supported reaction.")
            // The pinned SDK intentionally sends standard m.reaction in clear. Keep the emoji, target
            // and removal inside an ordinary Megolm-encrypted event, with an interoperable text fallback.
            val reaction = JSONObject().put("event_id", messageId).put("key", emoji).put("active", active)
            sendRelatedContent(roomId, messageId, JSONObject().put("msgtype", "m.text").put("body", REACTION_FALLBACK)
                .put(REACTION_FIELD, reaction))
            true
        }

    private suspend fun sendRelatedContent(roomId: String, messageId: String, content: JSONObject) {
        val c = requireConnection()
        val slot = opened?.takeIf { it.room.id == roomId } ?: fail("Open the conversation first.")
        fun available() = state.value.messages.any {
            it.id == messageId && it.isReplyTargetAt(System.currentTimeMillis()) &&
                (it.delivery == MessengerDelivery.Received || it.delivery == MessengerDelivery.Sent)
        }
        if (!available()) fail("Choose a delivered message in this conversation.")
        requireMediaSend(c, slot)
        requireRoom(c, roomId).use { room ->
            if (!available()) fail("This message is no longer available.")
            room.sendProtected(c, content.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
        }
    }

    @JvmOverloads
    suspend fun checkCallPeer(roomId: String, peerId: String, refreshSavedCode: Boolean = false): Boolean =
        operation(false, "Verify this contact and reconnect before calling.") {
            requireCallRoom(requireConnection(), roomId, peerId, refreshSavedCode)
            true
        }

    private suspend fun requireCallRoom(c: Connection, roomId: String, peerId: String, refreshSavedCode: Boolean = false) {
        if (state.value.connection != MessengerConnection.Synced || !isOtherLocalUser(c, peerId)) {
            fail("Connect and check the contact’s keys before calling.")
        }
        requireRoom(c, roomId).use { room ->
            val info = roomSnapshot(c, room)
            if (info == null || !info.permitsVerifiedDirectCall(roomId, peerId) || !hasJoinedPair(room) ||
                room.latestEncryptionState() != EncryptionState.ENCRYPTED) fail("Check the contact’s keys before calling.")
            requireMaximumDelivery(c, info)
            // Starting and answering from Calls can bypass opening the conversation.
            // Recheck an opted-in comparison once at setup, never on every relay poll.
            if (refreshSavedCode && info.contactComparison == ContactComparison.Same) {
                val checked = queryContactCode(c, peerId)
                val fresh = roomSnapshot(c, room)
                if (checked == null || fresh == null || !fresh.permitsVerifiedDirectCall(roomId, peerId) ||
                    fresh.contactComparison != ContactComparison.Same || fresh.contactKeyRevision != info.contactKeyRevision ||
                    state.value.connection != MessengerConnection.Synced || !hasJoinedPair(room) ||
                    room.latestEncryptionState() != EncryptionState.ENCRYPTED || !erasure.permitsSessionAccess())
                    fail("Open the conversation and check the saved contact code before calling.")
                requireMaximumDelivery(c, fresh)
            }
        }
    }

    private suspend fun discoverCallServices(c: Connection, origin: String): CheckedCallServices {
        val http = MessengerCallHttp(appContext, c.client.userId(), sessionNamespace, group = true)
        return checkedCallServices(http.post("capabilities", JSONObject()), origin, legacyConferenceFixture) {
            val route = c.client.discoverRtcTransports()?.singleOrNull() as? org.matrix.rustcomponents.sdk.RtcTransport.LiveKit
            route?.let { ConferenceTransport(it.url, it.serviceUrl) }
        }
    }

    private suspend fun discoverConference(c: Connection, origin: String) = discoverCallServices(c, origin).conference

    // Use the same authenticated endpoint check in Calls, link review and the
    // group itself. Do not hold the repository gate while waiting for discovery.
    internal suspend fun callServices(owner: String): CallServices = withContext(Dispatchers.IO) {
        fun sessionReady() = !closed && erasure.permitsSessionAccess() && state.value.userId == owner &&
            state.value.recovery == MessengerRecovery.Ready && state.value.connection == MessengerConnection.Synced
        val c = gate.withLock { connection?.takeIf { sessionReady() && it.client.userId() == owner } }
            ?: return@withContext CallServices.Unreachable
        val available = try {
            discoverCallServices(c, auth.checkedBaseUrl(c.client.session().homeserverUrl)).available
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { CallServices.Unreachable }
        gate.withLock {
            if (connection === c && sessionReady()) available else CallServices.Unreachable
        }
    }

    internal suspend fun conferenceAvailability(roomId: String): ConferenceAvailability? = withContext(Dispatchers.IO) {
        val current = gate.withLock {
            val c = connection ?: return@withLock null
            if (maximumRestricted(c.client.userId())) return@withLock null
            if (closed || !erasure.permitsSessionAccess() || !state.value.permitsConference(roomId)) return@withLock null
            c to auth.checkedBaseUrl(c.client.session().homeserverUrl)
        } ?: return@withContext null
        val (c, origin) = current
        val service = discoverConference(c, origin) ?: return@withContext null
        gate.withLock {
            if (connection !== c || closed || !erasure.permitsSessionAccess() || !state.value.permitsConference(roomId)) return@withLock null
            if (service.volatileMembership) return@withLock ConferenceAvailability(service, null, false)
            if (!legacyConferenceFixture || !service.permittedForSession()) return@withLock null
            requireRoom(c, roomId).use { room ->
                val power = room.stateEvents(StateEventType.RoomPowerLevels).singleOrNull { it.stateKey.isEmpty() }
                    ?: return@withLock null
                if (ordinaryMembersCanCall(JSONObject(power.contentJson))) ConferenceAvailability(service, null, false)
                else {
                    val create = room.stateEvents(StateEventType.RoomCreate).singleOrNull { it.stateKey.isEmpty() }
                    val mayEnable = create?.sender == c.client.userId()
                    ConferenceAvailability(service, power.eventId ?: return@withLock null, mayEnable)
                }
            }
        }
    }

    internal suspend fun enableConference(roomId: String, expected: ConferenceAvailability): Boolean = withContext(Dispatchers.IO) {
        if (!legacyConferenceFixture || expected.service.volatileMembership || !expected.service.permittedForSession()) return@withContext false
        if (expected.powerEvent == null || !expected.mayEnable || conferenceAvailability(roomId) != expected) return@withContext false
        val self = state.value.userId ?: return@withContext false
        MessengerCallHttp(appContext, self, sessionNamespace, group = true).enableConference(roomId, expected.powerEvent)
            .optString("eventId").startsWith("$")
    }

    // Pending invitations suppress the ordinary call-link revisions. Include their
    // current state events in this check as well, without enabling links or seats.
    private suspend fun conferenceRevisions(room: Room, snapshot: MessengerRoom): Map<String, String> {
        val events = room.stateEvents(StateEventType.RoomMember)
        checkNotNull(checkedGroupProfileJoins(snapshot.members, events))
        val ids = snapshot.members.mapTo(hashSetOf()) { it.userId }
        return events.filter { it.stateKey in ids }.associate { it.stateKey to checkNotNull(it.eventId) }
    }

    internal fun conferenceReviewCurrent(review: ConferenceReview): Boolean {
        val c = connection ?: return false
        return !maximumRestricted(review.owner) && !c.authRejected && review.current(c.conferenceSession, state.value)
    }

    internal suspend fun reviewConference(owner: String, displayed: MessengerRoom): ConferenceReview =
        withContext(Dispatchers.IO) {
            gate.withLock {
                val c = safetySession(owner)
                requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
                check(!closed && c.blocksReady && c.recoveryConfirmed && !c.authRejected &&
                    erasure.permitsSessionAccess() && state.value.permitsConference(displayed.id))
                requireRoom(c, displayed.id).use { room ->
                    val snapshot = checkNotNull(roomSnapshot(c, room))
                    val events = conferenceRevisions(room, snapshot)
                    val review = checkNotNull(ConferenceReview.capture(c.conferenceSession, owner, displayed, events))
                    check(review.confirmed(snapshot, events) && conferenceReviewCurrent(review))
                    review
                }
            }
        }

    internal suspend fun openConference(roomId: String, service: ConferenceService, video: Boolean,
        review: ConferenceReview): MessengerConferenceSession =
        withContext(Dispatchers.IO) {
            // Pin the same protocol and endpoints the caller approved, even
            // if discovery changed while Android was asking for permissions.
            require(review.roomId == roomId && conferenceReviewCurrent(review))
            require(service.permittedForSession() && service.volatileMembership == !legacyConferenceFixture)
            require(conferenceAvailability(roomId) == ConferenceAvailability(service, null, false))
            gate.withLock {
                val c = requireConnection()
                check(!closed && c.blocksReady && c.recoveryConfirmed && erasure.permitsSessionAccess() &&
                    c.client.userId() == review.owner && conferenceReviewCurrent(review))
                val room = requireRoom(c, roomId)
                try {
                    val snapshot = requireNotNull(roomSnapshot(c, room))
                    check(snapshot.canUseConference() && room.latestEncryptionState() == EncryptionState.ENCRYPTED)
                    val self = c.client.userId()
                    val http = MessengerCallHttp(appContext, self, sessionNamespace, group = true)
                    check(review.confirmed(snapshot, conferenceRevisions(room, snapshot)) &&
                        conferenceReviewCurrent(review) && erasure.permitsSessionAccess())
                    val joined = snapshot.automaticPeers(self)
                    val keyChannel = bindAutomatic(c,snapshot,joined,true)
                    if (!keyChannel.ready(joined)) {
                        recoverAutomatic(c,room,keyChannel,joined)
                        advanceAutomatic(c,snapshot,room,keyChannel,joined)
                    }
                    MessengerConferenceSession.open(c.client, room, service, video, !service.volatileMembership && snapshot.hasConferenceCall,
                        lease = { withContext(Dispatchers.IO) { http.conferenceDevices(roomId) } },
                        protection = conferenceProtection(c,snapshot,keyChannel),
                        current = { !maximumRestricted(self) && connection === c && !c.authRejected && state.value.userId == self && state.value.permitsConference(roomId) })
                } catch (failure: Throwable) {
                    room.close()
                    throw failure
                }
            }
        }

    /** Read the SDK's complete current roster under the same session guard used for messaging. */
    suspend fun checkedGroupCallRoom(roomId: String): MessengerRoom? = withContext(Dispatchers.IO) {
        gate.withLock {
            if (closed || !erasure.permitsSessionAccess() || state.value.recovery != MessengerRecovery.Ready) return@withLock null
            val c = connection ?: return@withLock null
            try {
                c.client.getRoom(roomId)?.use { currentGroupCallRoom(c, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: ClientException) {
                null
            }
        }
    }

    private suspend fun currentGroupCallRoom(c: Connection, room: Room): MessengerRoom? {
        if (maximumRestricted(c.client.userId())) return null
        if (state.value.connection != MessengerConnection.Synced || !c.client.encryption().use { it.recoveryIsUsable() } ||
            room.latestEncryptionState() != EncryptionState.ENCRYPTED) return null
        return roomSnapshot(c, room)?.takeIf { snapshot ->
            snapshot.isGroup && snapshot.encrypted && snapshot.peerVerified && snapshot.canReadHistory &&
                snapshot.membership == MessengerMembership.Joined && snapshot.members.size == 3 &&
                snapshot.members.all { it.verified && it.membership == MessengerMembership.Joined && it.membershipEvent != null }
        }
    }

    suspend fun sendGroupCallEvent(event: MessengerGroupCallEvent): Boolean =
        operation(false, "Could not send the group call update. Check the room and try again.") {
            val c = requireConnection()
            requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
            val self = c.client.userId()
            if (event.sender != self || (!event.isInvitation && event.deviceId != c.client.deviceId())) return@operation false
            requireRoom(c, event.call.roomId).use { room ->
                val current = currentGroupCallRoom(c, room) ?: return@operation false
                val content = event.toGroupCallContent()
                if (parseMessengerGroupCallEvent(JSONObject(content), current, self) != event) return@operation false
                room.sendProtected(c, content, RequestConfigOverride(retryLimit = 0uL, timeout = null))
            }
            true
        }

    suspend fun sendCallInvite(roomId: String, invite: MessengerCallInvite): Boolean =
        operation(false, "Could not send the call invitation.") {
            val c = requireConnection()
            requireCallRoom(c, roomId, invite.callee)
            if (!invite.isCurrent(roomId, c.client.userId(), invite.callee)) fail("This call invitation has expired.")
            requireRoom(c, roomId).use { room ->
                room.sendProtected(c, invite.toCallContent(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
            }
            true
        }

    // A profile photo has separate controls. Never silently strip them or send a permanent copy.
    private suspend fun requireUntimedMediaCopy(c: Connection, destination: MessengerRoom) {
        if (state.value.connection != MessengerConnection.Synced ||
            sharedTextTimer(c, destination)?.duration != null)
            fail("Check the shared timer. Send the file as a new attachment in that chat.")
    }

    /** Upload only ciphertext outside the repository lock. The decryption key leaves this device
     * in the encrypted room event after a second check of the exact room, roster and session. */
    internal suspend fun sendAttachment(
        roomId: String, name: String, mimeType: String, bytes: ByteArray,
        voiceNote: Boolean = false, durationMillis: Long? = null, caption: String = "", viewOnce: Boolean = false,
        expectedPeer: String? = null, expectedOwner: String? = null,
        separateCopy: MessengerRoom? = null, expectedAudience: MessengerRoom? = null,
        mediaExpiry: ChatExpiry? = null,
    ): Boolean = mediaTransfer(false, "Could not send the attachment. Check its size and your connection.") {
        val meta = attachmentMetadata(name, mimeType, bytes.size.toLong(), voiceNote, durationMillis)
        require(caption.encodeToByteArray().size <= 1024)
        require(!viewOnce || (meta.allowsViewOnce() && caption.isEmpty()))
        val target = operation<Triple<Connection, OpenTimeline, SharedMediaLimit>?>(
            null, "Verify the conversation before attaching a file.") {
            val c = requireConnection()
            val slot = opened?.takeIf { it.room.id == roomId } ?: fail("Open the conversation first.")
            require(!viewOnce || !slot.room.selfNotes)
            if (expectedAudience != null) {
                check(expectedOwner == c.client.userId() && expectedPeer == null && separateCopy == null &&
                    sameRoomRoster(expectedAudience, slot.room) &&
                    (slot.room.isGroup || slot.room.selfNotes || expectedAudience.sameVerifiedContact(slot.room)))
            } else if (expectedOwner != null) check(c.client.userId() == expectedOwner && expectedPeer != null &&
                !slot.room.isGroup && slot.room.peerId == expectedPeer)
            requireMediaSend(c, slot)
            if (separateCopy != null) {
                require(!viewOnce && separateCopy.isAdditionalRecipient(roomId) &&
                    separateCopy.peerId != slot.ownUserId && separateCopy.peerId != slot.room.peerId)
                checkCanSendTo(c, separateCopy, requireJoinedPeer = true)
            }
            val destination = separateCopy ?: slot.room
            val shared = sharedTextTimer(c, destination)?.duration
            val limit = SharedMediaLimit.beforeUpload(destination.id, meta, viewOnce, mediaExpiry, shared)
                ?: fail("The shared timer requires an attachment that can disappear. Review the file and viewing options.")
            Triple(c, slot, limit)
        } ?: return@mediaTransfer false
        val (c, slot, checked) = target
        // Recheck the actual send buffer, including limits discovered at send time.
        if (checked.duration != null && meta.kind == MessengerAttachmentKind.File)
            require(privateDocumentReady(meta, bytes, null))
        val epoch = if (viewOnce) {
            val session = c.client.session()
            viewOnceRequest(session, auth.checkedBaseUrl(session.homeserverUrl), JSONObject().put("action", "epoch")).getString("epoch")
        } else null
        val upload = MatrixMediaUpload.seal(bytes)
        val url = try {
            requireStandardAction(c, MAXIMUM_MEDIA_BLOCK)
            withTimeoutOrNull(120_000) { c.client.uploadMedia("application/octet-stream", upload.bytes, null) }
                ?: fail("The attachment upload timed out. Try again.")
        } finally {
            upload.bytes.fill(0)
        }
        operation(false, "Could not send the attachment. Verify the conversation and try again.") {
            if (connection !== c || opened !== slot) fail("The conversation changed during upload.")
            val destination = separateCopy ?: slot.room
            if (state.value.connection != MessengerConnection.Synced) fail("Reconnect before sending an attachment.")
            val finalLimit = checked.recheck(destination.id, sharedTextTimer(c, destination)?.duration)
                ?: fail("The shared timer changed during upload. Review this attachment again.")
            // The timer lookup may suspend. Recheck authorisation before releasing the key.
            requireMediaSend(c, slot)
            val file = upload.fileAt(url)
            check(MatrixMediaFile.parse(file, c.client.userIdServerName()) != null)
            val lifetime = finalLimit.duration
            val content = when {
                epoch != null -> viewOnceContent(meta, file, epoch)
                lifetime != null -> timedMediaContent(meta, caption, file, lifetime, c.client.userIdServerName())
                else -> mediaContent(meta, caption, file)
            }
            if (separateCopy != null) checkCanSendTo(c, separateCopy, requireJoinedPeer = true)
            requireRoom(c, separateCopy?.id ?: roomId).use {
                it.sendProtected(c, content.toString(), RequestConfigOverride(retryLimit = MEDIA_EVENT_RETRY_LIMIT, timeout = null))
            }
            true
        }
    }

    private suspend fun requireMediaSend(c: Connection, slot: OpenTimeline) {
        if (state.value.connection != MessengerConnection.Synced) fail("Connect before sending an attachment.")
        checkCanSend(c, slot, requireJoinedPeer = true)
    }

    private suspend fun hasJoinedPair(room: Room): Boolean {
        val info = room.roomInfo()
        return try {
            info.joinedMembersCount == 2uL && info.invitedMembersCount == 0uL && info.activeServiceMembersCount == 0uL
        } finally {
            info.destroy()
        }
    }

    private suspend fun privateDocumentReady(meta: MessengerAttachment, bytes: ByteArray, deadline: Long?) =
        validateTimedDocument(meta, bytes, deadline) {
            val first = privatePdfPage(appContext, meta, bytes, 0) ?: return@validateTimedDocument false
            first.bitmap.recycle()
            true
        }

    suspend fun readAttachment(roomId: String, messageId: String): ByteArray? =
        readMedia(roomId, messageId, openingOnce = false)

    internal suspend fun openViewOnce(roomId: String, messageId: String): ByteArray? =
        readMedia(roomId, messageId, openingOnce = true)

    private suspend fun readMedia(roomId: String, messageId: String, openingOnce: Boolean): ByteArray? =
        receiveAttachmentBytes { hold ->
            mediaTransfer(false, "Could not verify or download this attachment.") {
                val request = operation<MediaRead?>(null, "Reopen the verified conversation to download this attachment.") {
                    val c = requireConnection()
                    val slot = opened?.takeIf { it.room.id == roomId } ?: fail("Open the conversation first.")
                    val message = checkedMediaMessage(c, slot, messageId)
                    val target = AttachmentReadTarget(slot.ownUserId, slot.room, message.message)
                    if (openingOnce != target.attachment.viewOnce || (openingOnce &&
                            (message.message.own || slot.receipts.contains(roomId, messageId)))) return@operation null
                    val session = c.client.session()
                    MediaRead(c, slot, checkNotNull(message.file), target, session,
                        auth.checkedBaseUrl(session.homeserverUrl), message.ticket?.claimFor(slot.ownUserId))
                } ?: return@mediaTransfer false
                val meta = request.target.attachment
                val deadline = request.target.expiresAt
                requireStandardAction(request.connection, MAXIMUM_MEDIA_BLOCK)
                val bytes = downloadMedia(request.session, request.origin, request.file, meta.size, deadline)
                hold(bytes, deadline)
                requireStandardAction(request.connection, MAXIMUM_MEDIA_BLOCK)
                if (deadline != null && meta.kind == MessengerAttachmentKind.File &&
                    !privateDocumentReady(meta, bytes, deadline)) return@mediaTransfer false
                if (openingOnce) {
                    val claim = request.claim ?: return@mediaTransfer false
                    val granted = claimForCurrentView(stillCurrent = {
                        operation(false, "The conversation changed during download.") {
                            currentMedia(request, messageId, openingOnce = true) != null &&
                                !request.slot.receipts.contains(roomId, messageId)
                        }
                    }, claim = { viewOnceRequest(request.session, request.origin, claim).opt("granted") == true })
                    if (!granted) return@mediaTransfer false
                }
                operation(false, "The conversation changed during download.") {
                    val message = currentMedia(request, messageId, openingOnce) ?: return@operation false
                    if (openingOnce) {
                        if (message.message.own || !request.slot.receipts.consume(roomId, messageId)) return@operation false
                        synchronized(request.slot) {
                            request.slot.openedHere += messageId
                            val refreshed = visibleMessages(request.slot)
                            mutableState.update { if (it.selectedRoomId == roomId) it.copy(messages = refreshed) else it }
                        }
                    }
                    true
                }
            }
        }

    private suspend fun currentMedia(request: MediaRead, messageId: String, openingOnce: Boolean): TimelineEntry? {
        if (connection !== request.connection || opened !== request.slot || state.value.recovery != MessengerRecovery.Ready) return null
        return checkedMediaMessage(request.connection, request.slot, messageId).takeIf { message ->
            message.file?.sameAs(request.file) == true && request.target.matches(state.value.selectedRoom, message.message) &&
                request.target.attachment.viewOnce == openingOnce && (!openingOnce || !message.message.own)
        }
    }

    private suspend fun checkedMediaMessage(c: Connection, slot: OpenTimeline, messageId: String): TimelineEntry {
        requireStandardAction(c, MAXIMUM_MEDIA_BLOCK)
        requireRoom(c, slot.room.id).use { room ->
            val current = roomSnapshot(c, room)
            if (current == null || !slot.matches(current) || room.latestEncryptionState() != EncryptionState.ENCRYPTED ||
                !current.allowsMediaRead() || current.contactKeyRevision != slot.room.contactKeyRevision
            ) fail("Verify the conversation before downloading attachments.")
            if (!current.selfNotes && timerRefreshPending(current.id))
                fail("Check the shared timer before downloading this attachment.")
        }
        return synchronized(slot) {
            val entry = slot.items.lastOrNull { it?.message?.id == messageId && it.file != null } ?: return@synchronized null
            val policy = c.safety.policy
            val now = System.currentTimeMillis()
            val row = policy.messageDeadline(slot.room, entry.message, now)
            if (slot.closed || !row.liveAttachment(now) || !policy.allows(slot.room.id, row.sender, messageId, row.timestampMillis) ||
                !row.canPreviewTimedFile()) return@synchronized null
            entry.message = row
            entry
        } ?: fail("This attachment is no longer available.")
    }

    private suspend fun <T> mediaTransfer(failure: T, error: String, action: suspend () -> T): T =
        withContext(Dispatchers.IO) {
            if (!mediaTransfers.tryLock()) {
                mutableState.update { it.withOperationError("Another attachment is transferring.") }
                return@withContext failure
            }
            try {
                requireStandardAction(requireConnection(), MAXIMUM_MEDIA_BLOCK)
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (erasure.permitsSessionAccess()) mutableState.update { it.withOperationError((e as? MessengerFailure)?.message ?: error) }
                failure
            } finally {
                mediaTransfers.unlock()
            }
        }

    private class MediaRead(val connection: Connection, val slot: OpenTimeline, val file: MatrixMediaFile,
        val target: AttachmentReadTarget, val session: org.matrix.rustcomponents.sdk.Session,
        val origin: String, val claim: JSONObject?)

    private fun fitsTextOrCipherPackage(text: String): Boolean =
        text.length <= MessengerCipherRelay.LIMIT &&
            (text.encodeToByteArray().size <= MAX_TEXT_BYTES || messengerTransferName(text) != null)

    suspend fun retryMessage(id: String): Boolean = operation(false, "Could not retry that message.") {
        val c = requireConnection()
        val selected = opened ?: fail("Open the conversation first.")
        if (selected.room.isGroup) fail("Check the group and send your message again.")
        val failed = synchronized(selected) {
            selected.items.any { it?.message?.let { m -> m.id == id && m.own && m.delivery == MessengerDelivery.Failed } == true }
        }
        if (!failed) fail("This message is no longer waiting to retry.")
        checkCanSend(c, selected)
        requireStandardAction(c, "Maximum Protection cannot check this old retry. Write a new message instead.")
        selected.timeline.retrySend(EventOrTransactionId.TransactionId(id), SendTarget.Event)
    }

    // Explicit account-wide opt-out. No room, peer, current master key or mailbox is needed.
    internal suspend fun withdrawPublishedKey(owner: String): KeyLogWithdrawal? =
        operation<KeyLogWithdrawal?>(null, "Could not confirm revocation. Check the key log again.") {
            val c = safetySession(owner)
            val session = c.client.session()
            check(primarySession && DIRECTORY_PIN.isNotBlank() && session.userId == owner &&
                auth.checkedBaseUrl(session.homeserverUrl) == SEALED_ORIGIN &&
                state.value.userId == owner && state.value.connection == MessengerConnection.Synced &&
                state.value.verification == null && c.recoveryConfirmed && !c.authRejected)
            val before = sessionStore.keyLog(c.storeId)
            val log = MessengerTransparency(DIRECTORY_PIN, RELEASE_WITNESS_PIN)
            try {
                withdrawAccountKey(owner, before?.checkpoint, c.keyLogConflict || before?.conflict == true,
                    read = { log.read(it) },
                    withdraw = { log.revoke(session.accessToken, owner, it) },
                    save = { checkpoint, held ->
                        if (held) c.keyLogConflict = true
                        sessionStore.saveKeyLog(c.storeId, KeyLogRecord(checkpoint, held))
                    })
            } catch (failure: TransparencyFailure) {
                if (failure.reason == TransparencyProblem.Fork)
                    fail("Signed key histories disagree. Revocation is unconfirmed. Keep this phone signed in for review.")
                throw failure
            }
        }

    // Called under gate. A damaged encrypted record is never treated as a fresh empty comparison list.
    // All paths run under the account gate and bind to the exact direct room the user saw.
    internal suspend fun privateAction(owner: String, selected: MessengerRoom, action: PrivateAction,
        text: String = ""): PrivateView? = operation<PrivateView?>(null,
        "Could not verify this sealed conversation. Check your connection. No ordinary copy was sent.") {
        val c = safetySession(owner)
        if (action == PrivateAction.Send || action == PrivateAction.Retry || action == PrivateAction.Invite)
            requireMaximumDelivery(c, selected)
        val peer = requireNotNull(selected.peerId)
        val session = c.client.session()
        check(auth.checkedBaseUrl(session.homeserverUrl) == SEALED_ORIGIN &&
            owner == session.userId && isOtherLocalUser(c, peer) && primarySession)
        val id = selected.id
        fun visible() {
            val shown = state.value.selectedRoom
            check(automaticActive(c) && state.value.userId == owner && shown != null &&
                shown.id == id && shown.peerId == peer && !shown.isGroup && !shown.selfNotes &&
                shown.membership == MessengerMembership.Joined && shown.encrypted &&
                shown.contactKeyRevision == selected.contactKeyRevision &&
                peer !in c.safety.policy.blocked && state.value.verification == null)
        }
        visible()
        val channel = channels(c, selected)
        val token = session.accessToken
        val now = { System.currentTimeMillis() }
        val before = sessionStore.keyLog(c.storeId)
        // Independent of the status of the log. Allow completion of an interrupted mailbox revocation.
        if (action == PrivateAction.CloseBox) {
            if (!channel.has(peer)) bindAutomatic(c,selected,setOf(peer),true)
            val revoke = channel.sealedRevoke(peer)
            if (revoke != null) {
                PrivateDrop.manage("revoke",token,revoke)
                channel.sealedRevoked(peer)
            }
            return@operation PrivateView(TransparencyStatus.Missing,TransparencyStatus.Missing,0,"",false,
                false,null,result="Mailbox closed. Check the key log to refresh.")
        }
        if (before?.conflict == true || c.keyLogConflict)
            fail("Two signed key histories disagree. Sealed texts are paused. Keep the phone signed in for review.")
        suspend fun identity(user: String): String = c.client.encryption().use { encryption ->
            check(encryption.verificationState() == VerificationState.VERIFIED)
            checkNotNull(encryption.userIdentity(user,false)?.use { key ->
                check(!key.hasVerificationViolation() && (user != owner || key.isVerified()))
                key.masterKey()
            })
        }
        fun fork(checkpoint: String): Nothing {
            c.keyLogConflict = true
            sessionStore.saveKeyLog(c.storeId,KeyLogRecord(checkpoint,true))
            fail("Two signed key histories disagree. Sealed texts are paused. Keep this phone signed in for review.")
        }
        val log = MessengerTransparency(DIRECTORY_PIN, RELEASE_WITNESS_PIN)
        val mine = identity(owner)
        val theirs = identity(peer)
        val current = try {
            when (action) {
                PrivateAction.Publish -> log.publish(token,owner,mine,before?.checkpoint)
                PrivateAction.Withdraw -> log.revoke(token,owner,before?.checkpoint)
                else -> log.read(before?.checkpoint)
            }
        } catch (problem: TransparencyFailure) {
            if (problem.reason == TransparencyProblem.Fork && before != null) fork(before.checkpoint)
            if (problem.reason == TransparencyProblem.Stale)
                fail("The key log is behind or too old. Check again before sending.")
            fail("The key log could not be verified. Check again before sending.")
        }
        visible()
        check(identity(owner)==mine && identity(peer)==theirs)
        sessionStore.saveKeyLog(c.storeId,KeyLogRecord(current.checkpoint,false))
        val ownStatus=current.status(owner,mine)
        val peerStatus=current.status(peer,theirs)
        val compared = selected.contactComparison == ContactComparison.Same && !selected.automaticContactCheck &&
            selected.peerVerified && !selected.contactKeyChanged && !selected.firstContact &&
            comparisons(c)?.permitsDirectoryRefresh(peer)==true
        val both = ownStatus==TransparencyStatus.Match && peerStatus==TransparencyStatus.Match
        fun status(rows: List<PrivateText> = emptyList(), result: String? = null) =
            PrivateView(ownStatus,peerStatus,current.size,current.root,current.witnessed,compared,
                if (channel.ready(setOf(peer)) && channel.checked!=null) channel.sealedStatus(peer) else null,rows,result)
        if (action in setOf(PrivateAction.Inspect,PrivateAction.Withdraw,PrivateAction.Publish))
            return@operation status()
        if (!compared) fail("Compare both contact codes in person and save the result first.")
        if (RELEASE_WITNESS_PIN != null && (!both || !current.witnessed))
            fail("An independent check of both logged keys is required.")
        if (ownStatus!=TransparencyStatus.Match || peerStatus==TransparencyStatus.Mismatch ||
            peerStatus==TransparencyStatus.Revoked || (!both && action!=PrivateAction.Invite))
            fail("Check the logged keys on both phones before exchanging sealed texts.")
        suspend fun guard() {
            visible()
            checkCanSendTo(c,selected,true)
            val code = sdkContactCode(c,peer,false)
            val remembered = checkNotNull(comparisons(c))
            check(code?.qr==MessengerContactCode.from(owner,mine,peer,theirs).qr &&
                remembered.permitsDirectoryRefresh(peer) &&
                remembered.compare(peer,code,c.comparisonHolds[peer])==ContactComparison.Same &&
                !c.contactMonitor.interrupted(peer) && !c.keyLogConflict)
            visible()
        }
        fun compareNote(note: String) {
            try { current.requireConsistent(note) }
            catch (problem: TransparencyFailure) {
                if (problem.reason==TransparencyProblem.Fork) fork(current.checkpoint)
                fail("Could not confirm the other phone’s view of the key log. Refresh both phones.")
            }
        }
        guard()
        val established = requireRoom(c,id).use { room ->
            if (action==PrivateAction.Invite || action==PrivateAction.Check || !channel.ready(setOf(peer)))
                requireAutomatic(c,room,selected)
            else bindAutomatic(c,selected,setOf(peer),false)
        }
        check(established === channel)
        val initial = channel.sealedStatus(peer)
        initial.checkpoint?.let(::compareNote)
        if (action==PrivateAction.Invite) {
            check(!initial.revoking)
            guard()
            PrivateDrop.manage("provision",token,channel.sealedProvision(peer))
            guard()
            requireRoom(c,id).use { room ->
                rotateVerifiedOutbound(c,selected,room,channel)
                val packet=channel.sealedIntroduction(peer,now(),current.checkpoint)
                try {
                    guard()
                    requireMaximumDelivery(c, selected)
                    room.sendRaw("m.room.message",packet.content(),RequestConfigOverride(retryLimit=0uL,timeout=null))
                    channel.sent(listOf(packet))
                } catch(e: Throwable) {
                    channel.release(listOf(packet))
                    throw e
                }
            }
            return@operation status(result="Mailbox shared in the encrypted chat. Both phones need to share once.")
        }
        if (!initial.ready || initial.checkpoint == null) {
            if (action==PrivateAction.Check) return@operation status(result="Waiting for both phones to share a mailbox.")
            fail("Share mailboxes from both phones first.")
        }
        val timer = outgoingTextTimer(c,selected)
        var result: String? = null
        when (action) {
            PrivateAction.Send, PrivateAction.Retry -> {
                guard()
                val mail = if (action==PrivateAction.Retry) {
                    val saved=channel.sealedPending(peer,now()) ?: fail("This pending text expired. Check the inbox again.")
                    if (timer!=null && saved.expires>saved.at+timer.millis)
                        fail("The timer is shorter now. Discard the pending text before composing another.")
                    compareNote(saved.checkpoint)
                    saved
                } else {
                    if (initial.pending) fail("Resolve the pending sealed text before sending another.")
                    require(text.isNotBlank() && text.encodeToByteArray().size<=4096 && messengerTransferName(text)==null)
                    val inner=timer?.let { timedTextContent(text,it) } ?: JSONObject().put("msgtype","m.text").put("body",text)
                    channel.sealedSend(peer,inner,now(),current.checkpoint)
                }
                guard()
                check(channel.sealedCanSend(peer,mail,now()) && !c.timerPending(id) && c.timerReady(id))
                // This independent manual outbox accepts only text. Rich retries are
                // checked against their original content in sendSealedContent.
                requireMaximumDelivery(c, selected)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                // Only encrypted envelopes use this path. Never enqueue in the normal Matrix outbox.
                try { PrivateDrop.deposit(mail.body) }
                catch (_:Exception) { return@operation status(result="Delivery unconfirmed. Refresh, then retry the same sealed text or discard it.") }
                channel.sealedSent(peer,mail.id,now())
                result="Accepted by the mailbox. The other phone must check for messages."
            }
            PrivateAction.Check -> {
                guard()
                val request=checkNotNull(channel.sealedPoll(peer))
                val response=PrivateDrop.manage("poll",token,request)
                guard()
                val ack=channel.sealedReceive(peer,response,now(),request,::compareNote)
                for (row in channel.sealedLines(peer,now())) if (!row.own) compareNote(row.checkpoint)
                if (ack!=null) PrivateDrop.manage("ack",token,ack)
                if (response.optBoolean("more")) result="More messages available. Check again."
            }
            PrivateAction.Discard -> {
                channel.sealedPending(peer,now())?.let { channel.sealedDiscard(peer,it.id) }
                result="Pending copy removed. Already received messages cannot be recalled."
            }
            else -> error("Invalid sealed action")
        }
        guard()
        val at = now()
        val rows=channel.sealedLines(peer,at)
        for (row in rows) if (!row.own) compareNote(row.checkpoint)
        val policy=c.safety.policy
        val visibleRows=rows.filter { row -> policy.allows(id,if(row.own)owner else peer,"$"+row.id,row.at) }
            .map { row -> MessengerMessage("$"+row.id,if(row.own)owner else peer,row.text,row.at,row.own,
                MessengerDelivery.Received,expiresAt=row.expires) }
        // A mailbox pickup can include messages outside the viewport. Leave
        // those covered until a local visibility check starts the read timer.
        val live=visibleRows.map { policy.messageDeadline(selected,it,at) }.filter {
            (it.expiresAt ?: Long.MAX_VALUE)>at
        }
        val ids=live.mapTo(hashSetOf()) { it.id }
        channel.sealedFilter(peer,at) { "$"+it.id in ids }
        visible()
        check(c.timerReady(id) && !c.timerPending(id))
        return@operation status(live.map { row -> PrivateText.reviewed(row,current,at) },result)
    }

    // Local-only reveal. Revalidate the same signed snapshot and the current
    // SDK identities. Opening sends no Matrix event, key lookup or mail receipt.
    internal suspend fun openSealedText(owner: String, selected: MessengerRoom, expected: PrivateText,
        visible: () -> Boolean): SealedReveal? = operation<SealedReveal?>(null,
        "Could not open that sealed text. Check the inbox and both contact keys.") {
        val c = safetySession(owner)
        val peer = checkNotNull(selected.peerId)
        val id = selected.id
        val target = checkNotNull(expected.coveredId)
        val log = checkNotNull(expected.verifiedLog)
        val session = c.client.session()
        check(primarySession && DIRECTORY_PIN.isNotBlank() && session.userId == owner &&
            auth.checkedBaseUrl(session.homeserverUrl) == SEALED_ORIGIN && isOtherLocalUser(c, peer))
        val channel = checkNotNull(c.automatic[id])
        val slot = checkNotNull(opened)
        fun eligible(): Boolean {
            val screen = state.value
            val room = screen.selectedRoom ?: return false
            return visible() && automaticActive(c) && openingScreenActive() && !c.keyLogConflict &&
                screen.userId == owner && screen.verification == null && !slot.closed && opened === slot &&
                slot.activeOpening?.closed?.value != false && slot.ownUserId == owner && slot.matches(room) &&
                slot.room.contactKeyRevision == room.contactKeyRevision &&
                selected.sameVerifiedContact(room) && room.allowsPrivateOpening(owner, peer, selected.contactKeyRevision) &&
                room.contactComparison == ContactComparison.Same && !room.automaticContactCheck &&
                room.canPost && !room.firstContact && peer !in c.firstContacts &&
                !c.contactMonitor.interrupted(peer) && c.safety.policy.visibleRoom(room) != null &&
                !room.sharedTimerUnavailable && c.timerReady(id) && !c.timerPending(id) &&
                c.automatic[id] === channel && channel.checked?.sameVerifiedContact(room) == true &&
                channel.ready(setOf(peer))
        }
        check(eligible() && openingPair(c, id, owner, peer))
        val record = checkNotNull(sessionStore.keyLog(c.storeId))
        check(!record.conflict && record.checkpoint == log.checkpoint)
        val code = c.client.encryption().use { keys ->
            check(keys.verificationState() == VerificationState.VERIFIED)
            suspend fun master(user: String) = checkNotNull(keys.userIdentity(user, false)?.use { identity ->
                check(identity.isVerified() && !identity.hasVerificationViolation())
                identity.masterKey()
            }).also { check(log.status(user,it) == TransparencyStatus.Match) }
            MessengerContactCode.from(owner,master(owner),peer,master(peer))
        }
        val compared = checkNotNull(comparisons(c))
        check(compared.permitsDirectoryRefresh(peer) &&
            compared.compare(peer,code,c.comparisonHolds[peer]) == ContactComparison.Same)
        val box = channel.sealedStatus(peer)
        check(box.ready)
        val line = channel.sealedLines(peer,System.currentTimeMillis()).single { !it.own && "$"+it.id == target }
        try {
            log.requireConsistent(checkNotNull(box.checkpoint))
            log.requireConsistent(line.checkpoint)
        } catch (failure: TransparencyFailure) {
            if (failure.reason == TransparencyProblem.Fork) {
                c.keyLogConflict = true
                sessionStore.saveKeyLog(c.storeId,KeyLogRecord(log.checkpoint,true))
                fail("Two signed key histories disagree. Sealed texts are paused. Keep this phone signed in for review.")
            }
            fail("Could not confirm the other phone’s view of the key log. Check the inbox again.")
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        check(eligible())
        val policy = c.safety.policy
        val at = System.currentTimeMillis()
        val actual = MessengerMessage(target, peer, line.text, line.at, false,
            MessengerDelivery.Received, expiresAt = line.expires)
        val result = policy.consumeSealedText(owner,selected,expected,actual,at,android.os.SystemClock.elapsedRealtime(),
            save = { next -> check(eligible()); c.safety.save(next) }) {
            check(eligible())
            // Save the encrypted store without this body before any plaintext
            // reaches the UI. A write failure closes the channel and aborts.
            var removed = false
            channel.sealedFilter(peer,at) { row ->
                if ("$"+row.id != target) true else {
                    check(!removed && !row.own && row.at == line.at && row.text == line.text &&
                        row.expires == line.expires && row.checkpoint == line.checkpoint)
                    removed = true
                    false
                }
            }
            check(removed)
        } ?: return@operation null
        if (!eligible() || result.viewer?.permitted(state.value) == false) {
            result.viewer?.close()
            return@operation null
        }
        result
    }

    private fun comparisons(c: Connection): ComparedContactCodes? = c.comparisons ?: try {
        sessionStore.loadComparisons(c.storeId).also { c.comparisons = it }
    } catch (_: Exception) { null }

    // Under gate. Apply the hold in memory first, even if the encrypted record cannot
    // be written. Retry failed writes at a bounded rate on subsequent comparisons.
    private fun flagContact(c: Connection, peer: String, reason: ContactComparison) =
        flagContacts(c, setOf(peer), reason)

    private fun flagContacts(c: Connection, peers: Set<String>, reason: ContactComparison) {
        val before = comparisons(c) ?: return
        storeContactWarnings(c, before, before.flagAll(peers, reason))
    }

    private fun storeContactWarnings(c: Connection, before: ComparedContactCodes, flagged: ComparedContactCodes) {
        if (flagged === before && c.comparisonWriteRetryAt == 0L) return
        c.comparisons = flagged
        val now = android.os.SystemClock.elapsedRealtime()
        if (flagged === before && now < c.comparisonWriteRetryAt) return
        try {
            sessionStore.saveComparisons(c.storeId, flagged)
            c.comparisonWriteRetryAt = 0L
        } catch (_: Exception) {
            c.comparisonWriteRetryAt = now + 10_000L
        }
    }

    // Maximum Protection always requires SDK verification, including while suspended.
    // A current, explicitly compared pair can satisfy the ordinary setting only.
    private fun requireSas(c: Connection, peer: String, comparison: ContactComparison): Boolean =
        maximumRestricted(c.client.userId()) ||
            (chatPrivacy.verifiedOnly && c.comparisons?.explicitlyCompared(peer, comparison,
                c.comparisonHolds[peer], c.contactMonitor.interrupted(peer)) != true)

    private suspend fun requireSas(c: Connection, encryption: Encryption, peer: String,
        master: String?): Boolean = maximumRestricted(c.client.userId()) ||
            (chatPrivacy.verifiedOnly && requireSas(c, peer, contactComparison(c, encryption, peer, master)))

    private suspend fun contactComparison(c: Connection, encryption: Encryption, peer: String,
        peerKey: String?, verifiedDirect: Boolean = false): ContactComparison {
        // A send can acquire the gate before the callback's refresh. Apply a
        // pending violation here too, even if the SDK already has the old key.
        if (peer !in c.safety.policy.blocked && c.contactMonitor.interrupted(peer))
            flagContact(c, peer, ContactComparison.Changed)
        var baseline = comparisons(c) ?: return ContactComparison.Unavailable
        val hold = c.comparisonHolds[peer]
        val first = peer !in baseline
        // Only retain a first fingerprint from an already trusted, encrypted direct chat.
        // Reading a group roster or an invitation must never enrol a contact.
        fun sessionVerified() = c.recoveryConfirmed && peer !in c.safety.policy.blocked &&
            encryption.verificationState() == VerificationState.VERIFIED
        baseline.beforeLocalCheck(peer, sessionVerified(), verifiedDirect, hold)?.let { return it }
        val me = c.client.userId()
        val myKey = encryption.userIdentity(me, false)?.use {
            if (it.isVerified() && !it.hasVerificationViolation()) it.masterKey() else null
        }
        val current = if (myKey == null || peerKey == null || !sessionVerified()) null else try {
            MessengerContactCode.from(me, myKey, peer, peerKey)
        } catch (_: IllegalArgumentException) { null }
        if (first) {
            val observed = baseline.observeVerified(peer, current, verifiedDirect, hold)
            if (observed === baseline) return ContactComparison.Unavailable
            val now = android.os.SystemClock.elapsedRealtime()
            if (now < c.comparisonWriteRetryAt) return ContactComparison.Unavailable
            try {
                sessionStore.saveComparisons(c.storeId, observed)
                c.comparisons = observed
                c.comparisonWriteRetryAt = 0L
                baseline = observed
            } catch (_: Exception) {
                c.comparisonWriteRetryAt = now + 10_000L
                return ContactComparison.Unavailable
            }
        }
        val result = baseline.compare(peer, current, hold)
        // Automatic checks stay local. Only an explicitly saved manual comparison
        // opts the user into a further server query before a call or on chat open.
        if (result == ContactComparison.Same && baseline.automatic(peer)) return ContactComparison.None
        if (result == ContactComparison.Changed || result == ContactComparison.Disagreement) flagContact(c, peer, result)
        return result
    }

    private suspend fun sdkContactCode(c: Connection, peer: String, requestMissing: Boolean): MessengerContactCode? =
        c.client.encryption().use { enc ->
            if (enc.verificationState() != VerificationState.VERIFIED) return@use null
            val me = c.client.userId()
            val mine = enc.userIdentity(me, requestMissing)?.use {
                if (it.isVerified() && !it.hasVerificationViolation()) it.masterKey() else null
            } ?: return@use null
            val theirs = enc.userIdentity(peer, requestMissing)?.use { it.masterKey() } ?: return@use null
            MessengerContactCode.from(me, mine, peer, theirs)
        }

    // requestMissing does not guarantee a network read. Cross-check the SDK on either side
    // of an authenticated, uncached query. The homeserver cannot authorize a replacement.
    private suspend fun queryContactCode(c: Connection, peer: String): MessengerContactCode? {
        var reason = ContactComparison.Unavailable
        // A cancelled refresh must not leave the previous success in force.
        if (comparisons(c)?.permitsDirectoryRefresh(peer) == true &&
            c.comparisonHolds[peer] != ContactComparison.Disagreement)
            c.comparisonHolds[peer] = reason
        val checked = try {
            withTimeoutOrNull(E2EE_SETUP_TIMEOUT_MS) {
                val before = sdkContactCode(c, peer, true) ?: return@withTimeoutOrNull null
                if (comparisons(c)?.compare(peer, before) == ContactComparison.Changed)
                    flagContact(c, peer, ContactComparison.Changed)
                val listed = MessengerSafetyHttp(auth, c.client.session()).checkContactCode(peer)
                ensureActive()
                if (listed.qr != before.qr) {
                    reason = ContactComparison.Disagreement
                    flagContact(c, peer, reason)
                    return@withTimeoutOrNull null
                }
                val after = sdkContactCode(c, peer, false) ?: return@withTimeoutOrNull null
                if (listed.qr != after.qr) {
                    reason = ContactComparison.Disagreement
                    flagContact(c, peer, reason)
                    return@withTimeoutOrNull null
                }
                after
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        if (checked != null && c.comparisonHolds[peer] == ContactComparison.Unavailable) c.comparisonHolds.remove(peer)
        else if (reason == ContactComparison.Disagreement) c.comparisonHolds[peer] = reason
        return checked
    }

    internal class ContactReview(val code: MessengerContactCode, val revisited: Boolean)

    internal suspend fun reviewContactCode(account: String, roomId: String, peer: String): ContactReview? =
        checkContactCode(account, roomId, peer, null, false)

    internal suspend fun contactCode(account: String, roomId: String, peer: String): MessengerContactCode? =
        reviewContactCode(account, roomId, peer)?.code

    internal suspend fun rememberContactComparison(account: String, roomId: String, peer: String,
        displayed: MessengerContactCode, acceptReturn: Boolean = false): Boolean =
        checkContactCode(account, roomId, peer, displayed, acceptReturn) != null

    private suspend fun checkContactCode(account: String, roomId: String, peer: String,
        remember: MessengerContactCode?, acceptReturn: Boolean) =
        operation<ContactReview?>(null, "Could not check both contact keys. Reconnect and try again.") {
            val c = safetySession(account)
            fun eligible(): Boolean {
                val s = state.value
                val selected = s.selectedRoom ?: return false
                return s.userId == account && s.recovery == MessengerRecovery.Ready &&
                    s.connection == MessengerConnection.Synced && selected.id == roomId &&
                    selected.peerId == peer && !selected.isGroup && !selected.selfNotes && selected.encrypted &&
                    selected.membership == MessengerMembership.Joined && peer !in c.safety.policy.blocked &&
                    erasure.permitsSessionAccess()
            }
            if (!eligible() || !isOtherLocalUser(c, peer) || comparisons(c) == null) return@operation null
            if (!requireRoom(c, roomId).use { hasJoinedPair(it) }) return@operation null
            val code = queryContactCode(c, peer)
            refresh(c)
            if (code == null || !eligible() || !requireRoom(c, roomId).use { hasJoinedPair(it) } ||
                sdkContactCode(c, peer, false)?.qr != code.qr) return@operation null
            val baseline = comparisons(c) ?: return@operation null
            val revisited = baseline.revisited(peer, code)
            if (remember != null) {
                if (remember.qr != code.qr || c.contactMonitor.interrupted(peer) || acceptReturn != revisited)
                    return@operation null
                val records = baseline.remember(peer, remember, code, acceptReturn)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!eligible()) return@operation null
                sessionStore.saveComparisons(c.storeId, records)
                c.comparisons = records
                c.comparisonWriteRetryAt = 0L
                c.comparisonHolds.remove(peer)
                refresh(c)
                if (!eligible() || state.value.selectedRoom?.contactComparison != ContactComparison.Same)
                    return@operation null
            }
            ContactReview(code, revisited)
        }

    private suspend fun verificationRoom(c: Connection, roomId: String, peer: String): Pair<MessengerRoom, VerificationPair>? {
        if (closed || connection !== c || !c.recoveryConfirmed || !c.blocksReady ||
            !erasure.permitsSessionAccess() || state.value.userId != c.client.userId() ||
            state.value.recovery != MessengerRecovery.Ready || peer in c.safety.policy.blocked || !isOtherLocalUser(c, peer))
            return null
        return c.client.getRoom(roomId)?.use { room ->
            val info = room.roomInfo()
            val pair = try {
                verificationPair(info.joinedMembersCount, info.invitedMembersCount, info.activeServiceMembersCount)
            } finally { info.destroy() }
            if (pair == VerificationPair.Invalid || room.latestEncryptionState() != EncryptionState.ENCRYPTED) null
            else roomSnapshot(c, room)?.let { it to pair }
        }
    }

    private suspend fun startReview(c: Connection, roomId: String, peer: String): MessengerVerificationReview {
        val (room, pair) = verificationRoom(c, roomId, peer)
            ?: fail("Open a joined encrypted conversation with this contact first.")
        val review = MessengerVerificationReview.start(c.client.userId(), peer, room, sdkContactCode(c, peer, false))
            ?: fail("Check both account keys in Contact security code before verifying.")
        if (pair == VerificationPair.Joined) return review

        // ACTIVE in Matrix includes invitations. The peer may have accepted
        // while this SDK still lists one invite. Never start SAS on that alone.
        val pending = c.incoming
        val ready = withTimeoutOrNull(4_000L) {
            var membership = pair
            while (membership == VerificationPair.Joining) {
                delay(200)
                val (fresh, latest) = verificationRoom(c, roomId, peer) ?: return@withTimeoutOrNull false
                if (c.review != null || c.incoming !== pending || (pending == null && state.value.selectedRoomId != roomId) ||
                    !review.current(c.client.userId(), fresh, sdkContactCode(c, peer, false))) return@withTimeoutOrNull false
                membership = latest
            }
            membership == VerificationPair.Joined
        }
        if (ready != true) fail("Wait for this contact to join, then check their identity and try again.")
        return review
    }

    // Check the SDK's current local identities under the operation gate. No new
    // directory queries, signatures or comparison records are created here.
    private suspend fun reviewCurrent(c: Connection, review: MessengerVerificationReview): Boolean =
        try {
            val room = verificationRoom(c, review.roomId, review.peer)
            room != null && room.second == VerificationPair.Joined &&
                review.current(c.client.userId(), room.first, sdkContactCode(c, review.peer, false)) &&
                !c.verification.activeRequestIsCancelled()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }

    private suspend fun stopReview(c: Connection) {
        // Revoke the local action even when the remote cancellation cannot be delivered.
        finishVerification(c, MessengerVerificationStage.Failed)
        try { c.verification.cancelVerification() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* A late callback cannot restore the discarded review. */ }
    }

    suspend fun beginVerification(): Unit = operation(Unit, "Could not start verification.") {
        val c = requireConnection()
        val selected = state.value.selectedRoom
        val peer = selected?.peerId ?: fail("Open a conversation before verifying its contact.")
        if (c.review != null || c.incoming != null) fail("Finish or cancel the current verification first.")
        c.review = startReview(c, selected.id, peer)
        mutableState.update { it.copy(verification = MessengerVerification(peer, MessengerVerificationStage.Waiting)) }
        try {
            c.verification.requestPeerDeviceVerification(peer)
        } catch (e: Exception) {
            finishVerification(c, MessengerVerificationStage.Failed)
            throw e
        }
    }

    suspend fun acceptVerification() = acceptVerification(state.value.verification)

    internal suspend fun acceptVerification(displayed: MessengerVerification?): Unit =
        operation(Unit, "Could not accept the verification request.") {
            val c = requireConnection()
            val screen = state.value
            if (displayed !== screen.verification || displayed?.stage != MessengerVerificationStage.Incoming)
                return@operation
            val incoming = c.incoming ?: fail("No verification request is pending.")
            if (c.review != null || incoming.userId != displayed.userId) return@operation
            val contact = screen.rooms.filter { it.peerId == incoming.userId && it.encrypted && !it.isGroup &&
                !it.selfNotes && it.membership == MessengerMembership.Joined }
            val room = contact.firstOrNull { it.id == screen.selectedRoomId } ?: contact.firstOrNull()
                ?: fail("Open a joined encrypted conversation with this contact first.")
            c.review = startReview(c, room.id, incoming.userId)
            c.incoming = null
            mutableState.update {
                it.copy(verification = MessengerVerification(incoming.userId, MessengerVerificationStage.Waiting))
            }
            try {
                c.verification.acknowledgeVerificationRequest(incoming.userId, incoming.flowId)
                c.verification.acceptVerificationRequest()
            } catch (e: Exception) {
                finishVerification(c, MessengerVerificationStage.Failed)
                throw e
            }
        }

    suspend fun confirmVerification() = confirmVerification(state.value.verification)

    internal suspend fun confirmVerification(displayed: MessengerVerification?): Unit =
        operation(Unit, "Could not confirm verification.") {
            val c = requireConnection()
            val review = c.review ?: return@operation
            // An earlier dialog's callback must never act on a replacement request.
            if (displayed !== state.value.verification || displayed?.stage != MessengerVerificationStage.Compare)
                return@operation
            if (!reviewCurrent(c, review) || !review.approve(displayed, state.value.verification)) {
                stopReview(c)
                return@operation
            }
            mutableState.update {
                it.copy(verification = MessengerVerification(review.peer, MessengerVerificationStage.Waiting))
            }
            try {
                c.verification.approveVerification()
            } catch (e: Exception) {
                finishVerification(c, MessengerVerificationStage.Failed)
                if (e !is CancellationException) refresh(c)
                throw e
            }
        }

    suspend fun rejectVerification() = rejectVerification(state.value.verification)

    internal suspend fun rejectVerification(displayed: MessengerVerification?): Unit =
        operation(Unit, "Could not reject the verification codes.") {
            val c = requireConnection()
            if (displayed !== state.value.verification || displayed?.stage != MessengerVerificationStage.Compare ||
                c.review?.peer != displayed.userId) return@operation
            finishVerification(c, MessengerVerificationStage.Failed)
            try { c.verification.declineVerification() } finally { refresh(c) }
        }

    suspend fun cancelVerification() = cancelVerification(state.value.verification)

    internal suspend fun cancelVerification(displayed: MessengerVerification?): Unit =
        operation(Unit, "Could not cancel verification.") {
            val c = requireConnection()
            if (displayed !== state.value.verification) return@operation
            val pending = c.incoming
            val active = c.review != null
            val compared = c.review?.challengeShown == true
            if (compared)
                finishVerification(c, MessengerVerificationStage.Failed)
            c.incoming = null
            c.review = null
            mutableState.update { it.copy(verification = null) }
            if (pending != null) c.verification.acknowledgeVerificationRequest(pending.userId, pending.flowId)
            try { if (pending != null || active) c.verification.cancelVerification() }
            finally { if (compared) refresh(c) }
        }

    fun clearError() {
        mutableState.update { it.copy(error = null) }
    }

    suspend fun signOut(): Unit = operation(Unit, "Could not remove the local session.") {
        erasure.withNormalSignOut { signOutNormally() }
    }

    private suspend fun signOutNormally() {
        val active = connection
        var alreadyEnded = false
        if (active != null && active.recoveryConfirmed && state.value.recovery == MessengerRecovery.Ready) {
            val backedUp = try {
                withTimeoutOrNull(RECOVERY_TIMEOUT_MS) {
                    active.client.encryption().use { encryption ->
                        encryption.waitForBackupUploadSteadyState(object : BackupSteadyStateListener {
                            override fun onUpdate(status: BackupUploadState) = Unit
                        })
                    }
                    true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (backedUp != true) {
                // The server may have committed a previous logout even when its response was lost.
                alreadyEnded = try {
                    auth.hasEndedSession(active.client.session())
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!alreadyEnded) fail("Your messages are still backing up. Stay signed in and try again when connected.")
            }
        }
        val revoked = if (alreadyEnded) {
            true
        } else if (active != null) {
            withTimeoutOrNull(12_000) {
                try {
                    active.client.logout()
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ClientException.MatrixApi) {
                    (e.kind as? ErrorKind.UnknownToken)?.softLogout == false
                } catch (_: Exception) {
                    false
                }
            } == true
        } else if (sessionStore.exists()) {
            try {
                val saved = requireNotNull(sessionStore.read())
                try {
                    auth.revoke(saved.session)
                } finally {
                    saved.storeKey.fill(0)
                }
            } catch (_: Exception) {
                false
            }
        } else {
            true
        }
        if (!revoked) fail("Could not confirm sign-out. Your session and keys are still on this phone. Connect and try again.")
        if (primarySession) AutomaticHistory.stop(appContext, null, signingOut = true)
        disconnect()
        val toolsRetired = !primarySession || clearHardenedWebProfiles(appContext)
        // The provider has revoked the session. Retire credentials even if WebView cleanup must retry.
        sessionStore.clear()
        if (primarySession) {
            check(MessengerRelayStore(appContext).clear())
            check(clearMessengerMediaData(appContext))
            check((appContext as MessengerApplication).alertPreferences.clearForSignOut())
            if (!toolsRetired) scheduleRetiredHardenedCleanup(appContext)
        }
        challenge = null
        mutableState.value = MessengerState()
    }

    /** Clear only this device's Matrix session, after an authenticated durable erasure request. */
    internal suspend fun purgeForEmergency(): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        gate.withLock {
            if (erasure.phase() != ErasurePhase.LocalPurgeRequired) return@withLock false
            try {
                // SDK database and cache paths both live under this session's no-backup directory.
                // Disconnect the observers and native client before removing their open databases.
                if (primarySession) AutomaticHistory.stop(appContext, null, signingOut = true)
                disconnect()
                sessionStore.clear()
                true
            } catch (_: Exception) {
                false
            } finally {
                challenge = null
                mutableState.value = MessengerState()
            }
        }
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        gate.withLock {
            if (closed) return@withLock
            closed = true
            disconnect()
            challenge = null
            mutableState.value = MessengerState()
            scope.cancel()
        }
    }

    private suspend fun connect(saved: StoredMessengerSession, freshSignIn: Boolean = false) {
        val base = auth.checkedBaseUrl(saved.session.homeserverUrl)
        val recoveryConfirmed = saved.recoveryConfirmed && sessionStore.hasSdkStore(saved)
        if (saved.recoveryConfirmed && !recoveryConfirmed) {
            sessionStore.updateRecoveryConfirmation(saved.storeId, false)
        }
        val directory = sessionStore.sdkDirectory(saved)
        val client = SqliteStoreBuilder(directory.absolutePath, directory.absolutePath).use { plain ->
            plain.key(saved.storeKey).use { sqlite ->
                newSdkClientBuilder().use { root ->
                    root.homeserverUrl(base)
                        .userAgent(MESSENGER_USER_AGENT)
                        .disableWellKnownLookup(true)
                        .sqliteStore(sqlite)
                        .slidingSyncVersionBuilder(SlidingSyncVersionBuilder.NATIVE)
                        .autoEnableCrossSigning(true)
                        .autoEnableBackups(false)
                        .backupDownloadStrategy(BackupDownloadStrategy.AFTER_DECRYPTION_FAILURE)
                        .enableShareHistoryOnInvite(false)
                        .roomKeyRecipientStrategy(CollectStrategy.IDENTITY_BASED_STRATEGY)
                        .decryptionSettings(DecryptionSettings(TrustRequirement.CROSS_SIGNED))
                        .use { it.build() }
                }
            }
        }
        try {
            client.restoreSession(saved.session)
            val userId = client.userId()
            val identityReady = withTimeoutOrNull(E2EE_SETUP_TIMEOUT_MS) {
                client.encryption().use { encryption ->
                    // The SDK creates a fresh account's cross-signing identity in the
                    // background. An existing device can restore its cached identity offline.
                    val hasCachedIdentity = !freshSignIn &&
                        encryption.userIdentity(userId, false)?.use { true } == true
                    if (hasCachedIdentity) {
                        true
                    } else {
                        encryption.waitForE2eeInitializationTasks()
                        encryption.userIdentity(userId, false)?.use { true } ?: false
                    }
                }
            }
            if (identityReady != true) {
                fail("Could not finish encryption setup. Your session is saved. Reconnect and restore it.")
            }
            client.syncService().use { builder ->
                val sync = builder.withOfflineMode().withRoomListTimelineLimit(40u).use { it.finish() }
                try {
                    val c = Connection(client, sync, client.getSessionVerificationController(), saved.storeId, recoveryConfirmed,
                        MessengerSafetyStore(directory, userId, saved.storeKey), sessionStore.establishConversationStart(saved))
                    c.inboxMarks = try { sessionStore.loadInboxMarks(saved.storeId) } catch (_: Exception) { null }
                    connection = c
                    challenge = null
                    mutableState.update {
                        it.copy(userId = userId, hasSavedSession = true,
                            connection = MessengerConnection.Syncing, pendingSignInEmail = null,
                            recovery = MessengerRecovery.Checking, recoveredWithKey = recoveryConfirmed && saved.recoveredWithKey)
                    }
                    c.verification.setDelegate(verificationDelegate(c))
                    // SDK notifications can be cached or out of order. They only trigger an authoritative read.
                    c.setupObserver = client.subscribeToCustomToDeviceMessages(listOf(AUTOMATIC_SETUP_REPLY),
                        object : org.matrix.rustcomponents.sdk.ToDeviceMessageListener {
                            override fun onMessage(message: org.matrix.rustcomponents.sdk.ToDeviceMessage) {
                                receiveSetupReply(c,message)
                            }
                        })
                    c.ignoreObserver = client.subscribeToIgnoredUsers(object : org.matrix.rustcomponents.sdk.IgnoredUsersListener {
                        override fun call(ignoredUserIds: List<String>) { c.nextBlockRead = 0L }
                    })
                    c.authObserver = client.setDelegate(object : ClientDelegate {
                        override fun didReceiveAuthError(isSoftLogout: Boolean) {
                            // Both a soft logout and a revoked token require user action.
                            c.authRejected = true
                            updateSyncState(c)
                        }

                        override fun onBackgroundTaskErrorReport(taskName: String, error: BackgroundTaskFailureReason) = Unit
                    })
                    c.syncObserver = sync.state(object : SyncServiceStateObserver {
                        override fun onUpdate(state: SyncServiceState) {
                            if (state != SyncServiceState.RUNNING) c.timerReconnect.set(true)
                            c.syncState = state
                            updateSyncState(c)
                        }
                    })
                    // The outer sync service can be running while the room list is still being restored.
                    c.historyRoomObserver = sync.roomListService().use { service ->
                        service.state(object : RoomListServiceStateListener {
                            override fun onUpdate(state: RoomListServiceState) {
                                c.historyRoomsReady.value = state == RoomListServiceState.RUNNING
                            }
                        })
                    }
                    refreshStoredRooms(c)
                    sync.start()
                    c.blockWatch = scope.launch {
                        while (isActive) {
                            try { pollAccountBlocks(c) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { /* Keep the last safe snapshot and try again. */ }
                            delay(1_500)
                        }
                    }
                    c.roomWatch = scope.launch {
                        while (isActive) {
                            gate.withLock {
                                if (connection !== c) return@withLock
                                refreshStoredRooms(c)
                            }
                            delay(1_500)
                        }
                    }
                } catch (e: Exception) {
                    if (connection?.client === client) disconnect() else sync.close()
                    throw e
                }
            }
            mutableState.update { it.copy(savedSessionError = null) }
        } catch (e: Exception) {
            client.close()
            mutableState.update {
                it.copy(userId = null, connection = MessengerConnection.SignedOut, recovery = MessengerRecovery.Checking)
            }
            throw e
        } finally {
            saved.storeKey.fill(0)
        }
    }

    private fun updateSyncState(c: Connection) {
        scope.launch {
            gate.withLock {
                // IO jobs can acquire the gate out of order. Only the current
                // connection's latest SDK callback can authorise recovery.
                if (connection !== c) return@withLock
                val latest = c.syncState
                val health = latest.alertHealth(c.authRejected)
                val phase = when {
                    health == AlertSyncHealth.AuthRejected -> MessengerConnection.Offline
                    latest == SyncServiceState.RUNNING -> MessengerConnection.Synced
                    latest == SyncServiceState.IDLE -> MessengerConnection.Syncing
                    else -> MessengerConnection.Offline
                }
                if (phase == MessengerConnection.Synced &&
                    (c.timerReconnect.getAndSet(false) || mutableState.value.connection != phase)) {
                    c.nextBlockRead = 0L
                    c.automatic.values.forEach { it.resumeSnapshots() }
                    c.timerEpoch = Any()
                    c.checkedTimers.clear()
                    c.timerRetryAt.clear()
                    mutableState.update { screen ->
                        val hold = screen.selectedRoom?.let { !it.selfNotes && isNotificationRoom(it) } == true
                        screen.copy(rooms = screen.rooms.map { withTimerStatus(c, it) },
                            messages = if (hold) screen.messages.filterNot { it.sharedTimerEligible() } else screen.messages)
                    }
                    if (primarySession) synchronized(chatPrivacy) {
                        MessengerQuickReply.invalidate()
                        runCatching { cancelSafetyPreview() }
                    }
                }
                if (phase != MessengerConnection.Synced) mutableBlockSync.update { it.copy(current = false) }
                val rejected = health == AlertSyncHealth.AuthRejected && mutableAlertSync.value != health
                mutableAlertSync.value = health
                mutableState.update {
                    if (rejected) it.copy(connection = phase, error = "The server rejected this session. Check your sign-in on this phone.")
                    else it.copy(connection = phase)
                }
            }
        }
    }

    /** Never replace the client, sign in again, or interfere with the SDK's own offline mode. */
    internal suspend fun restartAlertSync(stillEnabled: () -> Boolean) = withContext(Dispatchers.IO) {
        gate.withLock {
            val c = connection ?: return@withLock
            if (closed || !primarySession || !erasure.permitsSessionAccess() || !sessionStore.exists() ||
                !stillEnabled() || c.syncState.alertHealth(c.authRejected) != AlertSyncHealth.Stopped) return@withLock
            try {
                withTimeoutOrNull(5_000L) { c.sync.start() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The foreground service backs off and rechecks the session before the next attempt.
            }
            Unit
        }
    }

    // The SDK can deliver a cached value. Only wake a fresh read, never
    // promote a session from a callback. Keep local checks running if this
    // optional listener cannot attach during a cold restore.
    private fun watchAccountIdentity(c: Connection, encryption: Encryption) {
        if (c.accountIdentityObserver != null) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < c.retryAccountObserverAt) return
        try {
            c.accountIdentityObserver = encryption.verificationStateListener(object : VerificationStateListener {
                override fun onUpdate(status: VerificationState) = identitySignal(c)
            })
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { c.retryAccountObserverAt = now + 30_000L }
    }

    private fun identitySignal(c: Connection) {
        if (!c.contactMonitor.schedule()) return
        scope.launch {
            gate.withLock {
                if (closed || connection !== c || !erasure.permitsSessionAccess()) return@withLock
                val peers = c.contactMonitor.take(c.safety.policy.blocked)
                if (peers.isNotEmpty()) flagContacts(c, peers, ContactComparison.Changed)
                refreshStoredRooms(c)
            }
        }
    }

    // Read this account's public identity only from the SDK's existing local
    // store. A missing key pauses access. A change invalidates every saved pair,
    // even if the previous key returns before recovery becomes usable again.
    private suspend fun accountIdentityReady(c: Connection, encryption: Encryption, verified: VerificationState): Boolean {
        if (!c.recoveryConfirmed) return false
        val identity = try {
            encryption.userIdentity(c.client.userId(), false)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return false }
        return identity?.use {
            val key = it.masterKey()?.takeIf { key -> key.isNotBlank() } ?: return@use false
            val trusted = verified == VerificationState.VERIFIED && it.isVerified() && !it.hasVerificationViolation()
            val changed = c.accountIdentity.changed(ContactKeyRevision(key), trusted)
            if (changed || c.comparisonWriteRetryAt != 0L) {
                val before = comparisons(c) ?: return@use false
                storeContactWarnings(c, before, if (changed) before.accountChanged() else before)
                if (changed) c.accountIdentity.recorded()
            }
            trusted
        } ?: false
    }

    private suspend fun refreshStoredRooms(c: Connection) {
        try {
            val recovery = c.client.encryption().use { encryption ->
                watchAccountIdentity(c, encryption)
                val verified = encryption.verificationState()
                val sdkRecovery = encryption.recoveryState()
                val accountReady = accountIdentityReady(c, encryption, verified)
                val candidate = when (sdkRecovery) {
                    RecoveryState.UNKNOWN -> if (c.recoveryConfirmed && verified == VerificationState.VERIFIED)
                        MessengerRecovery.Ready else MessengerRecovery.Checking
                    RecoveryState.DISABLED -> when (verified) {
                        VerificationState.VERIFIED -> MessengerRecovery.SetupRequired
                        VerificationState.UNVERIFIED -> MessengerRecovery.NoRecovery
                        VerificationState.UNKNOWN -> MessengerRecovery.Checking
                    }
                    RecoveryState.ENABLED, RecoveryState.INCOMPLETE ->
                        if (c.recoveryConfirmed && encryption.recoveryIsUsable()) MessengerRecovery.Ready
                        else MessengerRecovery.KeyRequired
                }
                if (candidate == MessengerRecovery.Ready && !accountReady) MessengerRecovery.Checking else candidate
            }
            // A newly recovered device must not display messages or ring before reading existing account blocks.
            if (recovery == MessengerRecovery.Ready && !initialBlocksReady(c)) {
                mutableState.update { it.copy(recovery = MessengerRecovery.Checking,
                    error = "Reconnect to check your account blocks before opening chats.") }
                return
            }
            val previous = state.value.recovery
            if (recovery != previous) {
                mutableState.update {
                    if (recovery == MessengerRecovery.Ready) it.copy(recovery = recovery)
                    else it.copy(recovery = recovery, rooms = emptyList(), selectedRoomId = null,
                        messages = emptyList(), verification = null)
                }
                if (previous == MessengerRecovery.Ready) {
                    c.review = null
                    c.incoming = null
                    closeTimeline()
                    updateBackgroundSubscriptions(c, emptyList())
                }
            }
            if (recovery == MessengerRecovery.Ready) refresh(c)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the previous snapshot and retry when the SDK has processed more sync data.
        }
    }

    // A restored room may be opened before RUNNING or before both identities
    // have arrived. Recheck only that room during normal refresh. The operation
    // gate serialises this with account, block, manual verification and room edits.
    private suspend fun recoverSelectedComparison(c: Connection, room: Room, snapshot: MessengerRoom): MessengerRoom? {
        val peer = snapshot.peerId ?: return snapshot
        if (c.comparisonHolds[peer] != ContactComparison.Unavailable) return snapshot
        val screen = state.value
        if (closed || connection !== c || screen.userId != c.client.userId() ||
            screen.recovery != MessengerRecovery.Ready || !erasure.permitsSessionAccess() ||
            !snapshot.retrySavedComparison(screen.selectedRoomId, screen.connection == MessengerConnection.Synced,
                comparisons(c)?.permitsDirectoryRefresh(peer) == true, c.comparisonHolds[peer], peer in c.safety.policy.blocked)
        ) return snapshot
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < c.comparisonRetryAt || !hasJoinedPair(room)) return snapshot
        // A failed read retains the hold. Delays also apply when a service is unavailable.
        c.comparisonRetryAt = now + 10_000L
        val checked = queryContactCode(c, peer)
        if (checked == null) c.comparisonRetryAt = android.os.SystemClock.elapsedRealtime() + 10_000L
        else c.comparisonRetryAt = 0L
        // Rebuild from the authenticated SDK state even on failure. A successful
        // directory read cannot replace a saved fingerprint or grant SDK trust.
        return roomSnapshot(c, room)?.takeIf { sameRoomRoster(snapshot, it) }
    }

    private suspend fun refresh(c: Connection, strictHistory: Boolean = false) {
        val all = c.client.rooms()
        val visible = try {
            all.mapNotNull { room ->
                try {
                    roomSnapshot(c, room)?.let { snapshot ->
                        if (strictHistory) snapshot else recoverSelectedComparison(c, room, snapshot)
                    }?.let { snapshot -> withGroupTitle(c, room, snapshot) }
                } catch (error: ClientException) {
                    // A transient room failure must never replace a good automatic backup with a partial one.
                    if (strictHistory) throw error
                    // An unavailable room must not keep a stale group timeline open or hide unrelated rooms.
                    null
                }
            }.sortedWith(compareByDescending<MessengerRoom> { it.pinned }.thenBy { it.title.lowercase() }.thenBy { it.id })
        } finally {
            all.forEach(Room::close)
        }
        // Discard a comparison that no longer belongs to the two identities on
        // screen. A return to the old key must not revive a dismissed challenge.
        c.review?.takeIf { state.value.verification?.stage == MessengerVerificationStage.Compare }?.let { review ->
            val currentRoom = visible.firstOrNull { it.id == review.roomId }
            if (currentRoom == null || !review.current(c.client.userId(), currentRoom,
                    sdkContactCode(c, review.peer, false))) stopReview(c)
        }
        val current = opened
        val previousLimit = current?.visibleLimit
        val selectedRoom = visible.firstOrNull { it.id == state.value.selectedRoomId }
        if (current != null && (selectedRoom == null || !current.matches(selectedRoom) ||
                current.room.peerVerified != selectedRoom.peerVerified ||
                current.room.firstContact != selectedRoom.firstContact ||
                (!current.room.automaticReady && selectedRoom.automaticReady) ||
                current.room.contactKeyRevision != selectedRoom.contactKeyRevision)) {
            // A verification change must re-evaluate the open timeline's authenticated controls
            // in both directions, including a comparison just completed in this conversation.
            val keepSelection = selectedRoom?.takeIf { it.isGroup || current.matches(it) }
            closeTimeline(keepSelection?.id)
        }
        val joinedSelection = selectedRoom?.takeIf {
            it.id == state.value.selectedRoomId && it.encrypted && it.membership == MessengerMembership.Joined
        }
        // Keep the local pin and display-name order out of subscription and timer requests.
        updateBackgroundSubscriptions(c, visible.sortedBy { it.id })
        updateSdkRoomSubscriptions(c, visible, joinedSelection?.id)
        if (opened == null && joinedSelection != null && (!joinedSelection.isGroup || joinedSelection.canReadHistory)) {
            requireRoom(c, joinedSelection.id).use { attachTimeline(c,it,joinedSelection,
                restoreLimit = previousLimit?.takeIf { current?.room?.id == joinedSelection.id }) }
        }
        mutableState.update { it.copy(rooms = visible) }
        if (automaticActive(c)) {
            try { updatePrivate(c,privateBook(c)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (BuildConfig.DEBUG) recordSetupFailure(e) }
        }
    }

    private fun groupDrafts(c: Connection): Map<String, String> =
        c.pendingNames ?: sessionStore.groupDrafts(c.storeId).also { c.pendingNames = it }

    private fun initialGroupName(c: Connection, source: GroupProfileSource): String? {
        if (!source.initial || source.creator != source.self) return null
        return try { groupDrafts(c)[source.room] } catch (_: Exception) { null }
    }

    private fun discardGroupDraft(c: Connection, room: String) {
        try {
            val names = groupDrafts(c)
            if (room !in names) return
            val remaining = names - room
            sessionStore.saveGroupDrafts(c.storeId, remaining)
            c.pendingNames = remaining
        } catch (_: Exception) { /* Still protected by the session key and sign-out cleanup. */ }
    }

    private suspend fun withGroupTitle(c: Connection, room: Room, snapshot: MessengerRoom): MessengerRoom {
        val source = room.profileSource(snapshot, c.client.userId()) ?: return snapshot
        val draft = initialGroupName(c, source)
        val text = c.profiles.visible(source, draft)
        if (source.reference != null && text != null && source.creator == source.self) discardGroupDraft(c, source.room)
        if (state.value.connection == MessengerConnection.Synced &&
            c.profiles.begin(source, draft, android.os.SystemClock.elapsedRealtime())) {
            scope.launch {
                gate.withLock {
                    try {
                        if (closed || connection !== c || !erasure.permitsSessionAccess() || !c.profiles.stillPending(source) ||
                            state.value.recovery != MessengerRecovery.Ready || state.value.connection != MessengerConnection.Synced)
                            return@withLock
                        withTimeoutOrNull(5_000) {
                            requireRoom(c, source.room).use { active ->
                                val fresh = roomSnapshot(c, active) ?: return@use
                                if (active.profileSource(fresh, c.client.userId()) != source) return@use
                                val known = c.profiles.known(source)
                                if (source.reference != null && known == null) {
                                    val value = active.fetchGroupProfile(source,noticeReader(c,fresh)) ?: return@use
                                    c.profiles.remember(source.room, source.creator, source.reference, value)
                                } else {
                                    val next = when {
                                        known != null && source.needsReissue(known) -> known.text
                                        source.initial && draft != null && draft == initialGroupName(c, source) ->
                                            GroupProfileText(draft, "")
                                        else -> return@use
                                    }
                                    publishGroupProfile(c, active, source, next)
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Keep the generic name. Never fall back to sending plaintext. */ }
                    finally { c.profiles.finish() }
                }
            }
        }
        return if (text != null) snapshot.copy(title = text.name) else snapshot
    }

    private suspend fun publishGroupProfile(c: Connection, room: Room, source: GroupProfileSource, text: GroupProfileText) {
        check(source.writable && source.self == c.client.userId() && !closed && erasure.permitsSessionAccess() &&
            state.value.connection == MessengerConnection.Synced && state.value.recovery == MessengerRecovery.Ready)
        val current = checkNotNull(roomSnapshot(c, room))
        checkCanSendTo(c, current, requireJoinedPeer = true)
        check(room.profileSource(current, source.self, editing = true) == source)
        val permissions = room.roomInfo()
        try {
            check(permissions.powerLevels?.canOwnUserSendState(StateEventType.RoomTopic) == true)
            if (source.legacy) check(permissions.powerLevels?.canOwnUserSendState(StateEventType.RoomName) == true)
        } finally { permissions.destroy() }
        val value = GroupProfile(text, source.joins.values.toSet())
        val eventId = room.sendProtected(c,value.encryptedContent(source.room).toString(),
            RequestConfigOverride(retryLimit = 0uL, timeout = null))
        check(!closed && erasure.permitsSessionAccess() && room.profileSource(current, source.self, editing = true) == source)
        room.setTopic(groupProfileTopic(eventId))
        c.profiles.remember(source.room, source.creator, eventId, value)
        c.profiles.published(source, android.os.SystemClock.elapsedRealtime())
        if (source.legacy) room.setName(PRIVATE_GROUP_NAME)
    }

    private suspend fun updateSdkRoomSubscriptions(c: Connection, rooms: List<MessengerRoom>, selectedRoomId: String? = null) {
        val roomIds = rooms.filter(::isNotificationRoom).mapTo(mutableSetOf()) { it.id }
        if (selectedRoomId != null) roomIds.add(selectedRoomId)
        if (roomIds == c.syncedRoomIds) return
        // The SDK replaces the complete set and can interrupt the current sync request.
        c.sync.roomListService().use { it.setRoomSubscriptions(roomIds.sorted()) }
        c.syncedRoomIds = roomIds
    }

    private suspend fun updateBackgroundSubscriptions(c: Connection, rooms: List<MessengerRoom>) {
        incomingCalls.retainOnly(rooms)
        groupInvitations.retainOnly(rooms)
        c.contactMonitor.update(c.client.userId(), rooms, c.safety.policy.blocked,
            android.os.SystemClock.elapsedRealtime(), wake = { identitySignal(c) }) { roomId, notify ->
            watchEnrolledContact(c, roomId, notify)
        }
        updateLinkedDeletions(c, rooms)
        scheduleTimerCheck(c, rooms)
        val eligible = rooms.filter(::isNotificationRoom).associateBy { it.id }
        for (id in c.automatic.keys.toList()) {
            val before = c.automatic[id]?.checked
            val after = eligible[id]
            if (after == null || (before != null &&
                    (!sameRoomRoster(before,after) || before.canPost != after.canPost || before.contactKeyRevision != after.contactKeyRevision))) {
                c.automatic.remove(id)?.close()
                c.verifiedOutbound.remove(id)
            }
        }
        for (roomId in c.backgroundSubscriptions.keys - eligible.keys) {
            c.backgroundSubscriptions.remove(roomId)?.apply { cancel(); close() }
            c.inboxRedactions.remove(roomId)?.apply { cancel(); close() }
        }
        for (roomId in eligible.keys - c.backgroundSubscriptions.keys) {
            val room = c.client.getRoom(roomId) ?: continue
            room.use {
                c.backgroundSubscriptions[roomId] = it.subscribeToMessageLikeEvents(MessageLikeEventType.RoomMessage,
                    object : RoomMessageLikeEventsListener {
                        override fun onEvent(event: RoomMessageLikeEvent) {
                            if (connection === c) mutableInboxChanges.tryEmit(roomId)
                            receiveBackground(c,roomId,event)
                        }
                    })
                c.inboxRedactions[roomId] = it.subscribeToMessageLikeEvents(MessageLikeEventType.RoomRedaction,
                    object : RoomMessageLikeEventsListener {
                        override fun onEvent(event: RoomMessageLikeEvent) {
                            if (connection === c) mutableInboxChanges.tryEmit(roomId)
                        }
                    })
                // Cold calls are checked after restoring the automatic session.
            }
        }
        for (info in eligible.values) scheduleAutomatic(c,info)
        if (eligible.isNotEmpty()) startSealedWorker(c)
    }

    private suspend fun catchUpLatestCall(c: Connection, room: Room, info: MessengerRoom) {
        try {
            val latest = room.latestEvent()
            try {
                if (latest !is LatestEventValue.Remote || latest.isOwn || !info.acceptsSender(latest.sender) ||
                    latest.timestamp.toLong() < System.currentTimeMillis() - CALL_INVITE_LIFETIME) return
                val kind = (latest.content as? TimelineItemContent.MsgLike)?.content?.kind as? MsgLikeKind.Message
                val text = kind?.content?.msgType as? MessageType.Text ?: return
                if (text.content.body != AUTOMATIC_NOTICE) return
            } finally { latest.destroy() }
            room.timeline().use { timeline ->
                val id = timeline.latestEventId() ?: return
                val event = timeline.getEventTimelineItemByEventId(id)
                try {
                    if (!c.safety.policy.allows(info.id, event.sender, id, event.timestamp.toLong())) return
                    if (!event.isRemote || event.isOwn || !info.acceptsSender(event.sender) ||
                        !automaticTimelineOrigin(c,event)) return
                    val original = clearTimeline(c,info,event) ?: return
                    if (info.isGroup) {
                        val groupEvent = parseMessengerGroupCallEvent(original, info, event.sender) ?: return
                        // The caller posts its own acceptance shortly after the invitation. A
                        // restored client may see that acceptance as the latest room message.
                        val invite = if (groupEvent.isInvitation) groupEvent
                            else cachedGroupInvitation(c,timeline, info, groupEvent.call, c.client.userId())
                        invite?.let(groupInvitations::offer)
                        return
                    }
                    val invite = parseMessengerCallInvite(original) ?: return
                    if (invite.isCurrent(info.id, event.sender, c.client.userId())) incomingCalls.offer(invite)
                } finally { event.destroy() }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: ClientException) { /* Live sync remains subscribed even if the cache is unavailable. */ }
    }

    private suspend fun cachedGroupInvitation(c: Connection, timeline: Timeline, room: MessengerRoom, call: MessengerGroupCall,
        self: String): MessengerGroupCallEvent? {
        val found = kotlinx.coroutines.CompletableDeferred<MessengerGroupCallEvent>()
        val handle = timeline.addListener(object : TimelineListener {
            override fun onUpdate(diff: List<TimelineDiff>) {
                try {
                    for (change in diff) {
                        val items = when (change) {
                            is TimelineDiff.Reset -> change.values.takeLast(32)
                            is TimelineDiff.Append -> change.values.takeLast(32)
                            is TimelineDiff.PushBack -> listOf(change.value)
                            else -> emptyList()
                        }
                        for (item in items.asReversed()) {
                            val event = item.asEvent() ?: continue
                            try {
                                if (!event.isRemote || event.isOwn || event.sender == self || event.sender != call.caller ||
                                    !automaticTimelineOrigin(c,event)) continue
                                val invitation = clearTimeline(c,room,event)?.let { parseMessengerGroupCallEvent(it, room, event.sender) }
                                if (invitation?.isInvitation == true && invitation.call == call) {
                                    found.complete(invitation)
                                    return
                                }
                            } finally { event.destroy() }
                        }
                    }
                } finally { diff.forEach(TimelineDiff::destroy) }
            }
        })
        return try { withTimeoutOrNull(750) { found.await() } }
        finally { handle.cancel(); handle.close() }
    }

    // The timeline exposes the remote event shield but omits its sending device. Only the
    // crypto SDK's decryption metadata can associate a verified device with this event ID.
    private fun rememberGroupCallOrigin(c: Connection, roomId: String, event: RoomMessageLikeEvent, content: JSONObject) {
        val encryption = event.encryptionInfo ?: return
        if (!automaticOrigin(encryption,event.sender,event.sender in c.firstContacts) ||
            encryption.senderCurve25519Key.isNullOrBlank() || encryption.sessionId.isNullOrBlank()) return
        if (content.has("m.relates_to") || content.optString("body") != "Group call accepted" ||
            content.optJSONObject("com.vellivex.group_call")?.optString("type") != "accept") return
        val sender = event.sender
        val eventId = event.eventId
        val device = encryption.senderDeviceId ?: return
        scope.launch {
            gate.withLock {
                if (connection !== c || state.value.recovery != MessengerRecovery.Ready) return@withLock
                val origin = GroupCallOrigin(roomId, sender, device)
                synchronized(c.groupCallOrigins) {
                    c.groupCallOrigins[eventId] = origin
                    if (c.groupCallOrigins.size > MAX_NOTIFIED_EVENTS) c.groupCallOrigins.remove(c.groupCallOrigins.keys.first())
                }
                val slot = opened?.takeIf { it.room.id == roomId } ?: return@withLock
                synchronized(slot) {
                    if (!slot.closed) mutableState.update {
                        if (it.selectedRoomId == roomId) it.copy(messages = visibleMessages(slot)) else it
                    }
                }
            }
        }
    }

    private fun onBackgroundMessage(c: Connection, roomId: String, event: RoomMessageLikeEvent, content: JSONObject) {
        val sender = event.sender
        val encryption = event.encryptionInfo ?: return
        if (!automaticOrigin(encryption,sender,sender in c.firstContacts)) return
        val attested = !encryption.senderDeviceId.isNullOrBlank() &&
            !encryption.senderCurve25519Key.isNullOrBlank() && !encryption.sessionId.isNullOrBlank()
        onVerifiedBackground(c,roomId,sender,event.eventId,event.timestamp.toLong(),content,attested)
    }

    private fun onVerifiedBackground(c: Connection, roomId: String, sender: String, eventId: String,
        timestamp: Long, content: JSONObject, attested: Boolean) {
        if (content.has(SHARED_TIMER_FIELD)) {
            val notice = try { readSharedTimer(roomId, eventId, timestamp, content) }
            catch (_: Exception) { return }
            refreshTimerAfterNotice(c, roomId, sender, notice)
            return
        }
        if (content.has(DEVICE_DELIVERY_FIELD) || content.has(GROUP_PROFILE_FIELD) || content.has(GROUP_LABEL_FIELD)) return
        if (content.has(MESSAGE_PIN_FIELD) || content.has(REACTION_FIELD) || content.opt("body") !is String || content.optJSONObject("m.relates_to")?.optString("rel_type") == "m.replace") return
        val groupControl = content.has(GROUP_CALL_FIELD)
        if (groupControl && content.optJSONObject(GROUP_CALL_FIELD)?.optString("type") != "invite") return
        val textMessage = content.optString("msgtype") == "m.text"
        val locationMessage = content.optString("msgtype") == "m.location" && MessengerLocation.parse(content.optString("geo_uri")) != null
        if (!textMessage && !locationMessage && content.optString("msgtype") !in setOf("m.image", "m.video", "m.audio", "m.file")) return

        val pendingAtReceipt = timerRefreshPending(roomId)
        scope.launch {
            gate.withLock {
                if (connection !== c || state.value.recovery != MessengerRecovery.Ready || eventId in c.notifiedEvents) return@withLock
                val room = try {
                    c.client.getRoom(roomId)?.use { roomSnapshot(c, it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@withLock
                }
                if (!c.safety.policy.allows(roomId, sender, eventId, timestamp)) return@withLock
                if (room == null || !isNotificationRoom(room) || sender == c.client.userId() || !room.acceptsSender(sender)) return@withLock
                if ((groupControl || content.has(CALL_INVITE_KEY)) &&
                    maximumDelivery(c.client.userId()).block(c.client.userId(), room, content) != null) return@withLock
                if (groupControl) {
                    if (!attested) return@withLock
                    parseMessengerGroupCallEvent(content, room, sender)?.let(groupInvitations::offer)
                    return@withLock
                }
                c.notifiedEvents += eventId
                if (c.notifiedEvents.size > MAX_NOTIFIED_EVENTS) c.notifiedEvents.remove(c.notifiedEvents.first())
                if (!textMessage && !locationMessage && MatrixMediaFile.parse(content.optJSONObject("file"), c.client.userIdServerName()) == null) return@withLock
                if (content.has(CALL_INVITE_KEY)) {
                    if (textMessage && !room.isGroup && room.peerId == sender) {
                        parseMessengerCallInvite(content)?.takeIf { it.isCurrent(roomId, sender, c.client.userId()) }
                            ?.let(incomingCalls::offer)
                    }
                    return@withLock
                }
                val app = appContext as MessengerApplication
                val text = content.optString("body")
                val now = System.currentTimeMillis()
                val sentAt = timestamp
                // Sender-timed media and view-once events use m.text envelopes.
                val attachment = (!textMessage && !locationMessage) || content.has(VIEW_ONCE_FIELD) ||
                    content.optJSONObject(EXPIRY_FIELD)?.has("media") == true
                val timers = c.safety.policy.incomingTimers
                val localExpiry = when {
                    !room.timerIncoming(c.client.userId(), sender) -> null
                    attachment -> timers.mediaDeadline(roomId, sentAt)
                    textMessage && !content.has(GROUP_REQUEST_FIELD) && messengerTransferName(text) == null ->
                        timers.deadline(roomId, sentAt, eventId, now)
                    else -> null
                }
                val senderExpiry = if (content.has(EXPIRY_FIELD)) {
                    parseTimedText(content, sentAt)?.expiresAt
                        ?: parseTimedMedia(content, sentAt, c.client.userIdServerName(), now)?.expiresAt
                        ?: parseTimedCard(content, sentAt, now)?.expiresAt
                        ?: return@withLock
                } else null
                val sharedExpiry = if (attachment || locationMessage ||
                    textMessage && !content.has(GROUP_REQUEST_FIELD) && messengerTransferName(text) == null)
                    c.safety.policy.sharedDeadline(roomId, sentAt) else null
                val expiresAt = listOfNotNull(localExpiry, senderExpiry, sharedExpiry).minOrNull()
                if (expiresAt != null && expiresAt <= now) return@withLock
                val account = c.client.userId()
                val timerPending = pendingAtReceipt || timerRefreshPending(roomId)
                val preview = if (!timerPending && textMessage && !content.has(PROFILE_SHARE_FIELD) && expiresAt == null && !text.contains("||") && !content.has(VIEW_ONCE_FIELD) && !content.has(EXPIRY_FIELD) && primarySession && !groupControl && !content.has("com.vellivex.call") &&
                    messengerTransferName(text) == null) chatPrivacy.previewForVerifiedText(account, roomId, text, app.emergency.lock.enabled)
                else null
                val reply = if (preview != null && chatPrivacy.quickReplies && isOrdinaryDeliveryText(content) &&
                    !room.isGroup && chatPrivacy.textTimer(account, roomId) == ChatTimerChoice(null))
                    QuickReplyTarget.from(account, room, sender, eventId, timestamp) else null
                mutableBackgroundMessageEvents.tryEmit(VerifiedMessageEvent(eventId, roomId, preview, account, sender, sentAt, reply, expiresAt))
                if (!timerPending && expiresAt == null && attested) {
                    val audience = if (room.isGroup) room.groupDeliveryAudience(c.client.userId()) ?: return@withLock else null
                    val ordinary = if (textMessage) isOrdinaryDeliveryText(content) && messengerTransferName(text) == null
                        else isOrdinaryDeliveryMedia(content, c.client.userIdServerName())
                    if (ordinary) queueDelivery(c, room, DeliveryCandidate(roomId, sender, eventId,
                        timestamp, attachment = !textMessage, revision = room.contactKeyRevision, group = audience))
                }
            }
        }
    }

    // Called only on a freshly decrypted live event, never while loading the timeline or scrolling.
    private fun queueDelivery(c: Connection, room: MessengerRoom, item: DeliveryCandidate) {
        val self = c.client.userId()
        // Throttle all groups together. A busy group cannot consume the queue for direct chats.
        val queue = if (item.group == null) c.deliveries else c.groupDeliveries
        if (!item.eligible(room, self) ||
            !item.current(chatPrivacy.deliverySince(self, room.id, item.attachment, item.group)) ||
            !queue.offer(item)) return
        scope.launch {
            while (isActive) {
                delay(item.group?.batchDelay(self) ?: 650L)
                gate.withLock {
                    if (closed || connection !== c) return@launch
                    val batch = queue.next()
                    if (batch.isEmpty()) return@launch
                    try {
                        withTimeoutOrNull(3_000) { sendDeliveries(c, batch) }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* A best-effort confirmation never interrupts chat or queues an offline retry. */ }
                }
            }
        }
    }

    private suspend fun sendDeliveries(c: Connection, batch: List<DeliveryCandidate>) {
        val self = c.client.userId()
        if (maximumRestricted(self)) return
        val first = batch.first()
        val current = state.value
        if (current.userId != self || current.recovery != MessengerRecovery.Ready ||
            current.connection != MessengerConnection.Synced || !erasure.permitsSessionAccess()) return
        val info = current.rooms.firstOrNull { it.id == first.room } ?: return
        if (!first.eligible(info, self)) return
        // Recheck cross-signing, encryption, the exact consenting roster and posting permission.
        checkCanSendTo(c, info, requireJoinedPeer = true)
        val verified = requireRoom(c, info.id).use { roomSnapshot(c, it) } ?: return
        if (!first.eligible(verified, self)) return
        val textSince = chatPrivacy.deliverySince(self, info.id, group = first.group)
        val mediaSince = chatPrivacy.deliverySince(self, info.id, attachment = true, group = first.group)
        val ids = batch.filter { item ->
            item.eligible(verified, self) && item.eligible(info, self) &&
                item.current(if (item.attachment) mediaSince else textSince) &&
                !c.safety.policy.incomingTimers.protectedAt(item.room, item.at, item.attachment) &&
                !timerRefreshPending(item.room) && c.safety.policy.sharedDeadline(item.room, item.at) == null &&
                c.safety.policy.allows(item.room, item.peer, item.event, item.at)
        }.map { it.event }
        if (ids.isEmpty() || closed || !erasure.permitsSessionAccess()) return
        requireRoom(c, info.id).use {
            it.sendProtected(c, encryptedDeliveryContent(ids, first.group).toString(),
                RequestConfigOverride(retryLimit = 0uL, timeout = null))
        }
    }

    private fun automaticActive(c: Connection) =
        !closed && connection === c && c.recoveryConfirmed && c.blocksReady && !c.authRejected &&
            erasure.permitsSessionAccess() && state.value.recovery == MessengerRecovery.Ready &&
            state.value.connection == MessengerConnection.Synced

    private fun channels(c: Connection, info: MessengerRoom) =
        c.automatic.computeIfAbsent(info.id) { AutomaticChannels(c.client.userId(),it) }

    // A read-only member can acknowledge a joined sender's setup over Olm.
    // This check is never used as authorisation to post to a room.
    private suspend fun checkSetupMembership(c: Connection, info: MessengerRoom) {
        if (info.canPost) return checkCanSendTo(c,info,!info.selfNotes)
        check(info.isGroup && info.canReadHistory && isNotificationRoom(info))
        requireRoom(c,info.id).use { room ->
            val current = checkNotNull(roomSnapshot(c,room))
            check(!current.canPost && isNotificationRoom(current) &&
                sameRoomRoster(info,current) && current.contactKeyRevision == info.contactKeyRevision &&
                room.latestEncryptionState() == EncryptionState.ENCRYPTED)
        }
    }

    private fun receiveSetupReply(c: Connection, message: org.matrix.rustcomponents.sdk.ToDeviceMessage) {
        if (connection !== c || message.eventType != AUTOMATIC_SETUP_REPLY) return
        val from = attestedConferenceSender(message) { it.user in c.firstContacts } ?: return
        val (room,packet) = readSetupReply(message.content,from.user,c.client.userId()) ?: return
        val channel = c.automatic[room] ?: return
        scope.launch {
            try {
                if (!automaticActive(c) || c.automatic[room] !== channel || from.user in c.safety.policy.blocked) return@launch
                val info = state.value.rooms.singleOrNull { it.id == room } ?: return@launch
                val checked = channel.checked ?: return@launch
                if (!info.isGroup || !info.canPost || !isNotificationRoom(info) ||
                    !sameRoomRoster(checked,info) || checked.contactKeyRevision != info.contactKeyRevision ||
                    from.user !in info.automaticPeers(channel.owner)) return@launch
                // Validate the SDK-attested device against this room's signed
                // and pinned directory. Never create a conversation from a reply.
                val received = channel.change { sessions ->
                    sessions[from.user]?.acceptSetupReply(packet,from.user,from.device,System.currentTimeMillis()) == true
                }
                if (received) scheduleAutomatic(c,info,from.user)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Invalid or expired setup cannot authorise delivery. */ }
        }
    }

    private suspend fun bindAutomatic(c: Connection, info: MessengerRoom, peers: Set<String>,
        fresh: Boolean): AutomaticChannels {
        check(automaticActive(c) && isNotificationRoom(info))
        val owner = c.client.userId()
        val all = info.automaticPeers(owner)
        check(all.containsAll(peers) && peers.none { it in c.safety.policy.blocked })
        val channel = channels(c,info)
        val checked = channel.checked
        if (!fresh && checked != null && sameRoomRoster(checked,info) &&
            checked.contactKeyRevision == info.contactKeyRevision &&
            (if (info.selfNotes) channel.ready(emptySet()) else peers.all(channel::has))) return channel
        checkSetupMembership(c,info)
        val api = MessengerSafetyHttp(auth,c.client.session())
        if (info.selfNotes) {
            suspend fun own(): String = c.client.encryption().use { enc ->
                check(enc.verificationState() == VerificationState.VERIFIED)
                checkNotNull(enc.userIdentity(owner,false)?.use { key ->
                    if (key.isVerified() && !key.hasVerificationViolation()) key.masterKey() else null
                })
            }
            val key = own()
            val identity = checkedAutomaticNotes(owner,info.id,c.client.deviceId(),key,api.list())
            check(own() == key && automaticActive(c))
            channel.bindNotes(identity,sessionStore.protectedStore(c.storeId,automaticNotesRoom(info.id)))
        } else if (peers.isNotEmpty()) {
            val codes = peers.associateWith { checkNotNull(sdkContactCode(c,it,true)) }
            val pairs = try { api.protectedPairs(info.id,codes) }
            catch (failure: IllegalArgumentException) {
                fail("Encryption needs one current phone per account. Check linked devices and contact keys.")
            }
            for ((peer,code) in codes) check(sdkContactCode(c,peer,false)?.qr == code.qr)
            check(automaticActive(c))
            checkSetupMembership(c,info)
            for ((peer,pair) in pairs) {
                try { sessionStore.protectedStore(c.storeId,automaticTrustRoom(peer)).pinAutomaticTrust(pair) }
                catch (failure: Exception) {
                    flagContact(c,peer,ContactComparison.Changed)
                    fail("A contact or device key changed. Sending is paused until the change is checked.")
                }
            }
            channel.bind(pairs) { sessionStore.protectedStore(c.storeId,it) }
        }
        channel.checked = info
        if (!info.selfNotes && channel.ready(all) && !legacyServerGroupFixture(c))
            saveSealedHistory(c,withTimerStatus(c,info),channel)
        return channel
    }

    // Read the latest received setup frames after cold start. Skip all user
    // payloads here. Remote sender, room and shield come from the SDK.
    private suspend fun recoverAutomatic(c: Connection, room: Room, channel: AutomaticChannels, peers: Set<String>) {
        if (peers.isEmpty()) return
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        room.timeline().use { timeline ->
            val handle = timeline.addListener(object : TimelineListener {
                override fun onUpdate(diff: List<TimelineDiff>) {
                    try {
                        val packets = mutableListOf<AutomaticEvent>()
                        for (change in diff) {
                            val items = when (change) {
                                is TimelineDiff.Reset -> change.values.takeLast(512)
                                is TimelineDiff.Append -> change.values.takeLast(512)
                                is TimelineDiff.PushBack -> listOf(change.value)
                                else -> emptyList()
                            }
                            for (item in items) {
                                val event = item.asEvent() ?: continue
                                try {
                                    if (!event.isRemote || event.isOwn || event.sender !in peers ||
                                        !automaticTimelineOrigin(c,event)) continue
                                    val id = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId ?: continue
                                    val content = originalContent(event) ?: continue
                                    val packet = automaticTarget(content,channel.owner,event.sender) ?: continue
                                    if (packet.kind != "data") packets.add(
                                        AutomaticEvent(packet,id,event.timestamp.toLong(),Long.MAX_VALUE,false))
                                } finally { event.destroy() }
                            }
                        }
                        if (packets.isNotEmpty()) channel.change { sessions ->
                            val now = System.currentTimeMillis()
                            for ((sender,events) in packets.groupBy { it.packet.sender })
                                sessions[sender]?.ingest(events.takeLast(512),now)
                        }
                    } catch (_: Exception) { /* Incomplete setup stays closed. */ }
                    finally {
                        diff.forEach(TimelineDiff::destroy)
                        first.complete(Unit)
                    }
                }
            })
            try { withTimeoutOrNull(1_400) { first.await() } }
            finally { handle.cancel(); handle.close() }
        }
    }

    // The SDK can retain the sender trust level with a previously shared
    // Megolm key. When someone completes SAS, start a fresh outbound Matrix
    // session before sending to them. Do not replace the inner pair or relax
    // the received event's shield, even for the very next message.
    private suspend fun rotateVerifiedOutbound(c: Connection, info: MessengerRoom, room: Room,
        channel: AutomaticChannels) {
        if (info.selfNotes || !info.canPost) return
        val verified = info.automaticPeers(channel.owner) - c.firstContacts
        if (verified.isEmpty()) return
        val previous = c.verifiedOutbound[info.id].orEmpty()
        val added = verified - previous
        if (added.isEmpty()) return
        check(automaticActive(c) && c.automatic[info.id] === channel)
        room.discardRoomKey()
        check(automaticActive(c) && c.automatic[info.id] === channel)
        channel.change { sessions -> added.forEach { sessions[it]?.afterVerification() } }
        c.verifiedOutbound[info.id] = verified
    }

    private suspend fun advanceAutomatic(c: Connection, info: MessengerRoom, room: Room,
        channel: AutomaticChannels, peers: Set<String>) {
        rotateVerifiedOutbound(c,info,room,channel)
        repeat(3) {
            val outgoing = channel.controls(peers,System.currentTimeMillis(),repliesOnly = !info.canPost)
            if (outgoing.isEmpty()) return
            if (!info.canPost) {
                check(info.isGroup)
                checkSetupMembership(c,info)
                for (packet in outgoing) {
                    val peer = packet.recipient
                    val device = channel.change { it.getValue(peer).pair.other }
                    check(automaticActive(c) && channel === c.automatic[info.id] &&
                        peer !in c.safety.policy.blocked && device.isNotBlank() && device != "*")
                    val reply = c.client.sendEncryptedToDeviceMessage(AUTOMATIC_SETUP_REPLY,
                        mapOf(peer to listOf(device)),packet.setupReply(info.id))
                    check(reply.failures.isEmpty())
                    channel.sent(listOf(packet))
                }
                return@repeat
            }
            for ((json,packets) in automaticBatches(outgoing)) {
                checkCanSendTo(c,info,true)
                check(automaticActive(c) && channel === c.automatic[info.id])
                room.sendRaw("m.room.message",json,RequestConfigOverride(retryLimit=0uL,timeout=null))
                channel.sent(packets)
            }
        }
    }

    // Setup runs in normal sync. Never make a caller approve, copy or scan a
    // second set of keys. Neither waiting nor retrying posts any chat content.
    private fun scheduleAutomatic(c: Connection, info: MessengerRoom, peer: String? = null,
        incoming: AutomaticEvent? = null, device: String? = null) {
        if (!automaticActive(c) || !isNotificationRoom(info) || (!info.canPost && !info.isGroup)) return
        val channel = channels(c,info)
        val now = android.os.SystemClock.elapsedRealtime()
        if (peer == null && (now < channel.nextCheck || !channel.work.compareAndSet(false,true))) return
        scope.launch {
            try {
                gate.withLock {
                    if (!automaticActive(c) || c.automatic[info.id] !== channel) return@withLock
                    requireRoom(c,info.id).use { room ->
                        val current = roomSnapshot(c,room) ?: return@use
                        if (!sameRoomRoster(info,current) || !isNotificationRoom(current)) return@use
                        val joined = current.automaticPeers(channel.owner)
                        val peers = if (peer != null) setOf(peer) else joined
                        if (peer != null && peer !in joined) return@use
                        bindAutomatic(c,current,peers,false)
                        if (incoming != null) channel.receive(incoming,device)
                        if (!current.selfNotes) {
                            if (channel.snapshotPending || peers.any { !channel.ready(setOf(it)) } && peer == null)
                                recoverAutomatic(c,room,channel,peers)
                            advanceAutomatic(c,current,room,channel,peers)
                        }
                        val cold = channel.snapshotPending
                        if (channel.ready(peers) && !current.selfNotes && !current.isGroup &&
                            channel.privateComplete !== channel.privateEpoch) recoverPrivate(c,current,channel)
                        channel.snapshotPending = cold && !current.isGroup && !current.selfNotes && !channel.ready(peers)
                        if (cold && channel.ready(peers) && !current.selfNotes &&
                            (!current.isGroup || current.members.size == 3)) catchUpLatestCall(c,room,current)
                        channel.nextCheck = when {
                            !channel.ready(joined) -> android.os.SystemClock.elapsedRealtime() + 60_000L
                            !current.isGroup && !current.selfNotes && channel.privateComplete !== channel.privateEpoch ->
                                android.os.SystemClock.elapsedRealtime() + 10_000L
                            else -> Long.MAX_VALUE
                        }
                        if (channel.ready(peers)) mutableInboxChanges.tryEmit(info.id)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (BuildConfig.DEBUG) recordSetupFailure(failure)
                channel.nextCheck = android.os.SystemClock.elapsedRealtime() + 30_000L
            }
            finally { if (peer == null) channel.work.set(false) }
        }
    }

    // The emulator can report where setup paused without logging user IDs,
    // event contents, keys, file paths, server replies or exception messages.
    @Volatile private var setupFailureSite = "none"
    private fun recordSetupFailure(failure: Exception) {
        if (!BuildConfig.DEBUG) return
        setupFailureSite = failure.stackTrace.asSequence().filter {
            it.className.startsWith("com.vellivex.messenger.")
        }.take(3).joinToString(",") { frame ->
            frame.className.substringAfterLast('.').substringBefore('$').filter { it.isLetterOrDigit() }.take(60) +
                "@" + frame.lineNumber
        }
    }

    internal fun setupTestStatus(room: String): String {
        check(BuildConfig.DEBUG)
        val current = state.value.rooms.firstOrNull { it.id == room }
        val channel = connection?.automatic?.get(room)
        val summary = try {
            channel?.change { all ->
                val rows = all.values
                "peers=" + rows.size + ",offers=" + rows.count { it.hasPeerOffer } +
                    ",ready=" + rows.count { it.ready } + ",pending=" + rows.count { it.pending } +
                    ",incomplete=" + rows.count { it.incomplete }
            } ?: "inactive"
        } catch (_: Exception) { "closed" }
        return "trusted=" + current?.peerVerified + ",first=" + current?.firstContact +
            ",checked=" + (channel?.checked != null) + "," + summary + ",site=" + setupFailureSite
    }

    private suspend fun requireAutomatic(c: Connection, room: Room, info: MessengerRoom): AutomaticChannels =
        readyAutomatic(c,room,info,15_000L) ?: fail("Waiting for encryption. Everyone needs to open the updated app and connect once. Nothing was sent.")

    private suspend fun readyAutomatic(c: Connection, room: Room, info: MessengerRoom, wait: Long): AutomaticChannels? {
        val peers = info.automaticPeers(c.client.userId())
        val channel = bindAutomatic(c,info,peers,true)
        if (channel.ready(peers)) return channel
        recoverAutomatic(c,room,channel,peers)
        val ready = withTimeoutOrNull(wait) {
            while (!channel.ready(peers)) {
                advanceAutomatic(c,info,room,channel,peers)
                if (!channel.ready(peers)) delay(180L)
            }
            true
        }
        if (ready != true) return null
        channel.nextCheck = if (!info.selfNotes && !info.isGroup &&
            channel.privateComplete !== channel.privateEpoch) 0L else Long.MAX_VALUE
        return channel
    }

    // Only the pinned Vellivex deployment is allowed to receive the mailbox
    // management credential. Anonymous deposits never take a session token.
    private fun sealedToken(c: Connection): String {
        check(automaticActive(c) && primarySession && !c.keyLogConflict)
        val session = c.client.session()
        check(auth.checkedBaseUrl(session.homeserverUrl) == SEALED_ORIGIN &&
            session.userId == state.value.userId && session.deviceId == c.client.deviceId())
        return session.accessToken
    }

    // No API endpoint, certificate or credential override. The fixture is
    // available only to isolated SDK clients on the synthetic loopback stack.
    private fun sealedFixtureFor(c: Connection): SealedTestMailbox? {
        val fixture = sealedFixture ?: return null
        check(BuildConfig.DEBUG && !primarySession && sessionNamespace.startsWith("sealed-fixture-") &&
            c.client.userIdServerName() == "vellivex-dev.local" && automaticActive(c) && !c.keyLogConflict)
        val session = c.client.session()
        val origin = java.net.URI(auth.checkedBaseUrl(session.homeserverUrl))
        check(origin.scheme == "http" && origin.host == "127.0.0.1" && origin.port > 0 &&
            session.userId == state.value.userId && session.userId == c.client.userId() &&
            session.userId.matches(Regex("@vx_[0-9a-f]{32}:vellivex-dev[.]local")) &&
            session.deviceId == c.client.deviceId())
        return fixture
    }

    private fun sealedHandle(c: Connection): String =
        if (sealedFixtureFor(c) == null) sealedToken(c) else c.client.deviceId()

    private fun sealedManage(c: Connection, operation: String, handle: String, body: JSONObject): JSONObject {
        val fixture = sealedFixtureFor(c) ?: return PrivateDrop.manage(operation,handle,body)
        check(handle == c.client.deviceId())
        return fixture.manage(operation,c.client.userId(),c.client.deviceId(),body)
    }

    private fun sealedConflict(c: Connection, checkpoint: String): Nothing {
        c.keyLogConflict = true
        sessionStore.saveKeyLog(c.storeId,KeyLogRecord(checkpoint,true))
        fail("Signed key histories disagree. Sending has paused. Keep this phone signed in for review.")
    }

    private fun sealedCompare(c: Connection, snapshot: TransparencySnapshot, note: String) {
        try { snapshot.requireConsistent(note) }
        catch (problem: TransparencyFailure) {
            if (problem.reason == TransparencyProblem.Fork) sealedConflict(c,snapshot.checkpoint)
            c.keyViewUntil = 0
            fail("The other phone has a different key log view. Refresh before trying again.")
        }
    }

    // No publication or account lookup here. The complete, signed directory
    // is retrieved without identifiers. Cache only within this connection.
    private fun sealedSnapshot(c: Connection): TransparencySnapshot {
        sealedHandle(c)
        val before = sessionStore.keyLog(c.storeId)
        check(before?.conflict != true)
        val now = android.os.SystemClock.elapsedRealtime()
        c.keyView?.let { if (RELEASE_WITNESS_PIN == null && now < c.keyViewUntil && before?.checkpoint == it.checkpoint) return it }
        val view = try {
            val fixture = sealedFixtureFor(c)
            if (fixture == null) MessengerTransparency(DIRECTORY_PIN, RELEASE_WITNESS_PIN).read(before?.checkpoint)
            else fixture.snapshot(before?.checkpoint)
        }
        catch (problem: TransparencyFailure) {
            if (problem.reason == TransparencyProblem.Fork && before != null) sealedConflict(c,before.checkpoint)
            fail("Could not check the signing log. Sealed delivery will wait for a connection.")
        }
        check(automaticActive(c))
        sessionStore.saveKeyLog(c.storeId,KeyLogRecord(view.checkpoint,false))
        c.keyView = view
        c.keyViewUntil = now + 60_000L
        return view
    }

    private suspend fun sealedTrust(c: Connection, channel: AutomaticChannels, peers: Set<String>,
        view: TransparencySnapshot) {
        check(peers.isNotEmpty() && peers.all { isOtherLocalUser(c,it) && it !in c.safety.policy.blocked &&
            !c.contactMonitor.interrupted(it) })
        c.client.encryption().use { enc ->
            check(enc.verificationState() == VerificationState.VERIFIED)
            for (id in peers + channel.owner) {
                val master = checkNotNull(enc.userIdentity(id,false)?.use { key ->
                    check(!key.hasVerificationViolation() &&
                        (key.isVerified() || (id != channel.owner && automaticIdentityAccepted(key,
                            verifiedOnly = requireSas(c, enc, id, key.masterKey())))))
                    key.masterKey()
                })
                val lookup = sealedFixtureFor(c)?.syntheticLogId(id) ?: id
                val status = view.status(lookup, master)
                if (!acceptableLogEntry(status, view.witnessed, RELEASE_WITNESS_PIN != null)) {
                    if (status == TransparencyStatus.Mismatch || status == TransparencyStatus.Revoked)
                        fail("A logged key changed or was withdrawn. Check the contact codes and key log.")
                    fail("An independent check of every logged key is required. Sealed delivery is paused.")
                }
            }
        }
        for (peer in peers) channel.sealedStatus(peer).checkpoint?.let { sealedCompare(c,view,it) }
    }

    private suspend fun sealedGuard(c: Connection, info: MessengerRoom, channel: AutomaticChannels, peers: Set<String>) {
        check(automaticActive(c) && c.automatic[info.id] === channel && channel.ready(peers) &&
            !c.keyLogConflict && !info.selfNotes && info.automaticPeers(channel.owner).containsAll(peers))
        val current = checkNotNull(state.value.rooms.singleOrNull { it.id == info.id })
        check(if (info.isGroup) sealedGroupMatches(info,current,channel.owner)
            else current.sameVerifiedContact(info) && info.contactKeyRevision == current.contactKeyRevision &&
                current.peerId == info.peerId && !current.contactKeyChanged && !current.contactComparison.requiresCheck)
        check(peers.none { it in c.safety.policy.blocked || c.contactMonitor.interrupted(it) })
        checkSetupMembership(c,info)
        check(automaticActive(c) && c.automatic[info.id] === channel)
    }

    private suspend fun offerSealed(c: Connection, info: MessengerRoom, room: Room, channel: AutomaticChannels,
        peers: Set<String>, view: TransparencySnapshot) {
        val need = peers.filter { val status = channel.sealedStatus(it)
            !status.automaticLocal && !status.revoking }
        if (need.isEmpty()) return
        val pending = mutableListOf<AutomaticPacket>()
        try {
            for (peer in need) {
                sealedGuard(c,info,channel,setOf(peer))
                sealedManage(c,"provision",sealedHandle(c),channel.sealedProvision(peer))
                sealedGuard(c,info,channel,setOf(peer))
                pending.add(channel.sealedSetup(peer,System.currentTimeMillis(),view.checkpoint))
            }
            for ((wire,batch) in automaticBatches(pending.toList())) {
                sealedGuard(c,info,channel,peers)
                if (info.canPost) {
                    room.sendRaw("m.room.message",wire,RequestConfigOverride(retryLimit=0uL,timeout=null))
                } else {
                    check(info.isGroup)
                    for (packet in batch) {
                        val id = packet.recipient
                        val device = channel.change { it.getValue(id).pair.other }
                        check(device.isNotBlank() && device != "*")
                        val reply = c.client.sendEncryptedToDeviceMessage(AUTOMATIC_SETUP_REPLY,
                            mapOf(id to listOf(device)),packet.setupReply(info.id))
                        check(reply.failures.isEmpty())
                    }
                }
                channel.sent(batch)
                pending.removeAll(batch.toSet())
            }
        } finally { if (pending.isNotEmpty()) channel.release(pending) }
    }

    internal suspend fun sealedState(owner: String, selected: MessengerRoom): SealedDeliveryState? =
        withContext(Dispatchers.IO) {
            gate.withLock {
                val c = connection ?: return@withLock null
                if ((!primarySession && sealedFixture == null) || !automaticActive(c) || selected.selfNotes ||
                    state.value.userId != owner || state.value.selectedRoomId != selected.id) return@withLock null
                val channel = c.automatic[selected.id] ?: return@withLock SealedDeliveryState(false)
                try {
                    val now = System.currentTimeMillis()
                    val peers = selected.automaticPeers(owner)
                    val ready = !c.keyLogConflict && peers.all { channel.sealedStatus(it).automaticReady }
                    val outstanding = channel.sealedPendingAll(now)
                    val item = outstanding.entries.firstOrNull() ?: return@withLock SealedDeliveryState(ready)
                    val group = channel.sealedPendingPayload(item.key,now)?.has(PRIVATE_ROSTER_FIELD) == true
                    SealedDeliveryState(ready,item.value.eventId,item.value.at,group)
                } catch (_: Exception) { SealedDeliveryState(false) }
            }
        }

    internal suspend fun resolveSealed(owner: String, selected: MessengerRoom, expected: String, retry: Boolean): Boolean =
        operation(false,"Could not resolve the pending message. Reopen this chat and verify its recipients.") {
            val c = safetySession(owner)
            val id = selected.id
            val current = state.value.selectedRoom?.takeIf { it.id == id && !it.selfNotes } ?: return@operation false
            if (current.isGroup) check(sealedGroupMatches(selected,current,owner))
            else check(current.sameVerifiedContact(selected))
            val channel = c.automatic[id] ?: return@operation false
            val now = System.currentTimeMillis()
            val pending = channel.sealedPendingAll(now).filterValues { it.eventId == expected }
            if (pending.isEmpty()) return@operation false
            val draft = checkNotNull(channel.sealedPendingPayload(pending.keys.first(),now))
            // Private group deliveries must go through the current roster
            // and its own queue. Never turn them into direct chat retries.
            if (draft.has(PRIVATE_ROSTER_FIELD)) {
                if (retry) {
                    requireStandardAction(c, MAXIMUM_GROUP_BLOCK)
                    drainPrivate(c)
                }
                return@operation retry
            }
            if (retry) {
                check(channel.sealedMatching(draft,now) && !c.safety.policy.deleted(id,expected,pending.values.first().at))
                requireRoom(c,id).use { room ->
                    checkCanSendTo(c,current,true)
                    check(requireAutomatic(c,room,current) === channel)
                    check(channel.sealedMatching(draft,System.currentTimeMillis()))
                    sendSealedContent(c,current,room,channel,current.automaticPeers(owner),draft,null,null,expected)
                }
            } else {
                for ((peer,mail) in pending) channel.sealedDiscard(peer,mail.id)
                if (current.isGroup) saveTimelinePolicy(c,c.safety.policy.hide(id,expected),opened)
            }
            showSealed(c,current,channel)
            true
        }

    private suspend fun sendSealedContent(c: Connection, info: MessengerRoom, room: Room, channel: AutomaticChannels,
        peers: Set<String>, content: JSONObject, reference: String?, beforeSend: ((MessengerRoom) -> Unit)?,
        retryOnly: String? = null): String {
        if (retryOnly != null) requireMaximumDelivery(c, info, content)
        sealedGuard(c,info,channel,peers)
        val view = sealedSnapshot(c)
        sealedTrust(c,channel,peers,view)
        offerSealed(c,info,room,channel,peers,view)
        if (peers.any { !channel.sealedStatus(it).automaticReady })
            fail("Waiting for sealed delivery. Ask the other person to open the updated app, then send again. No message was sent.")
        sealedGuard(c,info,channel,peers)
        val now = System.currentTimeMillis()
        val previous = channel.sealedPendingAll(now)
        if (retryOnly != null) check(previous.isNotEmpty() && previous.values.all { it.eventId == retryOnly })
        if (reference != null && previous.isEmpty()) {
            val event = sealedEventId(info.id,channel.owner,reference)
            if (channel.sealedRows(now).any { it.own && it.id == event &&
                    sealedContentMatches(it.content,content) }) return event
        }
        if (!content.has(PRIVATE_ROSTER_FIELD)) {
            check(!c.timerPending(info.id) && c.timerReady(info.id))
            if (sealedTextTimerApplies(content)) {
                val timer = outgoingTextTimer(c,info)
                val lifetime = previous.values.firstOrNull()?.let { it.expires - it.at }
                    ?: (automaticExpiry(content,now) - now)
                if (timer != null && lifetime > timer.millis)
                    fail("The disappearing timer is shorter now. Check the message before sending.")
            }
        }
        val mail = if (previous.isEmpty()) channel.sealedPrepare(content,now,view.checkpoint,reference)
        else {
            if (!channel.sealedMatching(content,now,reference))
                fail("Another sealed send hasn't been confirmed. Retry that message or discard the pending copy first.")
            previous
        }
        check(mail.isNotEmpty() && (previous.isNotEmpty() || mail.keys == peers) && peers.containsAll(mail.keys))
        val id = checkNotNull(mail.values.map { it.eventId }.distinct().single())
        for ((peer,item) in mail) {
            sealedGuard(c,info,channel,peers)
            sealedCompare(c,view,item.checkpoint)
            val at = System.currentTimeMillis()
            check(channel.sealedCanSend(peer,item,at) && at < item.expires)
            if (!content.has(PRIVATE_ROSTER_FIELD)) {
                check(!c.timerPending(info.id) && c.timerReady(info.id))

            }
            requireMaximumDelivery(c, info, content)
            beforeSend?.invoke(info)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            try {
                val fixture = sealedFixtureFor(c)
                if (fixture == null) PrivateDrop.deposit(item.body) else fixture.deposit(item.body)
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                mutableInboxChanges.tryEmit(info.id)
                fail("Delivery unconfirmed. Retry the same sealed message. A recipient may already have received it.")
            }
            channel.sealedSent(peer,item.id,System.currentTimeMillis())
        }
        saveSealedHistory(c,info,channel)
        showSealed(c,info,channel)
        return id
    }

// One fair, bounded round robin for the signed-in account. Do not wake
    // Android or run another service. A slow poll runs outside the UI gate.
    private fun startSealedWorker(c: Connection) {
        if ((!primarySession && sealedFixture == null) || c.sealedWorker?.isActive == true || legacyServerGroupFixture(c)) return
        c.sealedWorker = scope.launch {
            val clock = SealedPollClock()
            while (!closed && connection === c && erasure.permitsSessionAccess()) {
                delay(500L)
                if (!automaticActive(c) || c.keyLogConflict) continue
                val rooms = state.value.rooms.filter { !it.selfNotes && it.peerVerified && !it.contactKeyChanged &&
                    isNotificationRoom(it) && c.automatic[it.id]?.checked != null }
                val tick = android.os.SystemClock.elapsedRealtime()
                val id = clock.next(rooms.map { it.id },state.value.selectedRoomId,tick) ?: continue
                try {
                    val info = rooms.single { it.id == id }
                    val channel = c.automatic[id] ?: continue
                    val peers = info.automaticPeers(channel.owner)
                    if (!channel.ready(peers)) {
                        scheduleAutomatic(c,info)
                        continue
                    }
                    for (peer in peers) {
                        val pickup = gate.withLock {
                            if (!automaticActive(c) || c.automatic[id] !== channel || !c.timerReady(id) ||
                                c.timerPending(id) || !c.historyRoomsReady.value) return@withLock null
                            sealedGuard(c,info,channel,setOf(peer))
                            val status = channel.sealedStatus(peer)
                            if (status.revoking) return@withLock null
                            if (!status.automaticLocal) {
                                val view = sealedSnapshot(c)
                                sealedTrust(c,channel,setOf(peer),view)
                                requireRoom(c,id).use { room ->
                                    rotateVerifiedOutbound(c,info,room,channel)
                                    offerSealed(c,info,room,channel,setOf(peer),view)
                                }
                            }
                            if (!channel.sealedStatus(peer).automaticReady) return@withLock null
                            val request = channel.sealedPoll(peer) ?: return@withLock null
                            sealedHandle(c) to request
                        } ?: continue
                        val response = sealedManage(c,"poll",pickup.first,pickup.second)
                        if (response.getJSONArray("messages").length() == 0) continue
                        val ack = gate.withLock {
                            sealedGuard(c,info,channel,setOf(peer))
                            check(c.timerReady(id) && !c.timerPending(id) && pickup.first == sealedHandle(c))
                            if (info.isGroup) requireRoom(c,id).use {
                                check(peer in it.sealedSenders(info,channel.owner))
                            }
                            val view = sealedSnapshot(c)
                            sealedTrust(c,channel,setOf(peer),view)
                            val at = System.currentTimeMillis()
                            val known = channel.sealedRows(at).mapTo(hashSetOf()) { it.id }
                            val result = channel.sealedReceive(peer,response,at,pickup.second) { sealedCompare(c,view,it) }
                            // Receipt storage precedes UI publication and network ack.
                            val rows = channel.sealedRows(at).filter { !it.own && it.peer == peer &&
                                c.safety.policy.allows(id,peer,it.id,it.at) }
                            val removed = sealedRemovals(saveSealedHistory(c,info,channel,at).filter {
                                !it.own && it.peer == peer && c.safety.policy.allows(id,peer,it.id,it.at)
                            })
                            if (removed.isNotEmpty()) {
                                var next = c.safety.policy
                                for (target in removed) next = next.hide(id,target)
                                saveTimelinePolicy(c,next,opened?.takeIf { it.room.id == id })
                            }
                            var changed = false
                            for (row in rows) {
                                if (row.id in removed || row.content.has(SEALED_REMOVAL)) continue
                                if (row.content.has(PRIVATE_ROSTER_FIELD)) {
                                    check(!info.isGroup && privateDirect(c,peer)?.id == id)
                                    if (privateBook(c).receive(peer,row.content,at)) changed = true
                                    continue
                                }
                                if (row.id in known) continue
                                if (isProtectedMediaContent(row.content) &&
                                    parseProtectedMedia(row.content,row.at,c.client.userIdServerName(),at) == null) continue
                                onVerifiedBackground(c,id,peer,row.id,row.at,row.content,true)
                            }
                            if (changed) updatePrivate(c,privateBook(c))
                            showSealed(c,info,channel)
                            result
                        }
                        if (ack != null && automaticActive(c) && c.automatic[id] === channel)
                            sealedManage(c,"ack",pickup.first,ack)
                        if (response.optBoolean("more")) clock.more(id)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) {
                    clock.pause(id,android.os.SystemClock.elapsedRealtime())
                    if (BuildConfig.DEBUG) recordSetupFailure(e)
                }
            }
        }
    }

    private fun archive(c: Connection, room: String) =
        c.sealedHistory.computeIfAbsent(room) { sessionStore.sealedArchive(c.storeId,room) }

    private fun saveSealedHistory(c: Connection, info: MessengerRoom, channel: AutomaticChannels,
        at: Long = System.currentTimeMillis()): List<SealedRow> {
        val recent = channel.sealedRows(at)
        if (!c.timerReady(info.id) || c.timerPending(info.id) || c.keyLogConflict ||
            !automaticActive(c) || c.automatic[info.id] !== channel) return recent
        return try {
            val pending = channel.sealedPendingAll(at).values.map { it.eventId }.toSet()
            archive(c,info.id).update(info,channel.owner,c.safety.policy,recent,pending)
        } catch (_: Exception) { recent }
    }

    private fun showSealed(c: Connection, info: MessengerRoom, channel: AutomaticChannels) {
        if (!automaticActive(c) || c.automatic[info.id] !== channel) return
        mutableInboxChanges.tryEmit(info.id)
        opened?.takeIf { it.room.id == info.id }?.let { slot ->
            synchronized(slot) {
                if (!slot.closed && opened === slot) {
                    val messages = visibleMessages(slot)
                    mutableState.update { if (it.selectedRoomId == info.id) it.copy(messages=messages) else it }
                }
            }
        }
    }

    private fun matrixStateReference(content: JSONObject) = content.has(GROUP_PROFILE_FIELD) ||
        content.has(GROUP_LABEL_FIELD) || content.has(SHARED_TIMER_FIELD) ||
        content.has(CALL_INVITE_KEY) || content.has(GROUP_CALL_FIELD)

    private suspend fun Room.sendProtected(c: Connection, raw: String, config: RequestConfigOverride,
        sealedReference: String? = null,
        beforeSend: ((MessengerRoom) -> Unit)? = null): String {
        val info = roomSnapshot(c,this) ?: fail("Reopen this chat to check who can receive messages.")
        check(isNotificationRoom(info) && info.canPost && automaticActive(c))
        val content = JSONObject(raw)
        requireMaximumDelivery(c, info, content)
        require(!content.automaticEnvelope() && !content.has(PROTECTED_FIELD))
        if (content.has(PRIVATE_ROSTER_FIELD)) require(!info.isGroup && !info.selfNotes && info.peerId != null)
        val server = c.client.userIdServerName()
        if (isProtectedMediaContent(content)) require(parseProtectedMedia(content,1L,server,1L) != null)
        val channel = requireAutomatic(c,this,info)
        rotateVerifiedOutbound(c,info,this,channel)
        val peers = info.automaticPeers(channel.owner)
        // The only Matrix-only exceptions are self notes and authenticated
        // signalling/state references. A failed deposit never falls through.
        if (!info.selfNotes && !legacyServerGroupFixture(c) && !matrixStateReference(content)) {
            check(sealedPayloadAllowed(content))
            return sendSealedContent(c,info,this,channel,peers,content,sealedReference,beforeSend)
        }
        val now = System.currentTimeMillis()
        val expires = if (content.has(CALL_INVITE_KEY) || content.has(GROUP_CALL_FIELD))
            callMediaExpiry(content,now) else automaticExpiry(content,now)
        var packets = emptyList<AutomaticPacket>()
        try {
            val json = when {
                info.selfNotes -> channel.note(content,now)
                info.isGroup -> {
                    val group = channel.change { sessions ->
                        AutomaticGroup.seal(info,channel.owner,sessions.filterKeys { it in peers },content,now,expires)
                    }
                    packets = group.packets
                    group.inlineContent() ?: run {
                        val upload = group.upload()
                        val url = try {
                            requireStandardAction(c, MAXIMUM_MEDIA_BLOCK)
                            withTimeoutOrNull(45_000L) { c.client.uploadMedia("application/octet-stream",upload.bytes,null) }
                                ?: fail("The encrypted group message could not be uploaded.")
                        } finally { upload.bytes.fill(0) }
                        group.referenceContent(upload.fileAt(url),server)
                    }
                }
                else -> {
                    val packet = channel.change { it.getValue(peers.single()).seal(content,now,expires) }
                    packets = listOf(packet)
                    packet.content()
                }
            }
            checkCanSendTo(c,info,!info.selfNotes)
            check(automaticActive(c) && channel === c.automatic[info.id] && System.currentTimeMillis() < expires)
            requireMaximumDelivery(c, info, content)
            beforeSend?.invoke(info)
            val id = sendRaw("m.room.message",json,config)
            channel.sent(packets)
            return id
        } catch (failure: Throwable) {
            if (packets.isNotEmpty()) channel.release(packets)
            throw failure
        }
    }
    private fun conferenceProtection(c: Connection, selected: MessengerRoom, channel: AutomaticChannels) =
        object : ConferenceKeyProtection {
            override fun acceptsFirstContact(peer: ConferenceDevice): Boolean {
                if (!automaticActive(c) || c.automatic[selected.id] !== channel || peer.user !in c.firstContacts ||
                    !state.value.permitsConference(selected.id)) return false
                return try {
                    peer.user in selected.automaticPeers(channel.owner) &&
                        channel.change { it[peer.user]?.pair?.other == peer.device }
                } catch (_: Exception) { false }
            }
            private suspend fun current(peer: ConferenceDevice) {
                check(automaticActive(c) && c.automatic[selected.id] === channel && selected.canUseConference())
                check(peer.user in selected.automaticPeers(channel.owner))
                checkCanSendTo(c,selected,true)
                check(channel.change { it[peer.user]?.pair?.other == peer.device })
                val recipient = setOf(peer.user)
                if (!channel.ready(recipient)) {
                    requireRoom(c,selected.id).use { room ->
                        check(withTimeoutOrNull(8_000L) {
                            while (!channel.ready(recipient)) {
                                advanceAutomatic(c,selected,room,channel,recipient)
                                if (!channel.ready(recipient)) delay(150L)
                            }
                            true
                        } == true)
                    }
                    checkCanSendTo(c,selected,true)
                }
                check(automaticActive(c) && c.automatic[selected.id] === channel)
            }
            override suspend fun send(peer: ConferenceDevice, content: JSONObject,
                post: suspend (JSONObject) -> Boolean): Boolean = withContext(Dispatchers.IO) {
                gate.withLock {
                    current(peer)
                    val now = System.currentTimeMillis()
                    val packet = channel.change { it.getValue(peer.user).seal(content,now,now + 60_000L,toDevice = true) }
                    val sent = try {
                        post(JSONObject(packet.content()))
                    } catch (e: Throwable) { channel.release(listOf(packet)); throw e }
                    if (sent) channel.sent(listOf(packet)) else channel.release(listOf(packet))
                    sent
                }
            }
            override suspend fun open(peer: ConferenceDevice, packet: JSONObject): JSONObject? = withContext(Dispatchers.IO) {
                gate.withLock {
                    current(peer)
                    val wire = automaticTarget(packet,channel.owner,peer.user) ?: return@withLock null
                    if (wire.kind != "data") return@withLock null
                    val now = System.currentTimeMillis()
                    val event = AutomaticEvent(wire,"td-" + wire.reference,now,now + 60_000L,false,true)
                    channel.change { it.getValue(peer.user).receiveDevice(event,now) }
                }
            }
        }

    private fun readableAutomaticGroup(info: MessengerRoom, owner: String) =
        info.isGroup && info.encrypted && info.membership == MessengerMembership.Joined && info.canReadHistory &&
            info.members.all { it.verified } && info.members.any {
                it.userId == owner && it.membership == MessengerMembership.Joined && it.membershipEvent != null
            }

    private suspend fun fetchGroupBody(c: Connection, info: MessengerRoom, id: String, outer: JSONObject) {
        val reference = automaticGroupReference(outer,c.client.userIdServerName()) ?: return
        val key = protectedDigest(info.id + "\n" + id + "\n" + outer.toString())
        if (synchronized(c.bundles) { key in c.bundles }) return
        c.bundleGate.withLock {
            if (synchronized(c.bundles) { key in c.bundles }) return@withLock
            if (!automaticActive(c) || !readableAutomaticGroup(info,c.client.userId())) return@withLock
            if (maximumRestricted(c.client.userId())) return@withLock
            val session = c.client.session()
            val bytes = downloadMedia(session,auth.checkedBaseUrl(session.homeserverUrl),reference.file,reference.meta.size)
            synchronized(c.bundles) {
                if (!automaticActive(c) || maximumRestricted(c.client.userId())) { bytes.fill(0); return@withLock }
                while (c.bundles.isNotEmpty() && c.bundles.values.sumOf { it.size } + bytes.size > 8 * 1024 * 1024)
                    c.bundles.remove(c.bundles.keys.first())?.fill(0)
                c.bundles[key] = bytes
            }
        }
    }

    private fun loadGroupBody(c: Connection, info: MessengerRoom, id: String, outer: JSONObject) {
        if (!automaticActive(c) || !c.loadingBundles.add(id)) return
        scope.launch {
            try {
                fetchGroupBody(c,info,id,outer)
                if (!automaticActive(c) || maximumRestricted(c.client.userId())) return@launch
                mutableInboxChanges.tryEmit(info.id)
                gate.withLock {
                    val slot = opened ?: return@withLock
                    if (!automaticActive(c) || !slot.matches(info)) return@withLock
                    val updated = slot.timeline.getEventTimelineItemByEventId(id)
                    // Reattach only for a still-present event with the original id.
                    val current = try {
                        (updated.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId == id &&
                            originalContent(updated)?.toString() == outer.toString()
                    } finally { updated.destroy() }
                    if (current && slot === opened) {
                        requireRoom(c,info.id).use { room ->
                            val fresh = roomSnapshot(c,room) ?: return@use
                            if (sameRoomRoster(info,fresh) && readableAutomaticGroup(fresh,c.client.userId())) {
                                closeTimeline(info.id)
                                attachTimeline(c,room,fresh,restoreLimit = slot.visibleLimit)
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* No fallback to the outer content. */ }
            finally { c.loadingBundles.remove(id) }
        }
    }

    private fun receipts(c: Connection, room: String) = c.history.computeIfAbsent(room) {
        sessionStore.automaticReceipts(c.storeId,room)
    }

    // Called only after authenticating the SDK event. The JSON sender, device
    // and ownership flags are never the source of the identity decision.
    private fun clearAutomatic(c: Connection, info: MessengerRoom, outer: JSONObject, sender: String,
        id: String, at: Long, own: Boolean, device: String? = null, live: Boolean = false,
        labelPointer: GroupLabelKey? = null, cachedOnly: Boolean = false,
        receipt: ((AutomaticEvent,JSONObject,JSONObject) -> Unit)? = null): JSONObject? {
        try {
            val channel = c.automatic[info.id]
            val bound = channel?.checked
            val owner = c.client.userId()
            if (cachedOnly && (live || own || !isNotificationRoom(info) || info.selfNotes ||
                sender in c.firstContacts || sender !in info.automaticPeers(owner))) return null
            val history = !live && outer.has(AUTOMATIC_GROUP_FIELD) && readableAutomaticGroup(info,owner)
            if (connection !== c || closed || !c.recoveryConfirmed || !erasure.permitsSessionAccess() ||
                (!isNotificationRoom(info) && !history) || own != (sender == owner) || !id.startsWith('$') || at <= 0 ||
                !c.safety.policy.allows(info.id,sender,id,at)) return null
            val valid = bound != null && sameRoomRoster(bound,info) && bound.contactKeyRevision == info.contactKeyRevision
            val peers = if (!info.peerVerified && history) emptySet() else info.automaticPeers(owner)
            if (!own && sender !in peers && (live || !info.isGroup || !outer.has(AUTOMATIC_GROUP_FIELD))) return null
            val now = System.currentTimeMillis()
            if (info.selfNotes) return if (own && valid) channel?.readNote(outer,now) else null
            if (outer.has(AUTOMATIC_GROUP_FIELD)) {
                if (!info.isGroup || (!valid && !history)) return null
                val server = owner.substringAfter(':')
                val ref = automaticGroupReference(outer,server)
                val raw = if (ref == null) null else {
                    val key = protectedDigest(info.id + "\n" + id + "\n" + outer.toString())
                    synchronized(c.bundles) { c.bundles[key]?.copyOf() } ?: run {
                        loadGroupBody(c,info,id,outer)
                        return null
                    }
                }
                val labels = if (history) {
                    val current = info.members.single { it.userId == owner }.membershipEvent ?: return null
                    receipts(c,info.id).previousLabels(current)
                } else emptySet()
                val group = try { AutomaticGroup.read(outer,info,owner,sender,server,raw,labels) }
                    finally { raw?.fill(0) }
                if (group == null || (live && group.historical)) return null
                // A label update itself replaces the sender's member event. Only the
                // exact notice referenced by that signed member update may arrive late.
                val labelUpdate = !live && valid && isNotificationRoom(info) &&
                    group.onlySenderMembershipChanged && labelPointer == GroupLabelKey(info.id,sender,id)
                var result: JSONObject? = null
                for (event in group.events(owner,id,at,Long.MAX_VALUE)) {
                    val key = (if (valid && !cachedOnly) channel?.receive(event,device,!group.historical || labelUpdate) else null)
                        ?: (if (!live) receipts(c,info.id).read(event,now) else null) ?: continue
                    if (result == null) {
                        val openedBody = group.open(event,key) ?: continue
                        if (labelUpdate && labelPointer?.read(openedBody) == null) return null
                        if (!group.historical && !cachedOnly) receipt?.invoke(event,key,openedBody)
                        result = openedBody
                    }
                }
                if (result != null && !group.historical && !cachedOnly)
                    c.callHistory.record(info,owner,id,sender,at,own,result)
                return result
            }
            val packet = automaticTarget(outer,owner,sender) ?: return null
            val peer = if (own) packet.recipient else sender
            if (peer !in peers || info.isGroup && packet.kind == "data") return null
            val event = AutomaticEvent(packet,id,at,Long.MAX_VALUE,own)
            if (cachedOnly || !valid || channel == null || !channel.has(peer)) {
                if (live && !own && packet.kind != "data") scheduleAutomatic(c,info,peer,event,device)
                return if (!live && packet.kind == "data" && !info.isGroup)
                    receipts(c,info.id).read(event,now) else null
            }
            val body = channel.receive(event,device) ?: (if (!live && packet.kind == "data")
                receipts(c,info.id).read(event,now) else null)
            if (body != null) {
                if (body.has(PRIVATE_ROSTER_FIELD)) {
                    if (!own && !cachedOnly && valid && !info.isGroup && !info.selfNotes)
                        queuePrivate(c,info,sender,id,at,body)
                    return null
                }
                receipt?.invoke(event,body,body)
                c.callHistory.record(info,owner,id,sender,at,own,body)
            }
            if (!own && packet.kind != "data" && live) scheduleAutomatic(c,info,peer)
            return body
        } catch (failure: Exception) {
            if (BuildConfig.DEBUG) recordSetupFailure(failure)
            return null
        }
    }

    private fun clearTimeline(c: Connection, info: MessengerRoom,
        event: org.matrix.rustcomponents.sdk.EventTimelineItem): JSONObject? {
        val id = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId ?: return null
        val value = originalContent(event) ?: return null
        if (!value.automaticEnvelope()) return null
        return clearAutomatic(c,info,value,event.sender,id,event.timestamp.toLong(),event.isOwn)
    }

    private fun receiveBackground(c: Connection, roomId: String, event: RoomMessageLikeEvent) {
        val proof = event.encryptionInfo ?: return
        if (!automaticOrigin(proof,event.sender,event.sender in c.firstContacts)) return
        val outer = try { JSONObject(event.contentJson) } catch (_: Exception) { return }
        if (!outer.automaticEnvelope()) {
            if (outer.has(SHARED_TIMER_FIELD) && proof.shieldStateStrict == ShieldState.None &&
                c.automatic[roomId]?.checked == null) onBackgroundMessage(c,roomId,event,outer)
            return
        }
        val device = proof.senderDeviceId?.takeIf { it.isNotBlank() } ?: return
        if (proof.senderCurve25519Key.isNullOrBlank() || proof.sessionId.isNullOrBlank()) return
        scope.launch {
            try {
                if (!automaticActive(c)) return@launch
                val info = state.value.rooms.singleOrNull { it.id == roomId && isNotificationRoom(it) } ?: return@launch
                val own = event.sender == c.client.userId()
                if (!own && !info.acceptsSender(event.sender)) return@launch
                if (info.isGroup && outer.has(AUTOMATIC_GROUP_FIELD) &&
                    c.safety.policy.allows(roomId,event.sender,event.eventId,event.timestamp.toLong()))
                    fetchGroupBody(c,info,event.eventId,outer)
                val clear = clearAutomatic(c,info,outer,event.sender,event.eventId,event.timestamp.toLong(),
                    own,device,live=true) ?: return@launch
                if (clear.automaticEnvelope() || clear.has(PROTECTED_FIELD)) return@launch
                if (isProtectedMediaContent(clear) && parseProtectedMedia(clear,event.timestamp.toLong(),
                        c.client.userIdServerName(),System.currentTimeMillis()) == null) return@launch
                rememberGroupCallOrigin(c,roomId,event,clear)
                onBackgroundMessage(c,roomId,event,clear)
                mutableInboxChanges.tryEmit(roomId)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Never preview unauthenticated fallback text. */ }
        }
    }

    private fun noticeReader(c: Connection, info: MessengerRoom, label: GroupLabelKey? = null): NoticeReader = { event ->
        if (!automaticTimelineOrigin(c,event)) null else {
            val outer = originalContent(event)
            val id = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId
            if (id == null || outer == null || !outer.automaticEnvelope()) null else {
                if (info.isGroup) fetchGroupBody(c,info,id,outer)
                clearAutomatic(c,info,outer,event.sender,id,event.timestamp.toLong(),event.isOwn,
                    labelPointer = label)?.takeIf { it.opt("msgtype") == "m.notice" }
            }
        }
    }

    private fun automaticTimelineOrigin(c: Connection, event: org.matrix.rustcomponents.sdk.EventTimelineItem): Boolean =
        event.isRemote && automaticShields(event.lazyProvider.getShields(true),event.lazyProvider.getShields(false),
            event.sender in c.firstContacts)

    private fun isNotificationRoom(room: MessengerRoom): Boolean =
        room.membership == MessengerMembership.Joined && room.encrypted && room.peerVerified &&
            !room.contactKeyChanged && !room.contactComparison.requiresCheck

    private suspend fun roomSnapshot(c: Connection, room: Room): MessengerRoom? {
        val info = room.roomInfo()
        return try {
            if (info.isSpace || info.isPublic == true) return null
            val membership = when (info.membership) {
                Membership.INVITED -> MessengerMembership.Invited
                Membership.JOINED -> MessengerMembership.Joined
                else -> return null
            }
            // Ignore rooms created before this test generation. The immutable
            // creation event gates joined rooms, including SDK-restored history.
            // Invitations can carry stripped state. A request cannot open
            // history, and joining always requires the full creation check.
            if (membership == MessengerMembership.Joined && room.id() !in c.currentRooms) {
                val created = room.stateEvents(StateEventType.RoomCreate).singleOrNull { it.stateKey.isEmpty() }
                    ?.timestamp?.toLong() ?: return null
                if (created <= c.conversationStart) return null
                c.currentRooms.add(room.id())
            }
            val snapshot = if (!info.isDirect && !info.isDm) groupSnapshot(c, room, info, membership)
                else directSnapshot(c, room, info, membership)
            val mark = if (membership == MessengerMembership.Joined) c.inboxMarks?.get(room.id()) ?: InboxMark() else InboxMark()
            val count = info.numUnreadMessages.toULong()
            val stamp = if (mark.needsStamp(count)) latestInboxStamp(room) else null
            snapshot?.let { c.safety.policy.visibleRoom(it) }?.let { withTimerStatus(c, it) }?.copy(
                pinned = mark.pinned ?: info.isFavourite, archived = mark.archived ?: info.isLowPriority,
                unread = membership == MessengerMembership.Invited || mark.unreadAt(info.isMarkedUnread, count, stamp))?.let { visible ->
                val channel = c.automatic[visible.id]
                val ready = channel != null && isNotificationRoom(visible) && try {
                    channel.checked?.let { sameRoomRoster(it,visible) && it.contactKeyRevision == visible.contactKeyRevision } == true &&
                        channel.ready(visible.automaticPeers(c.client.userId()))
                } catch (_: Exception) { false }
                visible.copy(automaticReady = ready, firstContact = visible.firstContact || visible.peerId?.let { it in c.firstContacts } == true ||
                    visible.members.any { it.userId in c.firstContacts })
            }
        } finally {
            info.destroy()
        }
    }

    private suspend fun directSnapshot(
        c: Connection, room: Room, info: RoomInfo, membership: MessengerMembership,
    ): MessengerRoom? {
        if (info.activeMembersCount > 2uL) return null
        val peer = when (membership) {
            MessengerMembership.Invited -> info.inviter?.userId
            MessengerMembership.Joined -> room.activeHumanMemberIdsNoSync()
                .filter { it != c.client.userId() }.distinct().singleOrNull()
        }?.takeIf { isOtherLocalUser(c, it) }
        if (peer == null) return null
        var comparison = ContactComparison.None
        var firstContact = false
        val trust = if (membership == MessengerMembership.Joined) {
            c.client.encryption().use { encryption ->
                val identity = encryption.userIdentity(peer, false)
                identity.use {
                    val key = it?.masterKey()
                    val changed = it?.hasVerificationViolation() == true ||
                        (it != null && !it.isVerified() && it.wasPreviouslyVerified())
                    if (changed && state.value.lostVerifiedContact(c.client.userId(), info.id, peer, c.safety.policy.blocked))
                        flagContact(c, peer, ContactComparison.Changed)
                    val paired = info.encryptionState == EncryptionState.ENCRYPTED && info.joinedMembersCount == 2uL &&
                        info.invitedMembersCount == 0uL && info.activeServiceMembersCount == 0uL
                    val eligible = automaticIdentityAccepted(it, changed)
                    comparison = contactComparison(c, encryption, peer, key,
                        paired && eligible && (!chatPrivacy.verifiedOnly || it?.isVerified() == true))
                    val acceptable = eligible && (it?.isVerified() == true || !requireSas(c, peer, comparison))
                    // A saved comparison never upgrades the SDK verification status.
                    // Bind it to this snapshot even if another room refresh changes the set.
                    firstContact = eligible && it?.isVerified() != true
                    if (firstContact && acceptable) c.firstContacts.add(peer) else c.firstContacts.remove(peer)
                    Triple(paired && acceptable && !comparison.requiresCheck, changed, key?.let(::ContactKeyRevision))
                }
            }
        } else null
        return MessengerRoom(
            id = info.id,
            title = info.heroes.firstOrNull { it.userId == peer }?.displayName?.let { name ->
                name.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                    .trim().take(60).takeIf { it.isNotEmpty() }
            } ?: peer.substringBefore(':').removePrefix("@"),
            peerId = peer,
            membership = membership,
            encrypted = info.encryptionState == EncryptionState.ENCRYPTED,
            peerVerified = trust?.first == true,
            contactKeyChanged = trust?.second == true,
            contactKeyRevision = trust?.third,
            contactComparison = comparison,
            firstContact = firstContact,
            automaticContactCheck = trust?.first == true && c.comparisons?.automatic(peer) == true,
        )
    }

    private suspend fun verifiedMemberRevision(c: Connection, id: String): ContactKeyRevision? =
        c.client.encryption().use { encryption ->
            encryption.userIdentity(id, false)?.use {
                val key = it.masterKey()
                val comparison = contactComparison(c, encryption, id, key)
                val acceptable = automaticIdentityAccepted(it, verifiedOnly = requireSas(c, id, comparison))
                if (acceptable && !it.isVerified()) c.firstContacts.add(id) else c.firstContacts.remove(id)
                if (!key.isNullOrBlank() && acceptable && !comparison.requiresCheck)
                    ContactKeyRevision(key) else null
            }
        }

    private suspend fun groupSnapshot(
        c: Connection, room: Room, info: RoomInfo, membership: MessengerMembership,
    ): MessengerRoom? {
        val title = info.rawName?.let(::normalizedGroupName) ?: return null
        if (info.encryptionState != EncryptionState.ENCRYPTED || info.joinRule != JoinRule.Invite) return null
        val ownId = c.client.userId()
        if (title == SELF_ROOM_TITLE) {
            // Never recognise a namesake, a former direct chat or an invitation as personal notes.
            if (membership != MessengerMembership.Joined || info.historyVisibility != RoomHistoryVisibility.Joined) return null
            // Older rooms may not expose the creator list. Require the creation event and
            // one membership state key, even if everyone else has already left.
            val creators = try {
                val creator = room.stateEvents(StateEventType.RoomCreate).singleOrNull { it.stateKey.isEmpty() }?.sender
                val member = room.stateEvents(StateEventType.RoomMember).singleOrNull() ?: return null
                if (creator != ownId || member.stateKey != ownId || member.sender != ownId ||
                    JSONObject(member.contentJson).optString("membership") != "join") return null
                info.creators?.takeIf { it.isNotEmpty() } ?: listOf(ownId)
            } catch (_: ClientException) { return null } catch (_: JSONException) { return null }
            if (!personalRoomIsSafe(ownId, creators, info.activeMembersCount, info.joinedMembersCount,
                    info.invitedMembersCount, info.activeServiceMembersCount, room.activeHumanMemberIdsNoSync().toList())) return null
            return MessengerRoom(info.id, "Note to Self", null, membership, encrypted = true, peerVerified = true,
                selfNotes = true, canReadHistory = true)
        }
        // Old groups have a server-side member list. Never silently reuse them
        // for a new private conversation or add new members to their history.
        if (!legacyServerGroupFixture(c)) return null
        // Only withGroupTitle may replace this placeholder after checking the encrypted profile
        // or finding the creator's own local draft. Never propagate a raw room name to previews.
        val base = MessengerRoom(info.id, PRIVATE_GROUP_NAME, null, membership,
            encrypted = true, peerVerified = false, isGroup = true)
        if (membership == MessengerMembership.Invited) {
            // Invite state is stripped. Only the inviter is known until the full joined roster arrives.
            val inviter = info.inviter?.userId?.takeIf { isOtherLocalUser(c, it) } ?: return null
            return base.copy(members = listOf(
                MessengerGroupMember(inviter, MessengerMembership.Joined, verifiedMemberRevision(c, inviter) != null),
                MessengerGroupMember(ownId, MessengerMembership.Invited, true),
            ))
        }
        if (info.historyVisibility != RoomHistoryVisibility.Joined || info.activeServiceMembersCount != 0uL ||
            info.activeMembersCount > GROUP_MAX_MEMBERS.toULong()) return base

        return try {
            readJoinedGroup(c, room, info, base, ownId)
        } catch (_: ClientException) {
            // A partial roster is enough to leave the group, never enough to use its keys.
            base
        }
    }

    private suspend fun readJoinedGroup(
        c: Connection, room: Room, info: RoomInfo, base: MessengerRoom, ownId: String,
    ): MessengerRoom {
        // Fetch complete membership from the SDK, including outstanding invitations. The heroes and
        // lazy-loaded list in a sync response cannot establish who will receive the next room key.
        val roster = mutableListOf<MessengerGroupMember>()
        val labelKeys = mutableMapOf<String, GroupLabelKey>()
        room.members().use { iterator ->
            while (true) {
                val chunk = iterator.nextChunk(64u) ?: break
                if (chunk.isEmpty()) break
                for (member in chunk) {
                    val status = when (member.membership) {
                        MembershipState.Join -> MessengerMembership.Joined
                        MembershipState.Invite -> MessengerMembership.Invited
                        else -> continue
                    }
                    if (roster.size >= GROUP_MAX_MEMBERS || member.isServiceMember ||
                        (member.userId != ownId && !isOtherLocalUser(c, member.userId))) return base
                    if (status == MessengerMembership.Joined) groupLabelReference(member.displayName)?.let {
                        labelKeys[member.userId] = GroupLabelKey(base.id, member.userId, it)
                    }
                    val revision = if (member.userId == ownId) null else verifiedMemberRevision(c, member.userId)
                    roster += MessengerGroupMember(member.userId, status, member.userId == ownId || revision != null,
                        contactRevision = revision)
                }
            }
        }
        val joinedCount = roster.count { it.membership == MessengerMembership.Joined }
        val complete = roster.isCompleteGroupRoster(ownId, info.activeMembersCount, info.joinedMembersCount, info.invitedMembersCount)
        val trusted = complete && roster.all { it.verified }
        val allowLabels = trusted && roster.none { it.userId in c.safety.policy.blocked }
        if (allowLabels && state.value.selectedRoomId == base.id && state.value.connection == MessengerConnection.Synced) {
            val now = android.os.SystemClock.elapsedRealtime()
            labelKeys.values.firstOrNull { c.labels.begin(it, now) }?.let { loadGroupLabel(c, it) }
        }
        val revisions = if (trusted && joinedCount >= 1)
            joinedMembershipEvents(room,roster.filter { it.membership == MessengerMembership.Joined },
                roster.filter { it.membership == MessengerMembership.Invited }.map { it.userId }.toSet()) else emptyMap()
        c.pendingOwnLabel[base.id]?.let { edit ->
            val latest = revisions[ownId]
            if (android.os.SystemClock.elapsedRealtime() > edit.deadline) c.pendingOwnLabel.remove(base.id)
            else if (latest != null && latest != edit.before) {
                c.pendingOwnLabel.remove(base.id)
                val confirmed = room.stateEvents(StateEventType.RoomMember).singleOrNull {
                    it.stateKey == ownId && it.sender == ownId && it.eventId == latest
                }?.let { JSONObject(it.contentJson) }
                if (confirmed?.opt("membership") == "join" &&
                    confirmed.optString("displayname","") == edit.reference?.let(::groupLabelPointer).orEmpty())
                    receipts(c,base.id).ownLabelChanged(edit.before,latest)
            }
        }
        return base.copy(
            members = roster.sortedBy { it.userId }.map {
                it.copy(membershipEvent = revisions[it.userId],
                    label = if (allowLabels) labelKeys[it.userId]?.let(c.labels::known) else null)
            },
            peerVerified = trusted && joinedCount >= 2,
            canReadHistory = trusted,
            // Room-state flags are neither proof of an active seat nor a
            // permission to join. Never surface stale Matrix call records.
            hasConferenceCall = legacyConferenceFixture && trusted && info.hasRoomCall,
            canPublishConferenceMembership = legacyConferenceFixture && trusted &&
                info.powerLevels?.canOwnUserSendState(StateEventType.CallMember) == true,
            canPost = info.powerLevels?.canOwnUserSendMessage(MessageLikeEventType.RoomEncrypted) != false,
            canInvite = trusted && roster.size < GROUP_MAX_MEMBERS && info.powerLevels?.canOwnUserInvite() == true &&
                (info.creators?.contains(ownId) == true || (info.powerLevels?.userPowerLevels()?.get(ownId) ?: 0L) >= 50L),
        )
    }

    private fun loadGroupLabel(c: Connection, key: GroupLabelKey) {
        scope.launch {
            gate.withLock {
                try {
                    if (closed || connection !== c || !erasure.permitsSessionAccess() ||
                        state.value.recovery != MessengerRecovery.Ready || state.value.connection != MessengerConnection.Synced ||
                        state.value.selectedRoomId != key.room) return@withLock
                    withTimeoutOrNull(5_000) {
                        requireRoom(c, key.room).use { room ->
                            val snapshot = roomSnapshot(c, room) ?: return@use
                            if (!snapshot.isGroup || !snapshot.canReadHistory || !snapshot.encrypted ||
                                snapshot.membership != MessengerMembership.Joined) return@use
                            val events = room.stateEvents(StateEventType.RoomMember)
                            val joins = checkedGroupProfileJoins(snapshot.members, events) ?: return@use
                            val member = events.singleOrNull { it.stateKey == key.owner && it.sender == key.owner } ?: return@use
                            if (key.owner !in joins || groupLabelReference(JSONObject(member.contentJson)
                                    .optString("displayname")) != key.event) return@use
                            val content = room.fetchGroupNotice(key.event, key.owner,noticeReader(c,snapshot,key)) ?: return@use
                            key.read(content)?.let { c.labels.remember(key, it) }
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Keep the member ID visible when a label is unavailable. */ }
                finally { c.labels.finish() }
            }
        }
    }

    private suspend fun joinedMembershipEvents(room: Room, roster: List<MessengerGroupMember>, invited: Set<String> = emptySet()): Map<String, String> {
        // Membership events distinguish an uninterrupted join from a leave followed by rejoining.
        // Incomplete or changing state disables calls while leaving verified text history usable.
        val revisions = mutableMapOf<String, String>()
        try {
            for (event in room.stateEvents(StateEventType.RoomMember)) {
                when (JSONObject(event.contentJson).optString("membership")) {
                    "invite" -> if (event.stateKey !in invited) return emptyMap()
                    "knock" -> return emptyMap()
                    "join" -> {
                        val id = event.eventId ?: return emptyMap()
                        if (event.sender != event.stateKey || !id.startsWith('$') || id.length !in 2..255 ||
                            revisions.put(event.stateKey, id) != null) return emptyMap()
                    }
                }
            }
        } catch (_: ClientException) {
            return emptyMap()
        } catch (_: JSONException) {
            return emptyMap()
        }
        return revisions.takeIf { it.keys == roster.map { member -> member.userId }.toSet() && it.values.toSet().size == roster.size } ?: emptyMap()
    }

    private fun MessengerRoom.acceptsSender(id: String): Boolean = if (isGroup) {
        members.any { it.userId == id && it.verified && it.membership == MessengerMembership.Joined }
    } else peerId == id

    private suspend fun preparePeerIdentity(c: Connection, peerId: String) {
        // The first key query caches the device records needed to receive verification requests.
        val identityReady = try {
            withTimeoutOrNull(E2EE_SETUP_TIMEOUT_MS) {
                c.client.encryption().use { encryption ->
                    encryption.userIdentity(peerId, true)?.use { true } ?: false
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        when (identityReady) {
            true -> Unit
            false -> fail("This contact's encryption identity is unavailable. Ask them to finish signing in, then try again.")
            null -> fail("Could not load this contact's encryption keys. Check your connection and try again.")
        }
    }

    private suspend fun checkCanSend(c: Connection, selected: OpenTimeline, requireJoinedPeer: Boolean = false) {
        checkCanSendTo(c, selected.room, requireJoinedPeer)
    }

    private suspend fun checkCanSendTo(c: Connection, selected: MessengerRoom, requireJoinedPeer: Boolean) {
        requireRoom(c, selected.id).use {
            val info = roomSnapshot(c, it)
            if (info?.membership != MessengerMembership.Joined || !info.encrypted ||
                !info.canPost || !info.peerVerified || !sameRoomRoster(selected, info) ||
                (!info.isGroup && !info.selfNotes && (!selected.sameVerifiedContact(info) || (requireJoinedPeer && !hasJoinedPair(it)))) ||
                it.latestEncryptionState() != EncryptionState.ENCRYPTED
            ) fail("The conversation changed. Verify its members before sending.")
        }
    }

    private val chatPrivacy by lazy { if (primarySession) (appContext as MessengerApplication).alertPreferences
        else MessengerAlertPreferences(appContext, sessionNamespace) }
    private class ActiveTyping(val visit: ChatVisit, val room: MessengerRoom)
    private var typingVisit: ActiveTyping? = null

    internal suspend fun textTimer(account: String, room: String) = personalTextTimers(account, room)?.effective

    internal suspend fun personalTextTimers(account: String, room: String? = null) = withContext(Dispatchers.IO) {
        if (closed || !erasure.permitsSessionAccess() || primarySession && state.value.userId != account) null
        else chatPrivacy.textTimers(account, room)
    }

    internal suspend fun setDefaultTextTimer(account: String, choice: ChatTimerChoice) = withContext(Dispatchers.IO) {
        gate.withLock {
            val current = state.value
            current.userId == account && current.recovery == MessengerRecovery.Ready && current.selectedRoomId == null &&
                !closed && erasure.permitsSessionAccess() && chatPrivacy.setDefaultTextTimer(account, choice)
        }
    }

    internal suspend fun setTextTimer(account: String, room: String, choice: ChatTimerChoice?) = withContext(Dispatchers.IO) {
        gate.withLock {
            val current = state.value
            current.userId == account && current.selectedRoomId == room && !closed && erasure.permitsSessionAccess() &&
                chatPrivacy.setTextTimer(account, room, choice)
        }
    }

    private fun checkedDuration(review: TextTimerReview, current: ChatTimerChoice, shared: ChatExpiry?): ChatExpiry? {
        val confirmed = review.checked(current, shared) ?: fail("Your text timer changed. Reopen the conversation to check it.")
        return confirmed.duration
    }

    private suspend fun outgoingTextTimer(c: Connection, room: MessengerRoom, review: TextTimerReview? = null): ChatExpiry? {
        val current = chatPrivacy.textTimer(c.client.userId(), room.id) ?: fail("Check the disappearing message timer.")
        val shared = sharedTextTimer(c, room)?.duration
        return if (review == null) earlierTextTimer(current.duration, shared) else checkedDuration(review, current, shared)
    }

    private fun Connection.timerPendingSince(id: String): Long? = synchronized(timerRefreshes) {
        val applied = safety.policy.sharedTimers[id]?.sentAt ?: 0L
        timerRefreshes.entries.asSequence().filter { it.key.first == id && it.value.sentAt > applied }
            .minOfOrNull { it.value.sentAt }
    }

    private fun Connection.timerPending(id: String): Boolean = timerPendingSince(id) != null

    private fun Connection.timerReady(id: String) = id in checkedTimers && id !in unavailableTimers

    internal fun timerRefreshPending(id: String): Boolean =
        connection?.let { !it.timerReady(id) || it.timerPending(id) } != false

    // On a cold sync or reconnect the SDK may already have consumed all timer
    // notices. Check joined, trusted rooms independently of opening or searching
    // them. One outstanding state request, outside the account gate. A foreground
    // check, a newer sync or a changed audience supersedes the result.
    private fun scheduleTimerCheck(c: Connection, rooms: List<MessengerRoom>) {
        val eligible = rooms.filter { !it.selfNotes && isNotificationRoom(it) }
        val ids = eligible.mapTo(hashSetOf()) { it.id }
        c.checkedTimers.retainAll(ids)
        c.timerRetryAt.keys.retainAll(ids)
        c.timerReplay.keys.retainAll(ids)
        if (c.timerCheck?.isActive == true || closed || !erasure.permitsSessionAccess() ||
            state.value.connection != MessengerConnection.Synced || state.value.recovery != MessengerRecovery.Ready) return
        val now = android.os.SystemClock.elapsedRealtime()
        val target = eligible.asSequence().filter { !c.timerReady(it.id) && !c.timerPending(it.id) &&
            (c.timerRetryAt[it.id] ?: 0L) <= now }.minByOrNull {
            when {
                it.id == state.value.selectedRoomId -> 0
                it.id in c.safety.policy.sharedTimers -> 1
                else -> 2
            }
        } ?: return
        val id = target.id
        val epoch = c.timerEpoch
        val http = MessengerSafetyHttp(auth, c.client.session())
        c.timerCheck = scope.launch {
            if (closed || connection !== c || !erasure.permitsSessionAccess()) return@launch
            val stateEvent = runCatching { http.sharedTimerEvent(id) }
            gate.withLock {
                if (closed || connection !== c || c.timerEpoch !== epoch || !erasure.permitsSessionAccess() ||
                    c.timerReady(id) || c.timerPending(id) || state.value.connection != MessengerConnection.Synced ||
                    state.value.recovery != MessengerRecovery.Ready) return@withLock
                val latest = state.value.rooms.firstOrNull { it.id == id } ?: return@withLock
                if (!isNotificationRoom(latest) || !sameRoomRoster(target, latest) ||
                    target.contactKeyRevision != latest.contactKeyRevision) return@withLock
                try {
                    sharedTextTimer(c, latest, stateEvent)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* The next eligible check uses the retry delay below. */ }
            }
        }
    }

    // Hold previews synchronously. A notice only triggers verification, never
    // a policy change by itself. A different sender cannot displace the creator.
    private fun refreshTimerAfterNotice(c: Connection, id: String, sender: String, hint: SharedTextTimer) {
        if (connection !== c || hint.sentAt <= (c.safety.policy.sharedTimers[id]?.sentAt ?: 0L)) return
        val key = id to sender
        synchronized(c.timerRefreshes) {
            if ((c.timerRefreshes[key]?.sentAt ?: 0L) >= hint.sentAt) return
            c.timerRefreshes[key] = hint
        }
        if (primarySession) synchronized(chatPrivacy) {
            state.value.userId?.let { MessengerQuickReply.invalidateFor(it, id) }
            if (MessengerBackgroundSyncService.previewRoom == id) runCatching { cancelSafetyPreview() }
        }
        scope.launch {
            try {
                withTimeoutOrNull(15_000L) {
                    gate.withLock { publishTimerStatus(c, id, redraw = true) }
                    for (pause in listOf(600L, 2_400L)) {
                        delay(pause)
                        gate.withLock {
                            if (synchronized(c.timerRefreshes) { c.timerRefreshes[key] !== hint }) return@withTimeoutOrNull
                            if (closed || connection !== c || !erasure.permitsSessionAccess() ||
                                state.value.recovery != MessengerRecovery.Ready || state.value.connection != MessengerConnection.Synced ||
                                hint.sentAt <= (c.safety.policy.sharedTimers[id]?.sentAt ?: 0L)) return@withTimeoutOrNull
                            val target = c.client.getRoom(id)?.use { room ->
                                val info = roomSnapshot(c, room) ?: return@use null
                                if (!isNotificationRoom(info) || info.selfNotes ||
                                    (sender != c.client.userId() && !info.acceptsSender(sender))) return@use null
                                val creator = room.stateEvents(StateEventType.RoomCreate).singleOrNull { it.stateKey.isEmpty() }?.sender
                                info.takeIf { creator == sender }
                            } ?: return@withTimeoutOrNull
                            val checked = sharedTextTimer(c, target, verifyingNotice = true)
                            if ((checked?.sentAt ?: 0L) >= hint.sentAt) return@withTimeoutOrNull
                            if (pause == 2_400L) {
                                // Retry a slow second write even when nobody opens the room.
                                c.checkedTimers.remove(id)
                                c.timerRetryAt[id] = android.os.SystemClock.elapsedRealtime() + 5_000L
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Opening a room and sending still recheck the shared setting. */ }
        }.invokeOnCompletion {
            val removed = synchronized(c.timerRefreshes) {
                if (c.timerRefreshes[key] === hint) c.timerRefreshes.remove(key) else null
            }
            if (removed != null) scope.launch {
                gate.withLock { publishTimerStatus(c, id, redraw = true) }
            }
        }
    }

    // Keep the timer with this account's encrypted safety policy. Never trust a
    // duration, a disable flag or a message body supplied in plaintext room state.
    private suspend fun sharedTextTimer(c: Connection, target: MessengerRoom,
        prefetched: Result<JSONObject?>? = null, verifyingNotice: Boolean = false): SharedTextTimer? {
        if (target.selfNotes) return null
        if (!target.encrypted || !target.peerVerified || target.membership != MessengerMembership.Joined)
            fail("Verify the conversation before checking its shared timer.")
        val id = target.id
        val policy = c.safety.policy
        val previous = policy.sharedTimers[id]
        if (state.value.connection != MessengerConnection.Synced) {
            if (!c.timerReady(id) || c.timerPending(id) || previous != null)
                fail("Reconnect to check the shared timer before sending.")
            return null // Only queue offline for a chat last checked with no shared setting.
        }
        val ready = c.timerReady(id)
        var more = false
        val confirmed = try {
            val http = MessengerSafetyHttp(auth, c.client.session())
            val stateEvent = if (prefetched == null) http.sharedTimerEvent(id) else prefetched.getOrThrow()
            val verified = if (stateEvent == null) {
                checkedTimerUpdate(previous, null)
                policy
            } else requireRoom(c, id).use { room ->
                val creator = room.stateEvents(StateEventType.RoomCreate).single { it.stateKey.isEmpty() }.sender
                val replay = c.timerReplay.getOrPut(id) { SharedTimerReplay() }
                val update = withTimeoutOrNull(12_000L) {
                    replay.read(policy, id, creator, stateEvent, { key ->
                        ensureActive()
                        check(!closed && connection === c && erasure.permitsSessionAccess())
                        http.previousTimerEvent(id, key)
                    }, { reference ->
                        try { room.fetchSharedTimer(id, reference, creator,noticeReader(c,target)) }
                        catch (_: ClientException) { null }
                    }, group = target.isGroup, retryMissing = (c.timerRetryAt[id] ?: 0L) <= android.os.SystemClock.elapsedRealtime())
                }
                if (update == null) more = true
                requireNotNull(update)
            }
            check(connection === c && !closed && erasure.permitsSessionAccess() && c.safety.policy === policy)
            val next = verified.sharedTimers[id]
            if (verified != policy) {
                saveTimelinePolicy(c, verified, opened?.takeIf { it.room.id == id })
                mutableInboxChanges.tryEmit(id)
            }
            c.timerReplay.remove(id)
            if (verified.sharedTimerHeads[id]?.missing == null) c.timerRetryAt.remove(id)
            else if ((c.timerRetryAt[id] ?: 0L) <= android.os.SystemClock.elapsedRealtime())
                c.timerRetryAt[id] = android.os.SystemClock.elapsedRealtime() + 300_000L
            c.checkedTimers.add(id)
            c.unavailableTimers.remove(id)
            next
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            c.unavailableTimers.add(id)
            c.timerRetryAt[id] = android.os.SystemClock.elapsedRealtime() + if (more) 1_500L else 30_000L
            fail("Couldn’t verify the shared timer. Reconnect and check the conversation.")
        } finally {
            publishTimerStatus(c, id, redraw = ready != c.timerReady(id))
        }
        // State can still point to the prior cap while an encrypted notice
        // is being committed. Do not send a permanent row in that window.
        if (!verifyingNotice && c.timerPending(id)) fail("The shared timer is changing. Try again in a moment.")
        return confirmed
    }

    private fun publishTimerStatus(c: Connection, id: String, redraw: Boolean) {
        if (closed || connection !== c || !erasure.permitsSessionAccess()) return
        mutableState.update { screen -> screen.copy(rooms = screen.rooms.map {
            if (it.id == id) withTimerStatus(c, it) else it
        }) }
        if (!redraw) return
        opened?.takeIf { it.room.id == id }?.let { slot ->
            if (!slot.room.selfNotes && c.timerReady(id) && !c.timerPending(id) && !legacyServerGroupFixture(c)) {
                c.automatic[id]?.let { ch ->
                    val checked = ch.checked
                    if (checked != null && checked.contactKeyRevision == slot.room.contactKeyRevision &&
                        sameRoomRoster(checked,slot.room) && ch.ready(checked.automaticPeers(ch.owner)))
                        saveSealedHistory(c,withTimerStatus(c,checked),ch)
                }
            }
            synchronized(slot) {
                if (!slot.closed) {
                    val rows = visibleMessages(slot)
                    mutableState.update { if (it.selectedRoomId == id) it.copy(messages = rows) else it }
                }
            }
        }
        mutableInboxChanges.tryEmit(id)
    }

    private fun withTimerStatus(c: Connection, room: MessengerRoom): MessengerRoom {
        if (!isNotificationRoom(room) || room.selfNotes)
            return room.copy(sharedTextMillis = 0L, canSetSharedTimer = false, sharedTimerUnavailable = false,
                earlierTimersUnavailable = false)
        return room.copy(sharedTextMillis = c.safety.policy.sharedTimers[room.id]?.duration?.millis ?: 0L,
            canSetSharedTimer = room.id in c.timerCreators && room.canPost,
            sharedTimerUnavailable = !c.timerReady(room.id) || c.timerPending(room.id),
            earlierTimersUnavailable = c.safety.policy.sharedTimerHeads[room.id]?.missing != null)
    }

    internal suspend fun refreshSharedTimer(account: String, id: String) = withContext(Dispatchers.IO) {
        gate.withLock {
            val c = connection ?: return@withLock
            val slot = opened?.takeIf { it.room.id == id && it.ownUserId == account } ?: return@withLock
            if (closed || !erasure.permitsSessionAccess() || state.value.connection != MessengerConnection.Synced ||
                !slot.room.peerVerified || slot.room.selfNotes || !slot.room.encrypted) return@withLock
            try {
                val creator = requireRoom(c, id).use { room ->
                    room.stateEvents(StateEventType.RoomCreate).singleOrNull { it.stateKey.isEmpty() }?.sender
                }
                if (creator == account) c.timerCreators.add(id) else c.timerCreators.remove(id)
                sharedTextTimer(c, slot.room)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* A send always rechecks, including after a failed UI refresh. */ }
            Unit
        }
    }

    internal suspend fun setSharedTimer(account: String, id: String, choice: ChatTimerChoice): Boolean =
        operation(false, "Could not confirm the shared text timer. Reconnect and check the conversation.") {
            val c = safetySession(account)
            val slot = opened?.takeIf { it.room.id == id && it.ownUserId == account && !it.room.selfNotes }
                ?: return@operation false
            requireMediaSend(c, slot)
            if (slot.room.isGroup && slot.room.members.any { !it.verified || it.membership != MessengerMembership.Joined })
                fail("Wait for all members to join and verify them first.")
            val config = RequestConfigOverride(retryLimit = 0uL, timeout = null)
            val reference = requireRoom(c, id).use { room ->
                if (room.stateEvents(StateEventType.RoomCreate).single { it.stateKey.isEmpty() }.sender != account)
                    fail("Only the conversation creator can change the shared timer.")
                // Preserve a verified predecessor even if the homeserver omits
                // optional unsigned state metadata on another device.
                sharedTextTimer(c, slot.room)
                val preceding = c.safety.policy.sharedTimerHeads[id]?.id
                requireMediaSend(c, slot)
                val ref = room.sendProtected(c,sharedTimerNotice(id, choice.duration).toString(), config)
                check(validPollEventId(ref))
                requireMediaSend(c, slot)
                c.unavailableTimers.add(id)
                room.sendStateEventRaw(SHARED_TIMER_STATE, "", sharedTimerState(ref, preceding).toString(), config)
                ref
            }
            val result = sharedTextTimer(c, slot.room)
            result?.reference == reference && result.duration == choice.duration
        }

    internal suspend fun setIncomingTimer(account: String, roomId: String, choice: ChatTimerChoice): Boolean =
        saveIncomingTimer(account, roomId, choice, null)

    internal suspend fun setIncomingMediaTimer(account: String, roomId: String, choice: ChatTimerChoice): Boolean =
        saveIncomingTimer(account, roomId, choice, null, media = true)

    internal suspend fun setOpeningTimer(account: String, roomId: String, expected: ChatExpiry,
        afterOpen: ChatTimerChoice): Boolean = saveIncomingTimer(account, roomId, ChatTimerChoice(expected), afterOpen)

    internal suspend fun setReadingTimer(account: String, roomId: String, expectedLimit: ChatExpiry?,
        afterRead: ChatTimerChoice): Boolean = saveIncomingTimer(account, roomId, ChatTimerChoice(expectedLimit), null, afterRead)

    private suspend fun saveIncomingTimer(account: String, roomId: String, choice: ChatTimerChoice,
        afterOpen: ChatTimerChoice?, afterRead: ChatTimerChoice? = null, media: Boolean = false): Boolean =
        operation(false, "Could not save the incoming timer. Check your phone clock and conversation.") {
            val c = safetySession(account)
            val slot = opened?.takeIf { it.room.id == roomId } ?: return@operation false
            val room = state.value.selectedRoom ?: return@operation false
            val policy = c.safety.policy
            if (room.id != roomId || !slot.matches(room) || !room.allowsIncomingTimers(account) ||
                policy.visibleRoom(room) != room) return@operation false
            // Group rules are local and opt-in. Never enable the direct-only single-view
            // text reader or carry a choice across a stale, blocked or unverified roster.
            if (room.isGroup && (afterOpen != null || !c.blocksReady || !c.recoveryConfirmed ||
                    state.value.connection != MessengerConnection.Synced || state.value.verification != null ||
                    !currentTimerGroup(c, slot))) return@operation false
            val sameLimit = choice.duration == if (media) policy.incomingTimers.activeMedia(roomId)
                else policy.incomingTimers.active(roomId)
            if (afterOpen == null && afterRead == null && sameLimit) return@operation true
            // Changing a fixed limit must never silently turn off an automatic read countdown.
            // Switching between a single view and normal reading requires disabling the old mode.
            val currentRead = policy.incomingTimers.afterReading(roomId)
            if (afterOpen != null && currentRead != null ||
                afterRead != null && policy.incomingTimers.afterOpening(roomId) != null) return@operation false
            if (afterOpen != null || afterRead != null) {
                if (!sameLimit || !c.blocksReady || state.value.verification != null) return@operation false
                if (!room.isGroup) {
                    val peer = room.peerId ?: return@operation false
                    if (!room.allowsPrivateOpening(account, peer, slot.room.contactKeyRevision) ||
                        !openingPair(c, roomId, account, peer)) return@operation false
                }
            }
            synchronized(slot) {
                val live = state.value
                if (slot.closed || opened !== slot || connection !== c || live.userId != account ||
                    live.selectedRoom != room || c.safety.policy !== policy || !erasure.permitsSessionAccess()) return@operation false
                if (room.isGroup && (!c.blocksReady || !c.recoveryConfirmed || live.verification != null ||
                    live.connection != MessengerConnection.Synced)) return@operation false
                // Never move an already displayed message into the new interval if its
                // server timestamp is ahead. Exclude SDK updates until the rule is durable.
                val newest = slot.newestVisibleIncoming()
                val now = System.currentTimeMillis()
                val timers = if (media) policy.incomingTimers.changeMedia(roomId, choice.duration, now, newest)
                    else policy.incomingTimers.change(roomId, choice.duration, now, newest,
                        afterOpen?.duration, if (afterRead != null) afterRead.duration else currentRead)
                if (timers != policy.incomingTimers) {
                    c.safety.save(policy.copy(incomingTimers = timers))
                    c.sealedHistory[slot.room.id]?.prune(c.safety.policy)
                    val rendered = visibleMessages(slot)
                    mutableState.update { if (it.selectedRoomId == roomId) it.copy(messages = rendered) else it }
                }
            }
            true
        }

    // Reuse the SDK's complete, verification- and block-filtered group snapshot.
    // Unlike a posting check, this allows verified readers in admin-only groups.
    private suspend fun currentTimerGroup(c: Connection, slot: OpenTimeline): Boolean =
        requireRoom(c, slot.room.id).use { group ->
            val fresh = roomSnapshot(c, group) ?: return@use false
            fresh.isGroup && fresh.allowsIncomingTimers(slot.ownUserId) && slot.matches(fresh)
        }

    // Read only the SDK's synced membership. Avoid a network member lookup when opening.
    private suspend fun openingPair(c: Connection, id: String, account: String, peer: String): Boolean =
        requireRoom(c, id).use { room ->
            val info = room.roomInfo()
            try {
                info.id == id && info.membership == Membership.JOINED && !info.isSpace && info.isPublic != true &&
                    info.joinedMembersCount == 2uL && info.invitedMembersCount == 0uL &&
                    info.activeServiceMembersCount == 0uL && info.encryptionState == EncryptionState.ENCRYPTED &&
                    room.activeHumanMemberIdsNoSync().toSet() == setOf(account, peer)
            } finally { info.destroy() }
        }

    private fun openingScreenActive(): Boolean =
        appContext.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false &&
            appContext.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true

    // Local only. The timeline is already authenticated by readMessage. Opening a text
    // must never require a room request, peer acknowledgement or new read receipt.
    internal suspend fun openIncomingText(account: String, expectedRoom: MessengerRoom, expected: MessengerMessage,
        visible: () -> Boolean): OpenedLocalText? = operation(null, "Couldn’t open the text safely. Check the chat and phone storage.") {
        val c = safetySession(account)
        val slot = opened ?: return@operation null
        val id = expectedRoom.id
        fun eligible(): Boolean {
            val screen = state.value
            val room = screen.selectedRoom ?: return false
            return visible() && !closed && connection === c && c.blocksReady && c.recoveryConfirmed &&
                !slot.closed && opened === slot && slot.ownUserId == account && screen.userId == account &&
                room.id == id && slot.matches(room) && screen.connection == MessengerConnection.Synced &&
                screen.recovery == MessengerRecovery.Ready && screen.verification == null &&
                room.allowsPrivateOpening(account, expected.sender, expectedRoom.contactKeyRevision) &&
                slot.room.contactKeyRevision == room.contactKeyRevision && c.safety.policy.visibleRoom(room) != null &&
                erasure.permitsSessionAccess() && openingScreenActive()
        }
        if (!eligible() || expected.openWindowMillis == 0L || expected.text.isNotEmpty() ||
            !openingPair(c, id, account, expected.sender)) return@operation null
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val active = synchronized(slot) {
            val policy = c.safety.policy
            if (!eligible() || slot.activeOpening?.closed?.value == false ||
                state.value.messages.singleOrNull { it.id == expected.id } != expected ||
                !policy.allows(id, expected.sender, expected.id, expected.timestampMillis)) return@operation null
            val index = slot.items.indices.singleOrNull { slot.items[it]?.message?.id == expected.id } ?: return@operation null
            val source = slot.items[index]?.takeIf { it.fromServer && it.visible && it.file == null && it.ticket == null }
                ?: return@operation null
            val actual = policy.messageDeadline(slot.room, source.message)
            if (actual.withoutPrivateBody() != expected.withoutPrivateBody()) return@operation null
            val viewer = OpenedLocalText.consume(account, expectedRoom, actual, System.currentTimeMillis(),
                android.os.SystemClock.elapsedRealtime()) {
                // The encrypted marker is durable before returning any plaintext. No new event or
                // activity receipt is sent. Older releases also understand this hide marker.
                saveTimelinePolicy(c, policy.hide(id, actual.id), slot)
            } ?: return@operation null
            if (!eligible() || !viewer.permitted(state.value) || slot.items[index] != null) {
                viewer.close()
                return@operation null
            }
            // A body-free marker lets later SDK edits, removals and resets close an active viewer.
            val marker = TimelineEntry(expected.withoutPrivateBody())
            slot.items[index] = marker
            slot.openingMarker = marker
            slot.activeOpening = viewer
            viewer
        }
        mutableInboxChanges.tryEmit(id)
        scope.launch {
            try {
                while (!active.closed.value) {
                    val left = active.remaining(System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
                    if (left == 0L || !visible() || !active.permitted(state.value) || !openingScreenActive()) break
                    delay(minOf(250L, left))
                }
            } finally {
                active.close()
                synchronized(slot) { if (slot.activeOpening === active) slot.closeOpening() }
            }
        }
        active
    }

    internal suspend fun chatSharing(account: String, id: String) = withContext(Dispatchers.IO) {
        val audience = state.value.rooms.firstOrNull { it.id == id }?.groupDeliveryAudience(account)
        chatPrivacy.chatSharing(account, id, audience)
    }

    internal suspend fun setChatSharing(account: String, id: String, value: ChatSharing,
        audience: GroupDeliveryAudience? = null) = withContext(Dispatchers.IO) {
        gate.withLock {
            val s = state.value
            if (value.sharesGroupDelivery && (audience == null || audience != s.selectedRoom?.groupDeliveryAudience(account) ||
                !s.canSend)) return@withLock false
            if ((value.delivery || value.attachmentDelivery) && s.selectedRoom?.peerId == null) return@withLock false
            if (s.userId != account || s.selectedRoomId != id || closed || !erasure.permitsSessionAccess())
                return@withLock false
            // Turning delivery off must not require a live timeline or a working clock.
            if (!value.delivery && !value.attachmentDelivery && !value.sharesGroupDelivery)
                return@withLock chatPrivacy.setChatSharing(account, id, value, audience)
            val slot = opened ?: return@withLock false
            synchronized(slot) {
                val live = state.value
                val room = live.selectedRoom ?: return@withLock false
                if (slot.closed || opened !== slot || slot.ownUserId != account || slot.historyScan ||
                    live.userId != account || room.id != id || room != s.selectedRoom || !slot.matches(room) ||
                    closed || !erasure.permitsSessionAccess() || value.sharesGroupDelivery && !live.canSend)
                    return@withLock false
                chatPrivacy.setChatSharing(account, id, value, audience, newestSeen = slot.newestVisibleIncoming())
            }
        }
    }

    private fun currentVisit(visit: ChatVisit, ending: Boolean = false, reading: Boolean = false): OpenTimeline? {
        val s = state.value
        val room = s.selectedRoom ?: return null
        if (reading && !s.canStartIncomingReading() || !reading && !s.canSend) return null
        return opened?.takeIf { (ending || visit.visible) && !closed && s.connection == MessengerConnection.Synced &&
            s.userId == visit.account && room.id == visit.roomId && it.ownUserId == visit.account && it.matches(room) &&
            erasure.permitsSessionAccess() }
    }

    // Local first reads are independent of public read receipts. Only authenticated, still-visible
    // timeline rows qualify. Commit the whole batch before publishing any of their bodies.
    internal suspend fun startVisibleTextTimers(visit: ChatVisit, expected: List<MessengerMessage>): Unit =
        withContext(Dispatchers.IO) {
            gate.withLock {
                val slot = currentVisit(visit, reading = true) ?: return@withLock
                val c = connection ?: return@withLock
                val id = visit.roomId
                val peer = slot.room.peerId
                fun eligible(): Boolean {
                    val screen = state.value
                    val room = screen.selectedRoom ?: return false
                    return currentVisit(visit, reading = true) === slot && connection === c && !slot.closed && !slot.historyScan &&
                        c.blocksReady && c.recoveryConfirmed && !screen.busy && screen.verification == null &&
                        (room.isGroup || peer != null && room.allowsPrivateOpening(visit.account, peer, slot.room.contactKeyRevision)) &&
                        c.safety.policy.visibleRoom(room) == room && openingScreenActive()
                }
                if (expected.isEmpty() || !eligible()) return@withLock
                if (slot.room.isGroup) {
                    if (!currentTimerGroup(c, slot)) return@withLock
                } else if (peer == null || !openingPair(c, id, visit.account, peer)) return@withLock
                val request = kotlinx.coroutines.currentCoroutineContext()
                request.ensureActive()
                synchronized(slot) {
                    if (!eligible() || slot.activeOpening?.closed?.value == false) return@withLock
                    val policy = c.safety.policy
                    val shown = state.value.messages
                    val now = System.currentTimeMillis()
                    val rows = expected.mapNotNull { marker ->
                        if (!marker.waitingForRead || marker.text.isNotEmpty() ||
                            !slot.room.timerIncoming(visit.account, marker.sender) || !slot.room.acceptsSender(marker.sender) ||
                            shown.singleOrNull { it.id == marker.id } != marker ||
                            !policy.allows(id, marker.sender, marker.id, marker.timestampMillis)) return@mapNotNull null
                        val entry = slot.items.singleOrNull { it?.message?.id == marker.id } ?: return@mapNotNull null
                        if (!entry.fromServer || !entry.visible || entry.file != null || entry.ticket != null) return@mapNotNull null
                        val actual = policy.messageDeadline(slot.room, entry.message, now)
                        actual.takeIf { it.withoutPrivateBody() == marker.withoutPrivateBody() }
                    }
                    val timers = policy.incomingTimers.startReading(slot.room, rows, now)
                    if (timers === policy.incomingTimers || !eligible()) return@withLock
                    request.ensureActive()
                    c.safety.save(policy.copy(incomingTimers = timers))
                    c.sealedHistory[slot.room.id]?.prune(c.safety.policy)
                    val refreshed = visibleMessages(slot)
                    mutableState.update { if (it.selectedRoomId == id && it.userId == visit.account && opened === slot)
                        it.copy(messages = refreshed) else it }
                    mutableInboxChanges.tryEmit(id)
                }
            }
        }

    internal suspend fun updateChatActivity(visit: ChatVisit, visible: String?, typing: Boolean,
        sharing: ChatSharing): ChatActivityStatus = withContext(Dispatchers.IO) {
        gate.withLock {
            if (maximumRestricted(visit.account)) return@withLock ChatActivityStatus()
            val slot = currentVisit(visit) ?: return@withLock ChatActivityStatus()
            val c = connection ?: return@withLock ChatActivityStatus()
            val peers = slot.room.activityPeers(visit.account)
            if (peers.isEmpty()) return@withLock ChatActivityStatus()
            val enabled = chatPrivacy.chatSharing(visit.account, visit.roomId)
            val shareTyping = enabled.typing && sharing.typing
            val shareRead = enabled.read && sharing.read
            val messages = state.value.messages
            val latestRead = visible?.takeIf { shareRead && visit.canAdvance(messages, it) }
            requireRoom(c, visit.roomId).use { room ->
                // Renewals and stop notices are also visible to the current room membership.
                if (shareTyping && typing && visit.visible) {
                    if (visit.typingDue(android.os.SystemClock.elapsedRealtime())) {
                        checkCanSend(c, slot, requireJoinedPeer = true)
                        if (currentVisit(visit) === slot && chatPrivacy.chatSharing(visit.account, visit.roomId).typing) {
                            typingVisit = ActiveTyping(visit, slot.room)
                            room.typingNotice(true)
                            visit.typingSent(android.os.SystemClock.elapsedRealtime())
                        }
                    }
                } else if (typingVisit?.visit === visit) {
                    val originalRoom = typingVisit?.room
                    typingVisit = null
                    visit.typingStopped()
                    if (originalRoom === slot.room) {
                        checkCanSend(c, slot, requireJoinedPeer = true)
                        room.typingNotice(false)
                    }
                }
                if (latestRead != null && visit.visible) {
                    // Also honour the local sync store across visits and devices.
                    val recorded = setOfNotNull(
                        room.loadUserReceipt(ReceiptType.READ, ReceiptThread.Unthreaded, visit.account)?.eventId,
                        room.loadUserReceipt(ReceiptType.READ, ReceiptThread.Main, visit.account)?.eventId)
                    if (visit.canAdvance(state.value.messages, latestRead, recorded)) {
                        checkCanSend(c, slot, requireJoinedPeer = true)
                        // A membership lookup may have suspended while this message expired or was redacted.
                        val current = state.value.messages
                        val target = current.singleOrNull { it.id == latestRead }
                        if (currentVisit(visit) === slot && chatPrivacy.chatSharing(visit.account, visit.roomId).read &&
                            target != null && visit.canAdvance(current, latestRead, recorded) &&
                            (target.expiresAt ?: Long.MAX_VALUE) > System.currentTimeMillis() &&
                            c.safety.policy.allows(visit.roomId, target.sender, target.id, target.timestampMillis)) {
                            slot.timeline.sendReadReceipt(ReceiptType.READ, latestRead)
                            visit.readSent(target)
                        }
                    }
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (shareRead && (now >= visit.refreshReceiptsAt || visit.receiptPositions.keys != peers)) {
                    // The SDK serves these positions from the local sync store.
                    visit.receiptPositions = peers.associateWith { peer ->
                        setOfNotNull(room.loadUserReceipt(ReceiptType.READ, ReceiptThread.Unthreaded, peer)?.eventId,
                            room.loadUserReceipt(ReceiptType.READ, ReceiptThread.Main, peer)?.eventId)
                    }
                    visit.refreshReceiptsAt = now + 4_000
                }
                val typingCount = if (shareTyping && now < slot.typingUntil) slot.typingUsers.count { it in peers } else 0
                if (shareRead && visit.visible) chatReadStatus(typingCount, messages, visit.receiptPositions, peers)
                else ChatActivityStatus(typingCount)
            }
        }
    }

    internal suspend fun endChatVisit(visit: ChatVisit) = withContext(Dispatchers.IO) {
        gate.withLock {
            val previous = typingVisit?.takeIf { it.visit === visit } ?: return@withLock
            typingVisit = null
            visit.typingStopped()
            val c = connection ?: return@withLock
            if (maximumRestricted(visit.account)) return@withLock
            // Let the server expire the notice if this conversation was closed, blocked or reopened.
            val slot = currentVisit(visit, ending = true)?.takeIf { it.room === previous.room } ?: return@withLock
            checkCanSend(c, slot, requireJoinedPeer = true)
            requireRoom(c, visit.roomId).use { it.typingNotice(false) }
        }
    }

    private fun historyPlanStore(owner: String): HistoryPlanStore {
        val c = requireConnection()
        check(primarySession && !closed && c.recoveryConfirmed && c.client.userId() == owner && erasure.permitsSessionAccess())
        return HistoryPlanStore(appContext, c.storeId)
    }

    internal suspend fun historySchedule(owner: String): HistoryScheduleStatus = withContext(Dispatchers.IO) {
        val store = gate.withLock { historyPlanStore(owner) }
        AutomaticHistory.status(appContext, store, owner)
    }

    internal suspend fun setHistorySchedule(owner: String, tree: android.net.Uri, key: String, confirmation: String,
        archiveCode: String? = null, selectedStore: String? = null) =
        withContext(Dispatchers.IO) {
            val store = gate.withLock { historyPlanStore(owner) }
            if (selectedStore != null) check(selectedStore == store.storeId)
            val archive = archiveCode?.let { input ->
                check(selectedStore == store.storeId)
                val sourceCode = normalizeHistoryCode(input)
                val operation = kotlinx.coroutines.currentCoroutineContext()
                fun active() {
                    operation.ensureActive()
                    check(historyStoreId(owner) == store.storeId && erasure.permitsSessionAccess())
                }
                historyArchiveChanges.withLock {
                    val source = historyFile(owner)
                    active()
                    readHistoryIndex(source, owner, sourceCode, ::active)
                    ScheduledArchive(sourceCode, source.inputStream().use { copyHistory(it, null, ::active) })
                }
            }
            // A slow documents provider must never hold the session lock or block sign-out.
            AutomaticHistory.requireWritable(appContext, tree)
            gate.withLock {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                check(historyPlanStore(owner).storeId == store.storeId)
                AutomaticHistory.enable(appContext, store, owner, tree, key, confirmation, archive)
            }
        }

    internal suspend fun stopHistorySchedule(owner: String) = withContext(Dispatchers.IO) {
        gate.withLock { AutomaticHistory.stop(appContext, historyPlanStore(owner)) }
    }

    internal suspend fun startAutomaticHistory(job: java.util.UUID): HistoryRun? = gate.withLock {
        if (!primarySession || closed || !erasure.permitsSessionAccess()) return@withLock null
        val c = connection
        if (c != null) return@withLock AutomaticHistory.match(appContext, c.storeId, job, c.client.userId())
        val saved = sessionStore.read() ?: return@withLock null
        try {
            if (!saved.recoveryConfirmed || !sessionStore.hasSdkStore(saved)) return@withLock null
            // A job left over from another sign-in must never start a session or touch the provider.
            val run = AutomaticHistory.match(appContext, saved.storeId, job, saved.session.userId) ?: return@withLock null
            connect(saved)
            run
        } finally { saved.storeKey.fill(0) }
    }

    // Use a separate SDK timeline. Opening conversations on behalf of a backup could send activity
    // or trigger an incoming call. The scanner uses the same strict decryption and sender checks.
    internal fun historyStoreId(owner: String): String? = connection?.takeIf {
        !closed && it.recoveryConfirmed && state.value.userId == owner && state.value.recovery == MessengerRecovery.Ready
    }?.storeId

    // Never access saved history credentials from the scheduled backup worker or a secondary account.
    private fun requireHistorySession(owner: String, store: String) {
        val c = requireConnection()
        check(primarySession && erasure.permitsSessionAccess() && historyStoreId(owner) == store &&
            c.client.userId() == owner && c.storeId == store)
    }

    internal suspend fun hasHistoryResume(owner: String, store: String): Boolean = withContext(Dispatchers.IO) {
        gate.withLock {
            requireHistorySession(owner, store)
            sessionStore.hasHistoryResume(store)
        }
    }

    internal suspend fun forgetHistoryResume(owner: String, store: String) = withContext(Dispatchers.IO) {
        // Secondary sessions cannot create a grant. Their normal manual imports still work.
        if (!primarySession) return@withContext
        gate.withLock {
            requireHistorySession(owner, store)
            sessionStore.forgetHistoryResume(store)
        }
    }

    internal suspend fun historyResume(owner: String, store: String, enrolment: String,
        save: HistoryResumePlan? = null, saveAllowed: suspend () -> Boolean = { false }
    ): HistoryResumePlan? = withContext(Dispatchers.IO) {
        gate.withLock {
            requireHistorySession(owner, store)
            check(enrolment == MessengerAppLockStore(appContext).historyEnrolment)
            if (save != null) {
                check(save.permits(owner, store, enrolment) && saveAllowed())
                val context = kotlinx.coroutines.currentCoroutineContext()
                context.ensureActive()
                sessionStore.writeHistoryResume(store, save) { context.ensureActive() }
                save
            } else sessionStore.readHistoryResume(store)?.takeIf { it.permits(owner, store, enrolment) }
        }
    }

    internal suspend fun historyFile(owner: String): java.io.File = withContext(Dispatchers.IO) {
        gate.withLock {
            val c = requireConnection()
            check(!closed && erasure.permitsSessionAccess() && c.client.userId() == owner && c.recoveryConfirmed)
            val dir = java.io.File(appContext.noBackupFilesDir, "messenger/" + sessionNamespace + "/" + c.storeId)
            check(dir.isDirectory)
            java.io.File(dir, "personal-history.vxh")
        }
    }

    /**
     * Read only the SDK's initial timeline snapshot. This does not select a room,
     * paginate, subscribe to typing, mark as read, offer a call or retry missing keys.
     * Query text never enters this function. No result is saved to disk.
     */
    internal suspend fun localInboxMessages(owner: String, room: MessengerRoom, preview: Boolean = false,
        depth: InboxSearchDepth = InboxSearchDepth.Recent):
        List<MessengerMessage>? = localInboxSnapshot(owner, room, preview, depth, null)?.messages

    internal suspend fun localInboxSnapshot(owner: String, room: MessengerRoom, preview: Boolean,
        depth: InboxSearchDepth, restoredStore: String?): LocalInboxSnapshot? = withContext(Dispatchers.IO) {
        fun current(c: Connection): Boolean {
            val state = this@MatrixRepository.state.value
            if (closed || connection !== c || !c.recoveryConfirmed || !c.blocksReady || !erasure.permitsSessionAccess() ||
                state.selectedRoomId != null || state.userId != owner || state.recovery != MessengerRecovery.Ready ||
                state.connection == MessengerConnection.SignedOut ||
                (restoredStore != null && (preview || c.storeId != restoredStore ||
                    state.connection != MessengerConnection.Synced))) return false
            val latest = state.rooms.firstOrNull { it.id == room.id } ?: return false
            return latest.contactKeyRevision == room.contactKeyRevision && sameRoomRoster(room, latest) &&
                room.inboxReadable(owner, state.verification?.userId) &&
                c.safety.policy.visibleRoom(latest)?.inboxReadable(owner, state.verification?.userId) == true
        }

        try {
            val (c, slot) = gate.withLock {
                val c = connection?.takeIf(::current) ?: return@withContext null
                val receipts = sessionStore.viewOnceReceipts(c.storeId)
                val timeline = requireRoom(c, room.id).use { it.timeline() }
                c to OpenTimeline(room, owner, timeline, c.groupCallOrigins, receipts).apply {
                    historyScan = true
                    if (restoredStore != null) restoredGuard =
                        RestoredCopyGuard(owner, restoredStore, room.id, includeLive = true)
                    if (!preview) visibleLimit = depth.limit
                }
            }
            try {
                val initial = kotlinx.coroutines.CompletableDeferred<Unit>()
                slot.listener = slot.timeline.addListener(object : TimelineListener {
                    override fun onUpdate(diff: List<TimelineDiff>) {
                        applyTimelineDiffs(c, slot, diff)
                        initial.complete(Unit)
                    }
                })
                // The SDK callback can run after addListener returns. Never hold
                // the account mutex while waiting for it or for another chat.
                withTimeoutOrNull(1_500L) { initial.await() } ?: return@withContext null
                gate.withLock {
                    if (!current(c)) return@withContext null
                    inboxSnapshot(c, slot, owner, room, preview)
                }
            } finally {
                closeInboxSnapshot(slot)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }

    // Keep monitor enter/exit outside the coroutine state machine. On Android a
    // return across the inlined lock and cleanup can produce unverifiable DEX.
    // The caller still holds the account gate and has rechecked the session.
    private fun CoroutineScope.inboxSnapshot(
        c: Connection, slot: OpenTimeline, owner: String, room: MessengerRoom, preview: Boolean,
    ): LocalInboxSnapshot? = synchronized(slot) {
        slot.closed = true
        if (slot.historyFailed) return@synchronized null
        val visible = visibleMessages(slot)
        val candidates = if (preview) visible.takeLast(1) else visible.takeLast(slot.visibleLimit)
        // A local echo may temporarily share a server event ID.
        // Suppress ambiguous rows until the remote event replaces it.
        val server = HashSet<String>()
        val local = HashSet<String>()
        for (entry in slot.items) if (entry != null && entry.visible) {
            if (entry.fromServer) server.add(entry.message.id) else local.add(entry.message.id)
        }
        val messages = candidates.mapNotNull { message ->
            ensureActive()
            if (message.id !in server || message.id in local) null
            else inboxProjection(owner, room, message, c.safety.policy, preview)
        }
        LocalInboxSnapshot(messages, slot.restoredGuard?.snapshot())
    }

    // Group copies are excluded from general search, backup and previews. This
    // foreground-only, local reader never opens a chat or pages older messages.
    internal suspend fun localThreadRows(owner: String, room: MessengerRoom): List<PrivateThreadRow>? =
        directSnapshotRows(owner,room,false) { c,slot -> threadSnapshot(c,slot,owner) }

    private suspend fun <T> directSnapshotRows(owner: String, room: MessengerRoom, protectedMode: Boolean,
        finish: (Connection,OpenTimeline) -> T?): T? =
        withContext(Dispatchers.IO) {
            fun allowed(c: Connection) = connection === c && !closed && c.recoveryConfirmed && c.blocksReady &&
                !timerRefreshPending(room.id) && erasure.permitsSessionAccess() && state.value.matchesPrivateCopy(owner, room) &&
                c.safety.policy.visibleRoom(room) == room && state.value.rooms.singleOrNull { it.id == room.id }?.sharedTimerUnavailable == false
            try {
                val (c, slot) = gate.withLock {
                    val c = connection?.takeIf(::allowed) ?: return@withContext null
                    val receipts = sessionStore.viewOnceReceipts(c.storeId)
                    val timeline = requireRoom(c, room.id).use { it.timeline() }
                    c to OpenTimeline(room, owner, timeline, c.groupCallOrigins, receipts).apply {
                        historyScan = true
                        collectThreads = !protectedMode
                        collectProtected = protectedMode
                        visibleLimit = INBOX_RECENT_MESSAGES
                    }
                }
                try {
                    val initial = kotlinx.coroutines.CompletableDeferred<Unit>()
                    slot.listener = slot.timeline.addListener(object : TimelineListener {
                        override fun onUpdate(diff: List<TimelineDiff>) {
                            applyTimelineDiffs(c, slot, diff)
                            initial.complete(Unit)
                        }
                    })
                    withTimeoutOrNull(1_500L) { initial.await() } ?: return@withContext null
                    gate.withLock { if (allowed(c)) finish(c,slot) else null }
                } finally { closeInboxSnapshot(slot) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        }

    private suspend fun protectedEvents(owner: String, room: MessengerRoom): List<ProtectedEvent>? =
        directSnapshotRows(owner,room,true) { c,slot ->
            synchronized(slot) {
                slot.closed = true
                if (slot.historyFailed) return@synchronized null
                val visible = visibleMessages(slot).takeLast(200)
                val entries = slot.items.filterNotNull().filter { it.fromServer && it.visible }.groupBy { it.message.id }
                val now = System.currentTimeMillis()
                visible.mapNotNull { row ->
                    val packet = entries[row.id]?.singleOrNull()?.protectedPacket ?: return@mapNotNull null
                    val expires = row.expiresAt ?: return@mapNotNull null
                    if (row.edited || row.forwarded || row.bodyCovered || row.attachment!=null || row.replyToId!=null ||
                        !row.id.startsWith('$') || expires<=now || row.text!=PROTECTED_NOTICE ||
                        row.own!=(row.sender==owner) || (row.sender!=owner && row.sender!=room.peerId) ||
                        !c.safety.policy.allows(room.id,row.sender,row.id,row.timestampMillis)) return@mapNotNull null
                    ProtectedEvent(packet,row.id,row.timestampMillis,expires,row.own)
                }
            }
        }

    // A protected message can only reach sendRaw as a sealed packet. It never
    // enters drafts, ordinary send, forwarding, notifications or scheduled send.
    internal suspend fun protectedExchange(owner: String, room: MessengerRoom, action: ProtectedAction,
        stillOpen: () -> Boolean): ProtectedView? {
        if (action != ProtectedAction.Refresh) return null
        val initial = connection ?: return null
        val events = protectedEvents(owner,room) ?: return null
        return operation<ProtectedView?>(null,"Protected chat paused. Check both phones, the contact and the connection.") {
            val c = safetySession(owner)
            val peer = checkNotNull(room.peerId)
            fun allowed() = c===initial && c===connection && !closed && erasure.permitsSessionAccess() &&
                c.recoveryConfirmed && c.blocksReady && stillOpen() && isOtherLocalUser(c,peer) &&
                state.value.matchesPrivateCopy(owner,room) && !timerRefreshPending(room.id) &&
                c.safety.policy.visibleRoom(room)==room &&
                state.value.rooms.singleOrNull { it.id==room.id }?.sharedTimerUnavailable==false
            if (!allowed()) return@operation null
            checkCanSendTo(c,room,requireJoinedPeer=true)
            val code = sdkContactCode(c,peer,true) ?: return@operation null
            val directory = MessengerSafetyHttp(auth,c.client.session())
            val pair = directory.protectedPair(peer,room.id,code)
            if (!allowed() || sdkContactCode(c,peer,false)?.qr!=code.qr) return@operation null
            val persistence = sessionStore.protectedStore(c.storeId,room.id)
            val protected = persistence.read(pair) ?: return@operation null
            val policy = c.safety.policy
            fun current() = allowed() && c.safety.policy===policy
            if (!current()) return@operation null
            protected.ingest(events,System.currentTimeMillis())
            val result = protected.view(events,System.currentTimeMillis())
            result.takeIf { current() }
        }
    }

    private fun threadSnapshot(c: Connection, slot: OpenTimeline, owner: String): List<PrivateThreadRow>? =
        synchronized(slot) {
            slot.closed = true
            if (slot.historyFailed) return@synchronized null
            val messages = visibleMessages(slot).takeLast(INBOX_RECENT_MESSAGES)
            val byId = slot.items.filterNotNull().filter { it.visible }.groupBy { it.message.id }
            val now = System.currentTimeMillis()
            messages.mapNotNull { row ->
                val entry = byId[row.id]?.singleOrNull()?.takeIf { it.fromServer } ?: return@mapNotNull null
                val post = entry.threadPost ?: return@mapNotNull null
                PrivateThreadRow(post, slot.room, row).takeIf { it.visible(state.value, owner, c.safety.policy, now) }
            }
        }

    private fun closeInboxSnapshot(slot: OpenTimeline) {
        synchronized(slot) {
            slot.closed = true
            slot.items.clear()
        }
        try { slot.listener?.apply { cancel(); close() } }
        finally { slot.timeline.close() }
    }

    internal fun historyAllowed(owner: String, line: HistoryLine): Boolean {
        val now = state.value
        if (now.userId != owner || now.recovery != MessengerRecovery.Ready) return false
        val room = now.rooms.firstOrNull { it.id == line.room && it.canArchiveHistory() } ?: return false
        // Archives can come from another phone. Old rows have no type beyond text vs attachment.
        val policy = safetyPolicy(owner) ?: return false
        if (!room.selfNotes && timerRefreshPending(room.id)) return false
        if (policy.sharedDeadline(line.room, line.time) != null || room.timerIncoming(owner, line.sender) &&
            policy.incomingTimers.protectedAt(line.room, line.time, line.attachment != null)) return false
        return (line.sender == owner || room.acceptsSender(line.sender)) &&
            safetyAllows(owner, line.room, line.sender, line.id, line.time)
    }

    internal suspend fun confirmHistoryBlocks(owner: String, guard: HistoryExportGuard) {
        val (c, source) = gate.withLock {
            val current = safetySession(owner)
            check(!closed && current.recoveryConfirmed && erasure.permitsSessionAccess())
            guard.checkActive(current.safety.policy, blockSync.value.current, state.value.connection)
            current to MessengerSafetyHttp(auth, current.client.session()).blocks()
        }
        try {
            // Read only. A network failure or disagreement with the pinned rules aborts this export.
            guard.confirm(source)
        } catch (failure: Exception) {
            c.nextBlockRead = 0L
            throw failure
        }
    }

    internal suspend fun writeHistory(owner: String, writer: HistoryWriter,
        restored: RestoredHistoryExport? = null, progress: (String) -> Unit): HistoryCount =
        withContext(Dispatchers.IO) {
            // A one-off transfer needs the same complete chat list and key checks as a daily copy.
            val session = gate.withLock { safetySession(owner) }
            requireStandardAction(session, "Maximum Protection blocks history exports.")
            progress("Checking the synced chat list…")
            withTimeoutOrNull(60_000L) { session.historyRoomsReady.first { it } }
                ?: throw HistoryExportStopped(HistoryProblem.Rooms)
            val c = gate.withLock {
                val current = requireConnection()
                check(current === session)
                if (!current.historyRoomsReady.value) throw HistoryExportStopped(HistoryProblem.Rooms)
                check(!closed && current.recoveryConfirmed && current.client.userId() == owner && erasure.permitsSessionAccess())
                check(state.value.connection == MessengerConnection.Synced)
                refresh(current, strictHistory = true)
                current
            }
            fun active() {
                requireStandardAction(c, "Maximum Protection blocks history exports.")
                check(!closed && connection === c && erasure.permitsSessionAccess() && c.recoveryConfirmed &&
                    state.value.userId == owner && state.value.recovery == MessengerRecovery.Ready &&
                    state.value.connection == MessengerConnection.Synced)
                if (!c.historyRoomsReady.value) throw HistoryExportStopped(HistoryProblem.Rooms)
            }
            // Pagination is visible to the service. Do not export local pin or title order.
            val eligible = state.value.rooms.filter { it.canArchiveHistory() }.sortedBy { it.id }
            var unavailable = 0
            val seen = mutableSetOf<Pair<String, String>>()
            for ((index, chat) in eligible.withIndex()) {
                progress("Reading chat " + (index + 1) + " of " + eligible.size)
                val slot = gate.withLock {
                    active()
                    requireRoom(c, chat.id).use { room ->
                        val current = checkNotNull(roomSnapshot(c, room))
                        check(current.canArchiveHistory() && sameRoomRoster(chat, current))
                        sharedTextTimer(c, current)
                        OpenTimeline(current, owner, room.timeline(), c.groupCallOrigins,
                            sessionStore.viewOnceReceipts(c.storeId)).apply {
                            historyScan = true
                            historyObserver = restored?.observer(chat.id)
                            historyKeys = HistoryKeyWait()
                        }
                    }
                }
                try {
                    slot.listener = slot.timeline.addListener(object : TimelineListener {
                        override fun onUpdate(diff: List<TimelineDiff>) = applyTimelineDiffs(c, slot, diff)
                    })
                    // Backfill the full available history, not just the current 200-message viewport.
                    var pages = 0
                    do {
                        gate.withLock { active() }
                        if (++pages > 500) throw HistoryExportStopped(HistoryProblem.Limit)
                        if (slot.historyFailed) throw HistoryExportStopped(HistoryProblem.Timeline)
                        val reached = withTimeoutOrNull(60_000L) { slot.timeline.paginateBackwards(100u) }
                            ?: throw HistoryExportStopped(HistoryProblem.Timeline)
                        // The SDK delivers timeline changes on an independent callback.
                        delay(75)
                    } while (!reached)
                    val expectsEvents = slot.timeline.latestEventId() != null
                    fun incomplete() = HistoryExportStopped(synchronized(slot) {
                        checkNotNull(slot.historyKeys).problem()
                    })
                    withTimeoutOrNull(15_000L) {
                        while (true) {
                            val revision = slot.historyRevision
                            delay(350)
                            if (slot.historyFailed) break
                            if (slot.historyRevision == revision) {
                                val pending = synchronized(slot) {
                                    slot.pendingDecryptionSessions.toList().also { slot.pendingDecryptionSessions.clear() }
                                }
                                if (pending.isEmpty()) {
                                    // retryDecryption only queues work. Wait for the corresponding SDK diffs.
                                    val ready = synchronized(slot) {
                                        slot.historyReady(expectsEvents)
                                    }
                                    if (ready) break
                                } else {
                                    slot.timeline.retryDecryption(pending)
                                    delay(1_000)
                                }
                            }
                        }
                    } ?: throw incomplete()
                    var snapshot = 0L
                    val items = synchronized(slot) {
                        snapshot = slot.historyRevision
                        if (slot.historyFailed || !slot.historyReady(expectsEvents)) throw incomplete()
                        slot.visibleLimit = slot.items.size
                        val mapped = slot.items.filterNotNull().associateBy { it.message.id }
                        visibleMessages(slot).mapNotNull { msg ->
                            val entry = mapped[msg.id] ?: return@mapNotNull null
                            if (entry.ballot != null || entry.reaction != null || entry.ticket != null ||
                                !msg.eligibleForHistory() || !seen.add(chat.id to msg.id)) return@mapNotNull null
                            val body = buildString {
                                append(msg.text)
                                msg.location?.let { append('\n').append(it.coordinates) }
                                msg.poll?.let { poll ->
                                    poll.choices.forEachIndexed { i, choice ->
                                        append('\n').append(choice).append(" (").append(poll.totals[i]).append(')')
                                    }
                                }
                                for (r in msg.reactions) append(' ').append(r.emoji).append(' ').append(r.count)
                            }
                            val row = HistoryLine(chat.id, chat.title, msg.id, msg.sender, msg.timestampMillis, body, msg.attachment)
                            if (historyAllowed(owner, row)) row to entry else null
                        }
                    }
                    var retained: Set<TimelineEntry>? = null
                    for ((row, entry) in items) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (!historyAllowed(owner, row)) continue
                        val payload = row.attachment?.let { meta ->
                            val session = gate.withLock { active(); c.client.session() }
                            val file = checkNotNull(entry.file)
                            try {
                                downloadMedia(session, auth.checkedBaseUrl(session.homeserverUrl), file, meta.size)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                unavailable++
                                null
                            }
                        }
                        try {
                            if (row.attachment != null && payload == null && restored == null) continue
                            if (row.attachment != null) gate.withLock { active() }
                            if (!historyAllowed(owner, row)) continue
                            // Suppress rows removed or replaced while an attachment was downloading.
                            if (slot.historyRevision != snapshot) synchronized(slot) {
                                retained = slot.items.filterNotNullTo(mutableSetOf())
                                snapshot = slot.historyRevision
                            }
                            if (retained?.contains(entry) == false) continue
                            if (row.attachment != null && payload == null) {
                                // A concurrent edit or redaction must also suppress the old file.
                                val kept = restored != null && synchronized(slot) {
                                    snapshot == slot.historyRevision && restored.retainUnavailableAttachment(row)
                                }
                                if (kept) unavailable--
                                continue
                            }
                            writer.append(row, payload)
                        } finally { payload?.fill(0) }
                    }
                    gate.withLock {
                        active()
                        requireRoom(c, chat.id).use { room ->
                            val current = checkNotNull(roomSnapshot(c, room))
                            check(current.canArchiveHistory() && slot.matches(current))
                            if (!current.selfNotes && timerRefreshPending(current.id))
                                throw HistoryExportStopped(HistoryProblem.Rooms)
                        }
                    }
                    synchronized(slot) {
                        if (slot.historyFailed || !slot.historyReady(expectsEvents)) throw incomplete()
                    }
                } finally {
                    synchronized(slot) {
                        slot.closed = true
                        slot.historyObserver = null
                        slot.expiryJob?.cancel()
                        slot.items.clear()
                    }
                    slot.listener?.apply { cancel(); close() }
                    slot.timeline.close()
                }
            }
            gate.withLock {
                active()
                refresh(c, strictHistory = true)
                // A cold sync can discover more rooms during pagination. Retry with the complete roster.
                val current = state.value.rooms.filter { it.canArchiveHistory() }.associateBy { it.id }
                if (eligible.size != current.size || !eligible.all { room ->
                    current[room.id]?.let { sameRoomRoster(room, it) } == true
                }) throw HistoryExportStopped(HistoryProblem.Rooms)
                active()
            }
            if (restored != null) {
                progress("Adding eligible restored messages and files…")
                val permissions = restoredAccess(owner, c.storeId)
                restored.appendTo(writer) { row ->
                    permissions[row.room]?.allows(row) == true && historyAllowed(owner, row)
                }
                active()
            }
            writer.finish(unavailable)
        }

    private suspend fun watchEnrolledContact(c: Connection, roomId: String, notify: (Sequence<String>) -> Unit): TaskHandle? {
        val observer = object : IdentityStatusChangeListener {
            override fun call(identityStatusChange: List<IdentityStatusChange>) = notify(identityViolations(identityStatusChange))
        }
        var handle: TaskHandle? = null
        try {
            c.client.getRoom(roomId)?.use { room ->
                // Never let an optional subscription monopolise the operation gate.
                withTimeoutOrNull(250L) { handle = room.subscribeToIdentityStatusChanges(observer) }
            }
            return handle
        } catch (cancelled: CancellationException) {
            handle?.let(::releaseIdentityObserver)
            throw cancelled
        } catch (_: Exception) {
            handle?.let(::releaseIdentityObserver)
            return null
        }
    }

    private suspend fun watchContactWarnings(c: Connection, room: Room, slot: OpenTimeline) {
        // Keep the timeline listener for groups and for direct chats still
        // waiting on a subscription. Do not double-subscribe an enrolled room.
        if (!slot.room.isGroup && c.contactMonitor.covers(slot.room)) return
        val watch = ContactWarningWatch(slot.ownUserId, slot.room)
        if (!watch.active) return
        val observer = object : IdentityStatusChangeListener {
            override fun call(identityStatusChange: List<IdentityStatusChange>) {
                if (!watch.enqueue(identityViolations(identityStatusChange))) return
                scope.launch {
                    gate.withLock {
                        if (closed || connection !== c || opened !== slot || slot.closed || !erasure.permitsSessionAccess())
                            return@withLock
                        val peers = watch.take(state.value) - c.safety.policy.blocked
                        if (peers.isEmpty()) return@withLock
                        // Persist even a brief violation if the old key has already returned. A
                        // group-only observation cannot enrol a user or authorise a directory query.
                        flagContacts(c, peers, ContactComparison.Changed)
                        refreshStoredRooms(c)
                    }
                }
            }
        }
        try {
            // Attaching the SDK observer can wait for room membership to load. The normal sync
            // loop and the send checks remain active even if this optional fast path times out.
            withTimeoutOrNull(1_500L) { slot.identityListener = room.subscribeToIdentityStatusChanges(observer) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: ClientException) { /* The existing refresh loop continues to recheck local identities. */ }
    }

    private suspend fun attachTimeline(c: Connection, room: Room, info: MessengerRoom,
        depth: InboxSearchDepth = InboxSearchDepth.Recent, restoreLimit: Int? = null) {
        if (automaticActive(c) && isNotificationRoom(info) && info.canPost) {
            try {
                val peers = info.automaticPeers(c.client.userId())
                val channel = bindAutomatic(c,info,peers,false)
                if (!channel.ready(peers)) {
                    recoverAutomatic(c,room,channel,peers)
                    advanceAutomatic(c,info,room,channel,peers)
                }
                // A warm channel can outlive its UI and the original bind may
                // have happened before verification of the shared timer.
                if (!info.selfNotes && channel.ready(peers) && !legacyServerGroupFixture(c))
                    saveSealedHistory(c,withTimerStatus(c,info),channel)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* History remains available. All sends recheck the key binding. */ }
        }
        val timeline = room.timeline()
        val slot = OpenTimeline(info, c.client.userId(), timeline, c.groupCallOrigins, sessionStore.viewOnceReceipts(c.storeId))
        // Use the same bounded window before the SDK delivers its first update.
        // Opening a result never asks the server for older pages.
        slot.visibleLimit = restoreLimit ?: depth.limit
        slot.restoredGuard = RestoredCopyGuard(slot.ownUserId, c.storeId, slot.room.id)
        opened = slot
        try {
            slot.typingListener = room.subscribeToTypingNotifications(object : TypingNotificationsListener {
                override fun call(typingUserIds: List<String>) {
                    val peers = info.activityPeers(slot.ownUserId)
                    slot.typingUsers = typingUserIds.filterTo(mutableSetOf()) { it in peers }
                    slot.typingUntil = android.os.SystemClock.elapsedRealtime() + 30_000
                }
            })
            slot.listener = timeline.addListener(object : TimelineListener {
                override fun onUpdate(diff: List<TimelineDiff>) = applyTimelineDiffs(c, slot, diff)
            })
            watchContactWarnings(c, room, slot)
        } catch (e: Exception) {
            closeTimeline()
            throw e
        }
    }

    private fun applyTimelineDiffs(c: Connection, slot: OpenTimeline, diffs: List<TimelineDiff>) {
        try {
            synchronized(slot) {
                if (slot.closed) return
                detachSealed(slot)
                // Keep null placeholders so virtual/non-text entries do not shift SDK diff indices.
                for (diff in diffs) when (diff) {
                    is TimelineDiff.Append -> slot.items.addAll(diff.values.map { readMessage(slot, it) })
                    TimelineDiff.Clear -> {
                        slot.historyKeys?.clear()
                        slot.items.clear()
                    }
                    is TimelineDiff.PushFront -> slot.items.add(0, readMessage(slot, diff.value))
                    is TimelineDiff.PushBack -> slot.items.add(readMessage(slot, diff.value))
                    TimelineDiff.PopFront -> slot.items.removeAt(0)
                    TimelineDiff.PopBack -> slot.items.removeAt(slot.items.lastIndex)
                    is TimelineDiff.Insert -> slot.items.add(diff.index.toInt(), readMessage(slot, diff.value))
                    is TimelineDiff.Set -> {
                        val replacement = readMessage(slot, diff.value)
                        val previous = slot.items.set(diff.index.toInt(), replacement)
                        if (previous != null && previous.message.id != replacement?.message?.id)
                            slot.restoredGuard?.remove(previous.message.id)
                    }
                    is TimelineDiff.Remove -> slot.items.removeAt(diff.index.toInt())?.let {
                        slot.restoredGuard?.remove(it.message.id)
                    }
                    is TimelineDiff.Truncate -> slot.items.subList(diff.length.toInt(), slot.items.size).clear()
                    is TimelineDiff.Reset -> {
                        slot.historyKeys?.clear()
                        slot.items.clear()
                        slot.items.addAll(diff.values.map { readMessage(slot, it) })
                    }
                }
                if (slot.historyScan) {
                    attachSealed(slot,System.currentTimeMillis())
                    if (slot.items.size > 60_000) slot.historyFailed = true
                    slot.historyRevision++
                    return
                }
                // A hidden event may be the only change. Publish it before
                // dropping the old live item, including for an unchanged viewport.
                mutableRestoredGuard.value = checkNotNull(slot.restoredGuard).snapshot()
                val rendered = visibleMessages(slot)
                // Timeline decryption can complete after the sync-only background callback.
                rendered.asReversed().firstNotNullOfOrNull { message ->
                    message.groupCallEvent?.takeIf { !message.own && it.isInvitation && it.call.current() }
                }?.let { event ->
                    scope.launch {
                        gate.withLock {
                            if (connection === c && opened === slot && state.value.recovery == MessengerRecovery.Ready)
                                groupInvitations.offer(event)
                        }
                    }
                }
                rendered.asReversed().firstNotNullOfOrNull { it.callInvite }?.let { invite ->
                    scope.launch {
                        gate.withLock {
                            if (connection === c && opened === slot && state.value.permitsIncomingAnswer(invite))
                                incomingCalls.offer(invite)
                        }
                    }
                }
                mutableState.update {
                    if (it.selectedRoomId == slot.room.id) it.copy(messages = rendered) else it
                }
                val retrySessions = slot.pendingDecryptionSessions.toList()
                slot.pendingDecryptionSessions.clear()
                if (retrySessions.isNotEmpty()) {
                    scope.launch {
                        gate.withLock {
                            if (opened === slot && state.value.recoveredWithKey &&
                                state.value.recovery == MessengerRecovery.Ready
                            ) {
                                // Recovery may finish before a cached timeline subscribes to the
                                // SDK's backup-available update. Retry its missing sessions after
                                // attaching the listener so the SDK can fetch their backed-up keys.
                                // The same cross-signed decryption and strict rendering checks apply.
                                try {
                                    // This FFI method queues native work and returns immediately.
                                    slot.timeline.retryDecryption(retrySessions)
                                } catch (_: Exception) {
                                    mutableState.update { it.copy(error =
                                        "Could not reload earlier messages. Reopen the conversation to try again.") }
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            synchronized(slot) {
                if (slot.historyScan) {
                    slot.historyFailed = true
                    return
                }
                slot.closeOpening()
                if (!slot.closed) slot.restoredGuard?.let {
                    it.fail()
                    mutableRestoredGuard.value = it.snapshot()
                }
                if (!slot.closed && state.value.selectedRoomId == slot.room.id) {
                    mutableState.update {
                        it.copy(messages = emptyList(), error = "Conversation updates could not load. Reopen the conversation.")
                    }
                }
            }
        } finally {
            diffs.forEach(TimelineDiff::destroy)
        }
    }

// Remove only the appended sealed rows. SDK diff indices continue to
    // address exactly the same timeline, including all null placeholders.
    private fun detachSealed(slot: OpenTimeline) {
        if (slot.appended == 0) return
        slot.items.subList(slot.items.size - slot.appended,slot.items.size).clear()
        slot.appended = 0
    }

    private fun attachSealed(slot: OpenTimeline, now: Long) {
        detachSealed(slot)
        if (slot.room.selfNotes || (!primarySession && sealedFixture == null)) return
        val c = connection ?: return
        val channel = c.automatic[slot.room.id] ?: return
        val checked = channel.checked ?: return
        if (channel.owner != slot.ownUserId || c.authRejected || !c.recoveryConfirmed || !c.blocksReady ||
            closed || !erasure.permitsSessionAccess() || state.value.recovery != MessengerRecovery.Ready ||
            c.keyLogConflict ||
            checked.contactKeyRevision != slot.room.contactKeyRevision ||
            !sameRoomRoster(checked,slot.room) || !isNotificationRoom(slot.room)) return
        val policy = c.safety.policy
        val recent = try {
            channel.sealedPrune(now) { !policy.deleted(slot.room.id,it.id,it.at) }
            channel.sealedRows(now)
        } catch (_: Exception) { return }
        val pending = try { channel.sealedPendingAll(now).values.map { it.eventId }.toSet() }
            catch (_: Exception) { return }
        val rows = if (slot.historyScan || !c.timerReady(slot.room.id) || c.timerPending(slot.room.id)) recent
            else c.sealedHistory[slot.room.id]?.merged(withTimerStatus(c,slot.room),channel.owner,policy,recent,pending) ?: recent
        val removed = sealedRemovals(rows)
        for (row in rows) {
            if (row.content.has(PRIVATE_ROSTER_FIELD) || !sealedPayloadAllowed(row.content) ||
                row.id in pending || row.id in removed || row.content.has(SEALED_REMOVAL)) continue
            val sender = if (row.own) channel.owner else row.peer
            if (!policy.allows(slot.room.id,sender,row.id,row.at)) continue
            val mark = slot.openingMarker?.takeIf { it.message.id == row.id }
            val entry = mark ?: try {
                val status = if (row.own) MessengerDelivery.Sent else MessengerDelivery.Received
                readPayload(slot,row.id,sender,row.at,row.own,status,row.content,true,true,true,false,null,null) { null }
                    ?.also {
                        it.fromServer = true
                        it.message = it.message.copy(automaticProtected=true,sealedDelivery=true)
                    }
            } catch (_: Exception) { null }
            if (entry != null) {
                slot.items.add(entry)
                slot.appended++
            }
        }
    }

    private fun visibleMessages(slot: OpenTimeline): List<MessengerMessage> {
        val now = System.currentTimeMillis()
        attachSealed(slot,now)
        val policy = connection?.safety?.policy ?: return emptyList()
        slot.activeOpening?.let { viewer ->
            val marker = slot.openingMarker?.message
            val shortened = marker != null && (policy.sharedDeadline(slot.room.id, marker.timestampMillis) ?: Long.MAX_VALUE) <
                (marker.expiresAt ?: Long.MAX_VALUE)
            if (shortened || viewer.closed.value || !viewer.permitted(state.value) || slot.items.none { it === slot.openingMarker })
                slot.closeOpening()
        }
        // Also release expired plaintext outside the visible page. Keep SDK diff indices stable.
        var firstExpiry: Long? = null
        for (i in slot.items.indices) {
            val entry = slot.items[i] ?: continue
            if (policy.deleted(slot.room.id, entry.message.id, entry.message.timestampMillis)) {
                if (entry !== slot.openingMarker) slot.items[i] = null
                continue
            }
            if (entry.visible) entry.message = policy.messageDeadline(slot.room, entry.message, now)
            val expiry = entry.message.expiresAt ?: continue
            if (expiry <= now) slot.items[i] = null
            else if (expiry != Long.MAX_VALUE) firstExpiry = minOf(firstExpiry ?: expiry, expiry)
        }
        val ordered = slot.items.filterNotNull().let { if (slot.appended > 0) it.sortedBy { e -> e.message.timestampMillis } else it }
        val entries = ordered.filter {
            val m = it.message
            policy.allows(slot.room.id, m.sender, m.id, m.timestampMillis)
        }
        val edits = entries.filter { it.editOf != null && it.message.automaticProtected }
            .groupBy { it.editOf to it.message.sender }
        val pins = MessagePins()
        val eligible = hashSetOf<String>()
        for (entry in ordered) {
            if (entry.visible && entry.message.canPinMessage()) eligible += entry.message.id
            entry.pin?.takeIf { it.target in eligible && policy.allows(slot.room.id, entry.message.sender,
                entry.message.id, entry.message.timestampMillis) }?.let { pins.apply(it, entry.message.timestampMillis) }
        }
        pins.expire(now)
        val delivered = mutableMapOf<String, MutableSet<String>>()
        for (entry in entries) entry.deliveryTargets?.forEach { id ->
            delivered.getOrPut(id) { mutableSetOf() }.add(entry.message.sender)
        }
        val holdFrom = if (slot.room.selfNotes || !isNotificationRoom(slot.room)) null
            else if (connection?.timerReady(slot.room.id) != true) 0L
            else connection?.timerPendingSince(slot.room.id)
        val visible = entries.filter {
            it.visible && (holdFrom == null || it.message.timestampMillis < holdFrom || !it.message.sharedTimerEligible())
        }
        val messages = visible.filterIndexed { index, entry ->
            index >= visible.size - slot.visibleLimit || pins.contains(entry.message.id)
        }.map { entry ->
            if (entry.message.bodyCovered) return@map entry.message.withoutPrivateBody()
            val original = entry.message
            val lastEdit = edits[original.id to original.sender]?.lastOrNull {
                it.message.timestampMillis >= original.timestampMillis && it.message.id != original.id
            }
            if (lastEdit != null && original.attachment == null && original.canForward() && original.automaticProtected)
                return@map original.copy(text = lastEdit.message.text,edited = true,sitePreview = null)
            val recipients = delivered[entry.message.id]
            if (recipients != null && entry.message.canShowDeviceDelivery())
                return@map if (slot.room.isGroup) entry.message.copy(groupDeliveredTo = recipients)
                    else entry.message.copy(deviceDelivered = true)
            if (entry.message.attachment?.viewOnce == true && entry.message.id in slot.openedHere)
                return@map entry.message.copy(openedHere = true)
            val control = entry.groupCall
            if (control == null || !control.call.current()) return@map entry.message
            if (!control.isInvitation) {
                val origin = synchronized(slot.groupCallOrigins) { slot.groupCallOrigins[entry.message.id] }
                if (origin == null || origin.roomId != slot.room.id || origin.sender != control.sender ||
                    origin.deviceId != control.deviceId) return@map entry.message
            }
            entry.message.copy(groupCallEvent = control)
        }
        val nextExpiry = listOfNotNull(firstExpiry, pins.nextExpiry()).minOrNull()
        if (!slot.historyScan && slot.nextExpiry != nextExpiry) {
            slot.nextExpiry = nextExpiry
            slot.expiryJob?.cancel()
            if (nextExpiry != null) slot.expiryJob = scope.launch {
                delay((nextExpiry - System.currentTimeMillis()).coerceAtLeast(1))
                synchronized(slot) {
                    if (!slot.closed) {
                        slot.nextExpiry = null
                        val refreshed = visibleMessages(slot)
                        mutableState.update { if (it.selectedRoomId == slot.room.id) it.copy(messages = refreshed) else it }
                    }
                }
            }
        }
        val visibleIds = messages.mapTo(hashSetOf()) { it.id }
        val reactions = mutableMapOf<String, MutableMap<String, MutableSet<String>>>()
        for (entry in entries) {
            val reaction = entry.reaction ?: continue
            if (reaction.target !in visibleIds) continue
            val senders = reactions.getOrPut(reaction.target) { mutableMapOf() }.getOrPut(reaction.emoji) { mutableSetOf() }
            if (reaction.active) senders.add(entry.message.sender) else senders.remove(entry.message.sender)
        }
        val polls = mutableMapOf<String, MessengerPollTally>()
        for (entry in entries) {
            val message = entry.message
            // The authenticated timeline orders each ballot relative to the creator's first end event.
            if (message.id in visibleIds && message.poll != null)
                polls.getOrPut(message.id) { MessengerPollTally(message.poll, message.sender) }
            entry.pollEnd?.let { polls[it]?.end(message.sender) }
            val vote = entry.ballot ?: continue
            polls[vote.target]?.submitEvent(message.sender, vote.selection, message.timestampMillis, message.id)
        }
        return messages.map { message ->
            val current = polls[message.id]?.let { message.copy(poll = it.result(slot.ownUserId)) } ?: message
            val msg = if (pins.contains(message.id)) current.copy(pinOrder = pins.rank(message.id)) else current
            val byEmoji = reactions[msg.id] ?: return@map msg
            val grouped = byEmoji.keys.mapNotNull { emoji ->
                val senders = byEmoji[emoji]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                MessengerReaction(emoji, senders.size, slot.ownUserId in senders)
            }
            msg.copy(reactions = grouped)
        }
    }

    // Both authenticated paths use the same content validation, expiry,
    // media, poll, private-thread, relation and delivery parsers. A local
    // mailbox row has no SDK event and cannot supply an SDK state pointer.
    private fun readPayload(slot: OpenTimeline, id: String, sender: String, timestamp: Long,
        own: Boolean, delivery: MessengerDelivery, outer: JSONObject?, automatic: Boolean,
        remote: Boolean, confirmed: Boolean, edited: Boolean, type: MessageType?, reply: String?,
        unchangedLegacy: () -> JSONObject?): TimelineEntry? {
        var replyToId = reply
        val isText = type is MessageType.Text || type == null && automatic && outer?.opt("msgtype") == "m.text"
        val original = if (!automatic) outer else {
            val inner = checkNotNull(outer)
            if (inner.automaticEnvelope() || inner.has(PROTECTED_FIELD)) return null
            val relation = inner.optJSONObject("m.relates_to")
            if (relation != null) {
                if (relation.opt("rel_type") == "m.replace") {
                    val target = relation.opt("event_id") as? String ?: return null
                    val replace = inner.optJSONObject("m.new_content") ?: return null
                    val body = replace.opt("body") as? String ?: return null
                    if (relation.length() != 2 || !target.startsWith('$') || target.length !in 2..256 ||
                        inner.length() != 4 || inner.opt("msgtype") != "m.text" || inner.opt("body") != "* $body" ||
                        replace.length() != 2 || replace.opt("msgtype") != "m.text" || body.isBlank() ||
                        body.encodeToByteArray().size > MAX_TEXT_BYTES || messengerTransferName(body) != null) return null
                    return TimelineEntry(MessengerMessage(id,sender,body,timestamp,own,
                        delivery),editOf = target)
                }
                val reply = relation.optJSONObject("m.in_reply_to") ?: return null
                replyToId = (reply.opt("event_id") as? String)?.takeIf {
                    relation.length() == 1 && reply.length() == 1 && it.startsWith('$') && it.length in 2..256
                } ?: return null
            }
            if (isProtectedMediaContent(inner)) {
                val parsed = parseProtectedMedia(inner,timestamp,slot.ownUserId.substringAfter(':'),
                    System.currentTimeMillis()) ?: return null
                val media = parsed.media
                return TimelineEntry(MessengerMessage(id,sender,media.caption,timestamp,
                    own,delivery,media.meta,replyToId = replyToId,expiresAt = parsed.expiresAt,
                    forwarded = parsed.forwarded,openedHere = media.ticket != null && !own &&
                        slot.receipts.contains(slot.room.id,id)),media.file,ticket = media.ticket)
            }
            if (inner.opt("msgtype") == "m.location") {
                val location = MessengerLocation.parse(inner.optString("geo_uri")) ?: return null
                return TimelineEntry(MessengerMessage(id,sender,"Shared location",timestamp,
                    own,delivery,replyToId = replyToId,location = location))
            }
            if ((inner.opt("msgtype") != "m.text" &&
                !(inner.has(DEVICE_DELIVERY_FIELD) && inner.opt("msgtype") == "m.notice")) ||
                inner.opt("body") !is String) return null
            inner
        }
        fun unchanged(): JSONObject? = if (automatic) original else unchangedLegacy()
        if (original?.has(PRIVATE_ROSTER_FIELD) == true) return null
        if (!automatic && original != null && (original.has(REACTION_FIELD) || original.has(DEVICE_DELIVERY_FIELD) ||
            original.has(MESSAGE_PIN_FIELD) || original.has(GROUP_REQUEST_FIELD)) &&
            connection?.automatic?.get(slot.room.id)?.checked != null) return null
        if (!automatic && (original?.has(CALL_INVITE_KEY) == true || original?.has(GROUP_CALL_FIELD) == true))
            return TimelineEntry(MessengerMessage(id,sender,"Earlier call",timestamp,
                own,delivery,callRecord = true))
        if (original?.optJSONObject(EXPIRY_FIELD)?.has("card") == true) {
            if (!isText || edited || replyToId != null ||
                !confirmed || unchanged() == null ||
                !slot.room.peerVerified || (slot.room.isGroup && !slot.room.canReadHistory)) return null
            val timed = parseTimedCard(original, timestamp, System.currentTimeMillis()) ?: return null
            if (timed.poll != null && sender !in slot.pollVoters) return null
            return TimelineEntry(MessengerMessage(id, sender, timed.poll?.question ?: "Shared location",
                timestamp, own, delivery, poll = timed.poll, location = timed.point,
                expiresAt = timed.expiresAt))
        }
        if (original?.optJSONObject(EXPIRY_FIELD)?.has("media") == true) {
            if (!isText || edited || replyToId != null ||
                !confirmed || unchanged() == null) return null
            val timed = parseTimedMedia(original, timestamp, slot.ownUserId.substringAfter(':'),
                System.currentTimeMillis()) ?: return null
            return TimelineEntry(MessengerMessage(id, sender, timed.media.caption, timestamp,
                own, delivery, timed.media.meta, expiresAt = timed.expiresAt,
                forwarded = timed.forwarded), timed.media.file)
        }
        if (original?.has(GROUP_PROFILE_FIELD) == true || original?.has(GROUP_LABEL_FIELD) == true || original?.has(SHARED_TIMER_FIELD) == true) return null
        if (original?.has(GROUP_REQUEST_FIELD) == true) {
            if (slot.room.isGroup || !slot.room.peerVerified || !isText || original.has(FORWARDED_FIELD) ||
                !id.startsWith('$') || edited || unchanged() == null) return null
            val request = readInvitationRequest(original) ?: return null
            val requestBody = if (automatic) original.getString("body") else (type as MessageType.Text).content.body
            if (request.callExpires != null && original.opt("body") != requestBody) return null
            return TimelineEntry(MessengerMessage(id, sender, requestBody, timestamp, own,
                delivery, groupRequest = request))
        }
        if (original?.has(MESSAGE_PIN_FIELD) == true) {
            if (!isText || edited || unchanged() == null ||
                !confirmed ||
                (slot.room.isGroup && sender !in slot.pollVoters)) return null
            val pin = readPin(original) ?: return null
            return TimelineEntry(MessengerMessage(id, sender, "", timestamp, own, delivery), pin = pin)
        }
        if (original?.has(VIEW_ONCE_FIELD) == true) {
            if (!isText || edited || !id.startsWith('$')) return null
            val media = parseViewOnce(original, slot.ownUserId.substringAfter(':')) ?: return null
            return TimelineEntry(MessengerMessage(id, sender, "", timestamp, own, delivery,
                attachment = media.meta, openedHere = !own && slot.receipts.contains(slot.room.id, id)), media.file, ticket = media.ticket)
        }
        if (original?.has(DEVICE_DELIVERY_FIELD) == true) {
            if ((!automatic && type !is MessageType.Notice) || own || !remote || edited ||
                !confirmed || unchanged() == null) return null
            val audience = if (slot.room.isGroup) {
                slot.deliveryAudience?.takeIf { it.contains(sender) && sender != slot.ownUserId } ?: return null
            } else {
                if (!verifiedDeliveryPeer(slot.room, slot.ownUserId, sender)) return null
                null
            }
            val received = deliveryTargets(original, audience) ?: return null
            return TimelineEntry(MessengerMessage(id, sender, "", timestamp, false, delivery),
                deliveryTargets = received)
        }
        val forwarded = original?.opt(FORWARDED_FIELD) == true
        if (original?.has(POLL_FIELD) == true) {
            // Only confirmed encrypted remote events from the current verified roster can create a poll or vote.
            if (!isText || !confirmed ||
                sender !in slot.pollVoters || edited || unchanged() == null ||
                original.has(VIEW_ONCE_FIELD) || original.has(EXPIRY_FIELD) || original.has(FORWARDED_FIELD)) return null
            val poll = readPollStart(original)
            val ballot = readPollVote(original)
            val end = readPollEnd(original)
            if (poll == null && ballot == null && end == null) return null
            return TimelineEntry(MessengerMessage(id, sender, poll?.question.orEmpty(), timestamp,
                own, delivery, poll = poll), ballot = ballot, pollEnd = end)
        }
        if (original?.has(EXPIRY_FIELD) == true) {
            val timed = parseTimedText(original, timestamp) ?: return null
            if (timed.expiresAt <= System.currentTimeMillis()) return null
            val post = if (slot.collectThreads && original.has(PRIVATE_THREAD_FIELD) &&
                isText && !edited && replyToId == null &&
                confirmed &&
                slot.room.peerId != null && !slot.room.isGroup && unchanged() != null)
                readThreadPost(original, slot.ownUserId, slot.room.peerId, sender, timed.text) else null
            val protected = if (slot.collectProtected && original.has(PROTECTED_FIELD) &&
                isText && !edited && replyToId==null &&
                remote && confirmed &&
                !slot.room.isGroup && slot.room.peerId!=null && unchanged()!=null)
                ProtectedPacket.read(original) else null
            return TimelineEntry(MessengerMessage(id, sender, timed.text, timestamp, own,
                delivery, replyToId = replyToId, expiresAt = timed.expiresAt, forwarded = forwarded), threadPost = post, protectedPacket = protected)
        }
        if (isText) {
            val raw = if (automatic) checkNotNull(original).getString("body") else (type as MessageType.Text).content.body
            val text = if (fitsTextOrCipherPackage(raw)) raw else raw.take(MAX_TEXT_BYTES)
            if (raw == REACTION_FALLBACK && remote) {
                val payload = unchanged()?.optJSONObject(REACTION_FIELD)
                if (payload != null) {
                    val target = payload.optString("event_id")
                    val emoji = payload.optString("key")
                    val active = payload.opt("active") as? Boolean ?: return null
                    if (!target.startsWith('$') || target.length > 256 || !validChatReaction(emoji)) return null
                    val message = MessengerMessage(id, sender, "", timestamp, own, delivery)
                    return TimelineEntry(message, reaction = PrivateReaction(target, emoji, active))
                }
            }
            val peer = slot.room.peerId
            val caller = if (own) slot.ownUserId else peer
            val callee = if (own) peer else slot.ownUserId
            val call = if (remote && !slot.room.isGroup && slot.room.encrypted && slot.room.peerVerified &&
                caller == sender && callee != null && raw in CALL_INVITE_BODIES) {
                unchanged()?.let(::parseMessengerCallInvite)?.takeIf {
                    // History remains recognisable after ringing ends. Validate the original room event and its time.
                    it.isCurrent(slot.room.id, sender, callee, timestamp) ||
                        it.isCurrent(slot.room.id, sender, callee)
                }
            } else null
            val groupCall = if (slot.room.isGroup && remote && confirmed &&
                raw in GROUP_CALL_FALLBACKS) {
                unchanged()?.takeUnless { it.has("m.relates_to") }?.let {
                    parseMessengerGroupCallEvent(it, slot.room, sender)
                }
            } else null
            val label = if (call == null) text else {
                val direction = if (own) "Outgoing" else "Incoming"
                if (call.video) "$direction video call" else "$direction voice call"
            }
            val ringing = call?.takeIf { !own && it.isCurrent(slot.room.id, sender, slot.ownUserId) }
            return TimelineEntry(MessengerMessage(id, sender, label, timestamp, own,
                delivery, callInvite = ringing, replyToId = replyToId, edited = edited, forwarded = forwarded,
                sitePreview = if (edited || forwarded || replyToId != null || call != null || groupCall != null)
                    null else readSitePreview(original, text),
                callRecord = original?.has(CALL_INVITE_KEY) == true || groupCall != null || raw in GROUP_CALL_FALLBACKS), groupCall = groupCall)
        }
        if (type is MessageType.Location) {
            if (!slot.room.peerVerified || (slot.room.isGroup && !slot.room.canReadHistory)) return null
            val point = MessengerLocation.parse(type.content.geoUri) ?: return null
            return TimelineEntry(MessengerMessage(id, sender, "Shared location", timestamp,
                own, delivery, replyToId = replyToId, location = point))
        }
        val media = incomingMedia(type ?: return null, slot.ownUserId.substringAfter(':')) ?: return null
        return TimelineEntry(MessengerMessage(id, sender, media.caption, timestamp, own,
            delivery, media.meta, replyToId = replyToId, forwarded = forwarded), media.file)
    }

    private fun readMessage(slot: OpenTimeline, item: TimelineItem): TimelineEntry? {
        val event = item.asEvent() ?: return null
        var automatic = false
        var stash: (() -> Unit)? = null
        fun decode(): TimelineEntry? {
            val eventKind = (event.content as? TimelineItemContent.MsgLike)?.content?.kind
            // Observe before filtering, including redactions, expired media and control events.
            slot.historyObserver?.let { observe ->
                if (eventKind !is MsgLikeKind.UnableToDecrypt) {
                    val id = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId
                        ?: (event.localSendState as? EventSendState.Sent)?.eventId
                    if (id != null) observe(id)
                }
            }
            if (event.sender != slot.ownUserId) {
                if (slot.room.isGroup) {
                    // Joined history can include messages sent before someone left. Matrix checks
                    // event membership. Accept a local sender only with the strict remote shield below.
                    if (!event.isRemote || matrixUserId(event.sender) != event.sender ||
                        event.sender.substringAfter(':') != slot.ownUserId.substringAfter(':')) return null
                } else if (event.sender != slot.room.peerId) return null
            }
            slot.historyKeys?.let { missing ->
                val id = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId
                val encrypted = (eventKind as? MsgLikeKind.UnableToDecrypt)?.msg as? EncryptedMessage.MegolmV1AesSha2
                if (id != null) missing.update(id, encrypted?.cause == UtdCause.UNKNOWN)
            }
            if (eventKind is MsgLikeKind.UnableToDecrypt && state.value.recoveredWithKey) {
                val encrypted = eventKind.msg as? EncryptedMessage.MegolmV1AesSha2
                if (encrypted?.cause == UtdCause.UNKNOWN &&
                    slot.retriedDecryptionSessions.size < MAX_VISIBLE_MESSAGES &&
                    slot.retriedDecryptionSessions.add(encrypted.sessionId)
                ) slot.pendingDecryptionSessions.add(encrypted.sessionId)
            }
            val kind = eventKind as? MsgLikeKind.Message ?: return null
            val type = kind.content.msgType
            val replyToId = (event.content as? TimelineItemContent.MsgLike)?.content?.inReplyTo?.eventId()
            // The pinned SDK's strict shield reports SentInClear for plaintext in encrypted rooms.
            val shield = if (event.isRemote) event.lazyProvider.getShields(true) else null
            val outer = if (event.isRemote) originalContent(event,allowEdited = true) else null
            automatic = outer?.automaticEnvelope() == true
            val active = connection ?: return null
            // An already displayed item may still have the SDK's earlier
            // unverified-identity shield. Resolve only the exact previously
            // authenticated local receipt. No live keys or controls may enter.
            val cachedOnly = automatic && event.isRemote && !event.isOwn && !automaticTimelineOrigin(active,event) &&
                event.sender !in active.firstContacts && automaticShields(shield,event.lazyProvider.getShields(false),true)
            if (automatic) {
                if ((!cachedOnly && !automaticTimelineOrigin(active,event)) || kind.content.isEdited ||
                    event.eventOrTransactionId !is EventOrTransactionId.EventId || originalContent(event) == null ||
                    replyToId != null || type !is MessageType.Text || type.content.body != AUTOMATIC_NOTICE) return null
            } else if (!canRenderStrictTimelineText(event.isRemote, shield) || !event.isRemote &&
                type is MessageType.Text && type.content.body == AUTOMATIC_NOTICE) return null
            val delivery = when {
                !event.isOwn -> MessengerDelivery.Received
                event.localSendState is EventSendState.SendingFailed -> MessengerDelivery.Failed
                !event.isRemote && event.localSendState !is EventSendState.Sent -> MessengerDelivery.Queued
                else -> MessengerDelivery.Sent
            }
            val id = (event.localSendState as? EventSendState.Sent)?.eventId ?: when (val value = event.eventOrTransactionId) {
                is EventOrTransactionId.EventId -> value.eventId
                is EventOrTransactionId.TransactionId -> value.transactionId
            }
            val original = if (!automatic) outer else {
                val inner = clearAutomatic(active,slot.room,checkNotNull(outer),event.sender,id,
                    event.timestamp.toLong(),event.isOwn,cachedOnly = cachedOnly) { proof,secret,rendered ->
                    if (proof.authenticatedExpiry == Long.MAX_VALUE) stash = {
                        val policy = active.safety.policy
                        if (connection === active && erasure.permitsSessionAccess() && !closed &&
                            policy.allows(slot.room.id,event.sender,id,proof.time) &&
                            policy.sharedDeadline(slot.room.id,proof.time) == null &&
                            policy.incomingTimers.deadline(slot.room.id,proof.time) == null &&
                            !timerRefreshPending(slot.room.id)) {
                            try { receipts(active,slot.room.id).save(proof,secret,Long.MAX_VALUE,rendered) }
                            catch (_: Exception) { /* Keep the original short-lived protected cache. */ }
                        }
                    }
                } ?: return if (active === connection && !closed && erasure.permitsSessionAccess() &&
                    active.safety.policy.allows(slot.room.id,event.sender,id,event.timestamp.toLong()))
                    active.callHistory.prior(slot.room,slot.ownUserId,id,event.sender,event.timestamp.toLong(),
                        event.isOwn,delivery)?.let { TimelineEntry(it) } else null
                inner
            }
            return readPayload(slot,id,event.sender,event.timestamp.toLong(),event.isOwn,delivery,original,
                automatic,event.isRemote,event.eventOrTransactionId is EventOrTransactionId.EventId,
                kind.content.isEdited,type,replyToId) { originalContent(event) }
        }
        try {
            val decoded = decode()?.also {
                it.fromServer = event.isRemote
                if (automatic) {
                    it.message = it.message.copy(automaticProtected = true)
                    if (it.visible && it.message.expiresAt == null && !it.message.callRecord &&
                        !it.message.bodyCovered && it.message.attachment?.viewOnce != true) stash?.invoke()
                }
            }
            slot.restoredGuard?.let { guard ->
                val id = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId
                    ?: (event.localSendState as? EventSendState.Sent)?.eventId
                if (id != null) {
                    val kind = (event.content as? TimelineItemContent.MsgLike)?.content?.kind
                    guard.observe(id, kind is MsgLikeKind.UnableToDecrypt,
                        (kind as? MsgLikeKind.Message)?.content?.isEdited == true, decoded?.message)
                }
            }
            return decoded
        } finally {
            event.destroy()
        }
    }

    private fun originalContent(event: org.matrix.rustcomponents.sdk.EventTimelineItem, allowEdited: Boolean = false): JSONObject? {
        // The SDK retains decrypted original JSON for remote events. Never trust an edit for a control message.
        val debug = event.lazyProvider.debugInfo()
        if (!allowEdited && debug.latestEditJson != null) return null
        return try {
            debug.originalJson?.let { JSONObject(it).optJSONObject("content") }
        } catch (_: JSONException) { null }
    }

    private fun verificationDelegate(c: Connection) = object : SessionVerificationControllerDelegate {
        override fun didReceiveVerificationRequest(details: SessionVerificationRequestDetails) {
            val peer = details.senderProfile.userId
            val request = IncomingVerification(peer, details.flowId)
            then {
                if (peer !in c.safety.policy.blocked && c.review == null && c.incoming == null && isOtherLocalUser(c, peer) &&
                    state.value.rooms.any { it.peerId == peer && it.encrypted && it.membership == MessengerMembership.Joined }
                ) {
                    c.incoming = request
                    mutableState.update { it.copy(verification = MessengerVerification(peer, MessengerVerificationStage.Incoming)) }
                }
            }
        }

        override fun didAcceptVerificationRequest() = forReview {
            c.verification.startSasVerification()
        }

        override fun didStartSasVerification() = Unit

        override fun didReceiveVerificationData(data: SessionVerificationData) {
            val symbols: List<String>
            val numbers: List<Int>
            try {
                symbols = if (data is SessionVerificationData.Emojis) data.emojis.map { it.symbol() } else emptyList()
                numbers = if (data is SessionVerificationData.Decimals) data.values.map { it.toInt() } else emptyList()
            } finally {
                data.destroy()
            }
            forReview { review ->
                val challenge = MessengerVerification(review.peer, MessengerVerificationStage.Compare, symbols, numbers)
                if (!reviewCurrent(c, review)) stopReview(c)
                else when (review.observe(challenge)) {
                    ChallengeUpdate.Display -> mutableState.update { it.copy(verification = challenge) }
                    ChallengeUpdate.Repeat -> Unit
                    ChallengeUpdate.Reject -> stopReview(c)
                }
            }
        }

        override fun didFail() = forReview { finishVerification(c, MessengerVerificationStage.Failed); refresh(c) }
        override fun didCancel() = forReview {
            if (c.verification.activeRequestIsCancelled()) {
                finishVerification(c, MessengerVerificationStage.Failed)
                refresh(c)
            }
        }
        override fun didFinish() = forReview { review ->
            val complete = review.approved && reviewCurrent(c, review)
            if (complete) {
                for ((id,channel) in c.automatic) {
                    if (id == review.roomId || channel.has(review.peer)) {
                        c.verifiedOutbound.remove(id)
                        channel.nextCheck = 0L
                    }
                }
            }
            finishVerification(c, if (complete) MessengerVerificationStage.Done else MessengerVerificationStage.Failed)
            refresh(c)
        }

        // A callback that was queued for a previous request must not act on a
        // new one, including a repeat request for the same contact.
        private fun forReview(action: suspend (MessengerVerificationReview) -> Unit) {
            val request = c.review ?: return
            then { if (c.review === request) action(request) }
        }

        private fun then(action: suspend () -> Unit) {
            scope.launch {
                gate.withLock {
                    if (connection !== c) return@withLock
                    try {
                        action()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        finishVerification(c, MessengerVerificationStage.Failed)
                    }
                }
            }
        }
    }

    private fun finishVerification(c: Connection, stage: MessengerVerificationStage) {
        val peer = c.review?.peer ?: c.incoming?.userId ?: return
        if (stage == MessengerVerificationStage.Failed && c.review?.challengeShown == true) {
            c.comparisonHolds[peer] = ContactComparison.Disagreement
            flagContact(c,peer,ContactComparison.Disagreement)
            c.automatic.values.filter { it.has(peer) }.forEach {
                if (c.automatic.remove(it.room,it)) it.close()
            }
        }
        c.review = null
        c.incoming = null
        mutableState.update { it.copy(verification = MessengerVerification(peer, stage)) }
    }

    private fun closeTimeline(keepSelectedRoomId: String? = null, filteredRooms: List<MessengerRoom>? = null) {
        val old = opened
        opened = null
        if (old != null) {
            synchronized(old) {
                old.closed = true
                mutableRestoredGuard.value = null
                old.closeOpening()
                old.expiryJob?.cancel()
                old.items.clear()
            }
            old.identityListener?.apply { cancel(); close() }
            old.typingListener?.apply { cancel(); close() }
            old.listener?.apply { cancel(); close() }
            old.timeline.close()
        }
        mutableState.update { it.copy(rooms = filteredRooms ?: it.rooms,
            selectedRoomId = keepSelectedRoomId, messages = emptyList()) }
    }

    private suspend fun disconnect() = withContext(NonCancellable) {
        val old = connection
        connection = null
        old?.sealedWorker?.cancel()
        rosterView.value = emptyList()
        rosterQueue.value = 0
        mutableAlertSync.value = AlertSyncHealth.Managed
        incomingCalls.reset()
        groupInvitations.reset()
        closeTimeline()
        if (old != null) {
            old.privateBook?.close()
            old.privateBook = null
            old.privateIncoming.clear()
            old.automatic.values.forEach { it.close() }
            old.automatic.clear()
            old.history.clear()
            old.callHistory.clear()
            synchronized(old.bundles) { old.bundles.values.forEach { it.fill(0) }; old.bundles.clear() }
            old.blockWatch?.cancel()
            old.ignoreObserver?.apply { cancel(); close() }
            old.contactMonitor.close()
            old.accountIdentityObserver?.let(::releaseIdentityObserver)
            mutableBlockSync.value = BlockSyncStatus()
            old.safety.close()
            old.pendingRecoveryKey?.close()
            old.timerCheck?.cancel()
            old.roomWatch?.cancel()
            old.historyRoomObserver?.apply { cancel(); close() }
            old.syncObserver?.apply { cancel(); close() }
            old.authObserver?.apply { cancel(); close() }
            old.setupObserver?.apply { cancel(); close() }
            old.backgroundSubscriptions.values.forEach { it.cancel(); it.close() }
            old.backgroundSubscriptions.clear()
            old.inboxRedactions.values.forEach { it.cancel(); it.close() }
            old.inboxRedactions.clear()
            old.deletionWatches.values.forEach { it.close() }
            old.deletionWatches.clear()
            runCatching { old.verification.setDelegate(null) }
            runCatching { withTimeoutOrNull(5_000) { old.sync.stop() } }
            old.verification.close()
            old.sync.close()
            old.client.close()
        }
    }

    private suspend fun <T> operation(
        failure: T,
        genericError: String,
        requiresFreshSession: Boolean = false,
        block: suspend () -> T,
    ): T =
        withContext(Dispatchers.IO) {
            gate.withLock {
                if (closed || !erasure.permitsSessionAccess()) return@withLock failure
                val savedSessionPresent = sessionStore.exists()
                mutableState.update { it.withSavedSessionPresence(savedSessionPresent) }
                // Keep the saved-session guard ahead of clearing a restore error or
                // making another email request. The existing credentials stay intact.
                if (requiresFreshSession && (connection != null || savedSessionPresent)) return@withLock failure
                mutableState.update { it.copy(busy = true, error = null) }
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (BuildConfig.DEBUG) recordSetupFailure(e)
                    val message = (e as? MessengerFailure)?.message ?: genericError
                    mutableState.update { it.withSavedSessionPresence(sessionStore.exists()).withOperationError(message) }
                    failure
                } finally {
                    mutableState.update { it.withSavedSessionPresence(sessionStore.exists()).copy(busy = false) }
                }
            }
        }

    internal fun safetyAllows(account: String, roomId: String, sender: String, eventId: String, timestamp: Long): Boolean {
        val active = connection ?: return false
        val current = state.value
        return current.userId == account && current.recovery == MessengerRecovery.Ready &&
            active.safety.policy.allows(roomId, sender, eventId, timestamp)
    }

    internal fun safetyPolicy(account: String): MessengerSafetyPolicy? =
        connection?.safety?.policy?.takeIf { state.value.userId == account && state.value.recovery == MessengerRecovery.Ready }

    private fun safetySession(account: String) = requireConnection().also {
        if (it.client.userId() != account) fail("The signed-in account changed.")
    }

    private fun applyBlocks(c: Connection, next: MessengerSafetyPolicy) {
        val old = c.safety.policy
        if (old == next) return
        c.safety.save(next)
        if (old.blocked != next.blocked || old.blockedGroups != next.blockedGroups)
            c.sealedHistory.values.forEach { it.prune(next) }
        if (old.blocked != next.blocked) c.privateBook?.applyBlocks(next.blocked)
        rosterView.value = rosterView.value.filter { g -> g.creator !in next.blocked && g.members.none(next.blocked::contains) }
        mutableBlockSync.update { it.copy(revision = it.revision + 1) }
        if (old.blocked == next.blocked && old.blockedGroups == next.blockedGroups) return
        c.contactMonitor.block(next.blocked, next.blockedGroups)
        val rooms = state.value.rooms.mapNotNull(next::visibleRoom)
        val selected = rooms.firstOrNull { it.id == state.value.selectedRoomId }
        // These rooms may already have been masked by a previous block. Only a new SDK
        // snapshot can restore access. Keep the visible group selected while paused so
        // refresh() can attach a fresh timeline after the final block is removed.
        // A blocked room or direct contact disappears from rooms and loses selection.
        if (selected == null || (selected.isGroup && !selected.canReadHistory)) {
            closeTimeline(selected?.id, filteredRooms = rooms)
        }
        incomingCalls.retainOnly(rooms)
        groupInvitations.retainOnly(rooms)
        if (c.review?.peer in next.blocked || c.incoming?.userId in next.blocked) {
            c.review = null
            c.incoming = null
            mutableState.update { it.copy(verification = null) }
        }
        mutableState.update { it.copy(rooms = rooms) }
        cancelSafetyPreview()
        // Refilter any former members' messages even if the current group roster did not change.
        opened?.let { slot ->
            synchronized(slot) {
                if (!slot.closed) {
                    val filtered = visibleMessages(slot)
                    mutableState.update { if (it.selectedRoomId == slot.room.id) it.copy(messages = filtered) else it }
                }
            }
        }
    }

    private fun initialBlocksReady(c: Connection): Boolean {
        if (c.blocksReady) return true
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < c.nextBlockRead) return false
        c.nextBlockRead = now + 15_000
        val previous = c.safety.policy
        try {
            val saved = MessengerSafetyHttp(auth, c.client.session()).blocks().load(previous.accountBlocks)
            applyBlocks(c, previous.copy(accountBlocks = saved))
            mutableBlockSync.update { it.copy(current = true) }
            c.blocksReady = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            // An offline restore can use the last encrypted snapshot, never a fabricated empty list.
            mutableBlockSync.update { it.copy(current = false) }
            c.blocksReady = previous.accountBlocks != null
        }
        return c.blocksReady
    }

    // A slow homeserver must not hold the messaging mutex during routine account-data refresh.
    private suspend fun pollAccountBlocks(c: Connection) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < c.nextBlockRead) return
        val (api, cached, revision) = gate.withLock {
            if (closed || connection !== c || !c.blocksReady || !erasure.permitsSessionAccess() ||
                state.value.recovery != MessengerRecovery.Ready || state.value.connection != MessengerConnection.Synced ||
                now < c.nextBlockRead) return
            c.nextBlockRead = now + 30_000L
            Triple(MessengerSafetyHttp(auth, c.client.session()).blocks(), c.safety.policy.accountBlocks, c.blockRevision)
        }
        val server = try { api.load(cached) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        gate.withLock {
            if (closed || connection !== c || revision != c.blockRevision || !erasure.permitsSessionAccess() ||
                state.value.recovery != MessengerRecovery.Ready) return
            try {
                if (server != null) applyBlocks(c, c.safety.policy.copy(accountBlocks = server))
                mutableBlockSync.update { it.copy(current = server != null) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableBlockSync.update { it.copy(current = false) } }
        }
    }

    internal suspend fun refreshBlocks(account: String): Boolean =
        operation(false, "Could not refresh account blocks. Saved blocks remain in effect.") {
            val c = safetySession(account)
            c.blockRevision++
            mutableBlockSync.update { it.copy(current = false) }
            val next = MessengerSafetyHttp(auth, c.client.session()).blocks().load(c.safety.policy.accountBlocks)
            applyBlocks(c, c.safety.policy.copy(accountBlocks = next))
            mutableBlockSync.update { it.copy(current = true) }
            refresh(c)
            true
        }

    internal suspend fun changeBlock(account: String, id: String, group: Boolean, block: Boolean,
        accountWide: Boolean = false): Boolean = operation(false, "Could not save your block list.") {
        val c = safetySession(account)
        val previous = c.safety.policy
        if (group) {
            if (block && id !in previous.blockedGroups && state.value.rooms.none { it.id == id && it.isGroup })
                return@operation false
        } else if (!isOtherLocalUser(c, id)) return@operation false
        if (accountWide) {
            val list = if (group) BlockList.Groups else BlockList.Contacts
            // Apply on this phone first so a slow update cannot leave an active call connected.
            if (block) applyBlocks(c, previous.phoneBlock(id, group, true))
            c.blockRevision++
            c.nextBlockRead = 0L
            try {
                val api = MessengerSafetyHttp(auth, c.client.session()).blocks()
                val saved = api.change(checkNotNull(previous.accountBlocks), list, id, block)
                // Remove a phone rule only when the user explicitly moved it to the account.
                val next = previous.copy(accountBlocks = saved)
                applyBlocks(c, if (block) next.phoneBlock(id, group, false) else next)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                mutableBlockSync.update { it.copy(current = false) }
                if (block) fail("Blocked on this phone. Account sync was not confirmed. Check Blocks and devices.")
                fail("Account unblock could not be confirmed. Refresh your blocks before retrying.")
            }
        } else applyBlocks(c, previous.phoneBlock(id, group, block))
        // The local rule is durable even if the SDK cannot refresh while offline.
        try { refresh(c) } catch (e: CancellationException) { throw e } catch (_: ClientException) { }
        true
    }

    private fun retractionDelay(slot: OpenTimeline, account: String, id: String): Long? = synchronized(slot) {
        val screen = state.value
        if (slot.closed || screen.userId != account || screen.selectedRoomId != slot.room.id ||
            screen.recovery != MessengerRecovery.Ready) return@synchronized null
        val selected = screen.messages.firstOrNull { it.id == id }
        val server = slot.items.firstOrNull { it?.message?.id == id && it.fromServer && it.visible }?.message
        if (server != null && !safetyAllows(account, slot.room.id, server.sender, id, server.timestampMillis))
            return@synchronized null
        retractionWait(account, id, selected, server, System.currentTimeMillis())
    }

    // Ordinarily there is one personal room. Two phones can create separate copies before
    // they sync. Keep a small, deterministic set of observers and never use a namesake.
    private suspend fun updateLinkedDeletions(c: Connection, rooms: List<MessengerRoom>) {
        val personal = rooms.filter { it.privateNotesForDeletion() }.sortedBy { it.id }.take(4).associateBy { it.id }
        for (id in c.deletionWatches.keys - personal.keys) c.deletionWatches.remove(id)?.close()
        if (personal.isEmpty() || android.os.SystemClock.elapsedRealtime() < c.retryDeletionsAt) return
        val account = c.client.userId()
        for (id in personal.keys - c.deletionWatches.keys) {
            try {
                requireRoom(c, id).use { room ->
                    c.deletionWatches[id] = LinkedDeletionWatch.start(room, personal.getValue(id), account) { batch ->
                        scope.launch { applyLinkedDeletions(c, id, account, batch) }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                c.retryDeletionsAt = android.os.SystemClock.elapsedRealtime() + 30_000L
            }
        }
    }

    private suspend fun applyLinkedDeletions(c: Connection, id: String, account: String, batch: Set<LinkedChange>) =
        gate.withLock {
            if (closed || connection !== c || !c.recoveryConfirmed || !erasure.permitsSessionAccess() ||
                state.value.recovery != MessengerRecovery.Ready || state.value.userId != account ||
                id !in c.deletionWatches) return@withLock
            try {
                val old = c.safety.policy
                val accepted = batch.filterTo(linkedSetOf()) { change ->
                    change !is LinkedClear || acceptsLinkedClear(change)
                }
                val next = old.withLinkedDeletions(accepted)
                if (next === old) return@withLock
                val source = c.client.getRoom(id)?.use { roomSnapshot(c, it) }
                if (source?.privateNotesForDeletion() != true || !erasure.permitsSessionAccess()) return@withLock
                saveTimelinePolicy(c, next, opened?.takeIf {
                    old.hidden[it.room.id] != next.hidden[it.room.id] ||
                        old.clearedThrough[it.room.id] != next.clearedThrough[it.room.id]
                })
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                mutableState.update { it.copy(error = "Could not apply a linked deletion. Check this phone’s storage and reopen Messenger.") }
            }
        }

    private fun acceptsLinkedClear(clear: LinkedClear): Boolean {
        if (state.value.rooms.none { it.id == clear.room && it.encrypted && it.membership == MessengerMembership.Joined })
            return false
        // A newly linked device may have no keys for the older part of a chat.
        // Check any locally available server row without fetching hidden history.
        val slot = opened?.takeIf { it.room.id == clear.room } ?: return true
        return synchronized(slot) {
            slot.items.none { it != null && it.fromServer && it.message.id == clear.event &&
                (!it.visible || it.message.timestampMillis != clear.through || !it.message.mayHideOnLinkedDevices()) }
        }
    }

    private fun saveTimelinePolicy(c: Connection, next: MessengerSafetyPolicy, slot: OpenTimeline?) {
        val previous = c.safety.policy
        c.safety.save(next)
        for (room in next.clearedThrough.keys + next.hidden.keys + next.sharedTimers.keys) {
            if (previous.clearedThrough[room] != next.clearedThrough[room] || previous.hidden[room] != next.hidden[room] ||
                previous.sharedTimers[room] != next.sharedTimers[room]) archive(c,room).prune(next)
        }
        for ((room,through) in next.clearedThrough) {
            if ((previous.clearedThrough[room] ?: 0L) >= through) continue
            receipts(c,room).clear(through)
            c.automatic[room]?.change { all -> all.values.forEach { it.forgetThrough(through) } }
        }
        for ((room,ids) in next.hidden) for (id in ids - previous.hidden[room].orEmpty()) {
            receipts(c,room).remove(id)
            c.automatic[room]?.change { all -> all.values.forEach { it.forget(id) } }
        }
        // Invalidate restored copies as well, even when the event is not on the live page.
        mutableBlockSync.update { it.copy(revision = it.revision + 1) }
        if (slot != null) synchronized(slot) {
            if (!slot.closed) {
                val rendered = visibleMessages(slot)
                mutableState.update { if (it.selectedRoomId == slot.room.id) it.copy(messages = rendered) else it }
            }
        }
        // Order invalidation after any notification using the preceding policy.
        if (primarySession) synchronized(chatPrivacy) { cancelSafetyPreview() }
    }

    private fun currentLinkedClear(slot: OpenTimeline, clear: LinkedClear): Boolean = synchronized(slot) {
        val current = state.value
        !slot.closed && current.selectedRoomId == slot.room.id && clear.room == slot.room.id &&
            clear.through <= System.currentTimeMillis() + 30_000L &&
            LinkedClear.selected(slot.room.id, current.messages) == clear && slot.items.any {
                it != null && it.visible && it.fromServer && it.message.id == clear.event &&
                    it.message.timestampMillis == clear.through && it.message.mayHideOnLinkedDevices()
            }
    }

    private suspend fun requestLinkedDeletion(c: Connection, slot: OpenTimeline, target: MessengerMessage?, clear: LinkedClear?) {
        if (!c.recoveryConfirmed ||
            state.value.connection != MessengerConnection.Synced) fail("Reconnect before requesting a linked deletion.")
        val change = if (target != null) {
            if (clear != null || !target.mayHideOnLinkedDevices()) fail("Choose a delivered message.")
            LinkedDeletion(slot.room.id, target.id)
        } else {
            if (clear == null || !currentLinkedClear(slot, clear))
                fail("The chat changed or is still syncing. Reopen Clear chat and check the latest message.")
            clear
        }
        val notesId = ensurePersonalNotes(c)
        val account = c.client.userId()
        requireRoom(c, notesId).use { room ->
            val notes = roomSnapshot(c, room)?.takeIf { it.privateNotesForDeletion() && it.id in c.deletionWatches }
                ?: fail("Private notes are unavailable. Keep this deletion on this phone or try again later.")
            checkCanSendTo(c, notes, requireJoinedPeer = false)
            val current = state.value
            if (opened !== slot || current.selectedRoomId != slot.room.id || current.userId != account ||
                current.connection != MessengerConnection.Synced || current.recovery != MessengerRecovery.Ready ||
                !erasure.permitsSessionAccess() || (target != null && current.messages.none {
                    it.id == target.id && it.sender == target.sender && it.mayHideOnLinkedDevices()
                }) || (clear != null && !currentLinkedClear(slot, clear)))
                fail("The chat changed. Check the latest message before trying again.")
            val notice = change.notice(account, notes)
            room.sendRaw("m.room.message", notice.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
        }
    }

    internal suspend fun removeMessage(account: String, roomId: String, eventId: String?, everyone: Boolean,
        linked: Boolean = false, clear: LinkedClear? = null): Boolean {
        // Passing a missing message ID cannot turn a single-message request into a range.
        if (clear != null && (!linked || eventId != null || clear.room != roomId)) return false
        if (linked && (everyone || (eventId == null && clear == null))) return false
        val request = if (everyone) {
            val id = eventId ?: return false
            gate.withLock {
                opened?.takeIf { it.room.id == roomId && retractionDelay(it, account, id) != null }
            } ?: return false
        } else null
        // Use monotonic time for the wait budget. Keep the network write outside
        // any timeout and only retry a preflight, never an attempted redaction.
        val started = android.os.SystemClock.elapsedRealtime()
        while (true) {
            if (request != null && eventId != null) {
                val pause = retractionDelay(request, account, eventId)
                if (pause != null && pause > 0L && android.os.SystemClock.elapsedRealtime() - started < 32_000L) {
                    delay(pause)
                    continue
                }
            }
            var retryPreflight = false
            val done = operation(false, "Deletion could not be confirmed. Reopen the chat before retrying.") {
                val c = safetySession(account)
                val slot = opened?.takeIf { it.room.id == roomId } ?: return@operation false
                val visible = state.value.messages
                val target = eventId?.let { id -> visible.firstOrNull { it.id == id } ?: return@operation false }
                if (everyone) {
                    if (slot !== request || target == null) return@operation false
                    // A sync update or a wall-clock correction can arrive between
                    // the first check and the operation lock. Recheck both rows.
                    requireRoom(c, roomId).use { room ->
                        val pause = retractionDelay(slot, account, target.id)
                            ?: fail("Only your own messages sent within 24 hours can be removed for everyone.")
                        if (pause > 0L) {
                            if (android.os.SystemClock.elapsedRealtime() - started >= 32_000L)
                                fail("Wait for the message to sync, then try again in this chat.")
                            retryPreflight = true
                            return@operation false
                        }
                        if (target.sealedDelivery) {
                            room.sendProtected(c,sealedRemoval(target.id).toString(),
                                RequestConfigOverride(retryLimit=0uL,timeout=null))
                        } else room.redact(target.id, null)
                    }
                }
                if (linked) requestLinkedDeletion(c, slot, target, clear)
                val policy = c.safety.policy
                val next = if (target == null) {
                    if (visible.any { it.delivery == MessengerDelivery.Queued || it.delivery == MessengerDelivery.Failed }) {
                        fail("Resolve unsent messages before clearing this conversation.")
                    }
                    val through = clear?.through ?: visible.maxOfOrNull { it.timestampMillis } ?: return@operation false
                    policy.clear(roomId, through)
                } else {
                    if (target.delivery !in setOf(MessengerDelivery.Sent, MessengerDelivery.Received)) return@operation false
                    policy.hide(roomId, target.id)
                }
                saveTimelinePolicy(c, next, slot)
                true
            }
            if (!retryPreflight) return done
        }
    }

    private fun cancelSafetyPreview() {
        if (primarySession) appContext.getSystemService(android.app.NotificationManager::class.java)
            ?.cancel(MessengerBackgroundSyncService.INCOMING_MESSAGE_NOTIFICATION_ID)
    }

    internal suspend fun reportSafety(account: String, roomId: String, eventId: String?, reason: SafetyReport): Boolean =
        operation(false, "The server could not accept your report.") {
            val c = safetySession(account)
            if (state.value.selectedRoomId != roomId) return@operation false
            requireRoom(c, roomId).use { room ->
                if (eventId == null) {
                    if (!c.client.isReportRoomApiSupported()) fail("Reporting a chat is unavailable here. You can report a specific message.")
                    room.reportRoom(reason.label)
                } else {
                    if (state.value.messages.none { it.id == eventId && !it.own && it.delivery == MessengerDelivery.Received }) return@operation false
                    if (eventId.startsWith("\$sealed-"))
                        fail("This message has no server event. Use Chat safety to report the conversation instead.")
                    room.reportContent(eventId, reason.label)
                }
            }
            true
        }

    internal suspend fun safetyDevices(account: String): List<SafetyDevice>? =
        operation(null, "Could not retrieve your linked devices.") {
            MessengerSafetyHttp(auth, safetySession(account).client.session()).list()
        }

    internal suspend fun requestSafetyRemoval(account: String, device: String, email: String): String? =
        operation(null, "Check the account email and your connection.") {
            MessengerSafetyHttp(auth, safetySession(account).client.session()).requestRemoval(device, email.trim())
        }

    internal suspend fun confirmSafetyRemoval(account: String, device: String, challenge: String, code: String): Boolean =
        operation(false, "Sign-out could not be confirmed. Refresh your linked devices.") {
            MessengerSafetyHttp(auth, safetySession(account).client.session()).revoke(device, challenge, code)
            true
        }

    private fun requireSessionConnection(): Connection = connection ?: fail("Sign in to the messaging service first.")

    private fun requireConnection(): Connection {
        val c = requireSessionConnection()
        if (state.value.recovery != MessengerRecovery.Ready) fail("Finish recovery before using messages.")
        return c
    }

    private fun requireRoom(c: Connection, roomId: String): Room =
        c.client.getRoom(roomId) ?: fail("This conversation has not synced yet.")

    private fun isOtherLocalUser(c: Connection, id: String): Boolean =
        matrixUserId(id) == id && id != c.client.userId() &&
            id.substringAfter(':') == c.client.userIdServerName()

    private fun fail(message: String): Nothing = throw MessengerFailure(message)

    private data class Challenge(val baseUrl: String, val id: String, val email: String)
    private data class IncomingVerification(val userId: String, val flowId: String)

    private class OwnLabelEdit(val before: String, val reference: String?,
        val deadline: Long = android.os.SystemClock.elapsedRealtime() + 30_000L)

    private class Connection(
        val client: Client,
        val sync: SyncService,
        val verification: SessionVerificationController,
        val storeId: String,
        var recoveryConfirmed: Boolean,
        val safety: MessengerSafetyStore,
        val conversationStart: Long,
    ) {
        @Volatile var keyLogConflict = false
        var sealedWorker: Job? = null
        var keyView: TransparencySnapshot? = null
        var keyViewUntil = 0L
        @Volatile var inboxMarks: InboxMarks? = null
        var privateBook: PrivateRosterBook? = null
        val privateIncoming = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val privateReaders = kotlinx.coroutines.sync.Semaphore(3)
        val privateSending = java.util.concurrent.atomic.AtomicBoolean(false)
        val automatic = java.util.concurrent.ConcurrentHashMap<String,AutomaticChannels>()
        val firstContacts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        // Written under the repository gate. On a new process, rotate on the
        // first verified send, even if verification completed before restart.
        val verifiedOutbound = mutableMapOf<String,Set<String>>()
        val history = java.util.concurrent.ConcurrentHashMap<String,AutomaticHistoryReceipts>()
        val sealedHistory = java.util.concurrent.ConcurrentHashMap<String,SealedArchive>()
        val pendingOwnLabel = mutableMapOf<String,OwnLabelEdit>()
        val bundles = linkedMapOf<String,ByteArray>()
        val bundleGate = Mutex()
        val loadingBundles = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val callHistory = MessengerCallHistory()
        val currentRooms = mutableSetOf<String>()
        var pendingNotesId: String? = null
        var pendingRecoveryKey: SecretStorageKey? = null
        val backgroundSubscriptions = mutableMapOf<String, TaskHandle>()
        val inboxRedactions = mutableMapOf<String, TaskHandle>()
        val deletionWatches = mutableMapOf<String, LinkedDeletionWatch>()
        var retryDeletionsAt = 0L
        val deliveries = DeviceDeliveryQueue()
        val groupDeliveries = DeviceDeliveryQueue(groupQueue = true)
        val profiles = GroupProfileSync()
        val labels = GroupLabelCache()
        val conferenceSession = Any()
        val timerRefreshes = mutableMapOf<Pair<String, String>, SharedTextTimer>()
        val checkedTimers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val unavailableTimers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val timerRetryAt = mutableMapOf<String, Long>()
        val timerReplay = mutableMapOf<String, SharedTimerReplay>()
        val timerReconnect = java.util.concurrent.atomic.AtomicBoolean(false)
        var timerEpoch = Any()
        var timerCheck: Job? = null
        val timerCreators = mutableSetOf<String>()
        var pendingNames: Map<String, String>? = null
        var accountIdentityObserver: TaskHandle? = null
        var retryAccountObserverAt = 0L
        val accountIdentity = AccountIdentityCheck()
        val contactMonitor = ContactIdentityMonitor<TaskHandle>(::releaseIdentityObserver)
        var comparisons: ComparedContactCodes? = null
        val comparisonHolds = mutableMapOf<String, ContactComparison>()
        var comparisonRetryAt = 0L
        var comparisonWriteRetryAt = 0L
        val notifiedEvents = linkedSetOf<String>()
        val groupCallOrigins = linkedMapOf<String, GroupCallOrigin>()
        var syncedRoomIds: Set<String>? = null
        @Volatile var syncState = SyncServiceState.IDLE
        @Volatile var authRejected = false
        var authObserver: TaskHandle? = null
        var syncObserver: TaskHandle? = null
        var historyRoomObserver: TaskHandle? = null
        val historyRoomsReady = MutableStateFlow(false)
        var setupObserver: TaskHandle? = null
        var ignoreObserver: TaskHandle? = null
        var blockWatch: Job? = null
        var blocksReady = false
        @Volatile var nextBlockRead = 0L
        var blockRevision = 0L
        var roomWatch: Job? = null
        @Volatile var review: MessengerVerificationReview? = null
        var incoming: IncomingVerification? = null
    }

    // Keep the file key in the selected timeline. UI state contains only displayable metadata.
    private data class GroupCallOrigin(val roomId: String, val sender: String, val deviceId: String)
    private class TimelineEntry(
        var message: MessengerMessage,
        val file: MatrixMediaFile? = null,
        val ticket: ViewOnceTicket? = null,
        val deliveryTargets: Set<String>? = null,
        val reaction: PrivateReaction? = null,
        val ballot: MessengerPollVote? = null,
        val groupCall: MessengerGroupCallEvent? = null,
        val pin: MessagePin? = null,
        val pollEnd: String? = null,
        val threadPost: PrivateThreadPost? = null,
        val protectedPacket: ProtectedPacket? = null,
        val editOf: String? = null,
    ) {
        var fromServer = false
        val visible get() = editOf == null && deliveryTargets == null && reaction == null && ballot == null && pin == null && pollEnd == null
    }
    private class PrivateReaction(val target: String, val emoji: String, val active: Boolean)

    private class OpenTimeline(
        val room: MessengerRoom,
        val ownUserId: String,
        val timeline: Timeline,
        val groupCallOrigins: Map<String, GroupCallOrigin>,
        val receipts: ViewOnceReceipts,
    ) {
        val openedHere = mutableSetOf<String>()
        val deliveryAudience = room.groupDeliveryAudience(ownUserId)
        val pollVoters = eligiblePollVoters(room)
        fun matches(current: MessengerRoom) = sameRoomRoster(room, current)

        var historyScan = false
        var collectThreads = false
        var collectProtected = false
        var historyKeys: HistoryKeyWait? = null
        var historyObserver: ((String) -> Unit)? = null
        var restoredGuard: RestoredCopyGuard? = null
        fun historyReady(expectsEvents: Boolean) =
            historyKeys?.ready(expectsEvents, items.isNotEmpty()) ?: (!expectsEvents || items.isNotEmpty())
        @Volatile var historyRevision = 0L
        @Volatile var historyFailed = false
        var visibleLimit = MAX_VISIBLE_MESSAGES
        var reachedStart = false
        var expiryJob: Job? = null
        var nextExpiry: Long? = null
        var activeOpening: OpenedLocalText? = null
        var openingMarker: TimelineEntry? = null
        fun closeOpening() {
            activeOpening?.close()
            activeOpening = null
            openingMarker = null
        }
        var identityListener: TaskHandle? = null
        var typingListener: TaskHandle? = null
        @Volatile var typingUsers: Set<String> = emptySet()
        @Volatile var typingUntil = 0L

        var listener: TaskHandle? = null
        var closed = false
        val items = mutableListOf<TimelineEntry?>()
        var appended = 0

        // Call while holding this timeline's lock, through the durable preference write.
        fun newestVisibleIncoming(): Long = items.asSequence().filterNotNull().filter { it.visible && !it.message.own }
            .maxOfOrNull { it.message.timestampMillis } ?: 0L

        val pendingDecryptionSessions = linkedSetOf<String>()
        val retriedDecryptionSessions = mutableSetOf<String>()
    }

    private companion object {
        const val E2EE_SETUP_TIMEOUT_MS = 20_000L
        const val RECOVERY_TIMEOUT_MS = 30_000L
        const val MAX_NOTIFIED_EVENTS = 256
        val GROUP_CALL_FALLBACKS = setOf("Group voice call invitation", "Group video call invitation", "Group call accepted")
        const val REACTION_FIELD = "com.vellivex.reaction"
        const val REACTION_FALLBACK = "Reacted to a message"
        const val MAX_TEXT_BYTES = 4_096
        const val MAX_VISIBLE_MESSAGES = INBOX_RECENT_MESSAGES

        fun sameRoomRoster(room: MessengerRoom, current: MessengerRoom): Boolean = current.id == room.id &&
            current.membership == MessengerMembership.Joined && current.encrypted && current.isGroup == room.isGroup && current.selfNotes == room.selfNotes &&
            current.peerId == room.peerId && (!current.isGroup || (current.canReadHistory && current.members == room.members))
    }
}

internal fun canRenderStrictTimelineText(isRemote: Boolean, shield: ShieldState?): Boolean =
    !isRemote || shield == ShieldState.None
