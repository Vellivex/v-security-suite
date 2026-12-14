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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.BackupState
import org.matrix.rustcomponents.sdk.BackupSteadyStateListener
import org.matrix.rustcomponents.sdk.BackupUploadState
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.CreateRoomParameters
import org.matrix.rustcomponents.sdk.EnableRecoveryProgress
import org.matrix.rustcomponents.sdk.EnableRecoveryProgressListener
import org.matrix.rustcomponents.sdk.EncryptedMessage
import org.matrix.rustcomponents.sdk.Encryption
import org.matrix.rustcomponents.sdk.ErrorKind
import org.matrix.rustcomponents.sdk.EventOrTransactionId
import org.matrix.rustcomponents.sdk.EventSendState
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
import org.matrix.rustcomponents.sdk.TextMessageContent
import org.matrix.rustcomponents.sdk.Timeline
import org.matrix.rustcomponents.sdk.TimelineDiff
import org.matrix.rustcomponents.sdk.TimelineItem
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.TimelineListener
import org.matrix.rustcomponents.sdk.VerificationState
import uniffi.matrix_sdk.BackupDownloadStrategy
import uniffi.matrix_sdk_base.EncryptionState
import uniffi.matrix_sdk_crypto.CollectStrategy
import uniffi.matrix_sdk_crypto.DecryptionSettings
import uniffi.matrix_sdk_crypto.TrustRequirement
import uniffi.matrix_sdk_crypto.UtdCause
import uniffi.ruma_events.StateEventType
import uniffi.ruma_events.MessageLikeEventType

// The SDK retries the same encrypted event with its original Matrix transaction ID.
private const val MEDIA_EVENT_RETRY_LIMIT = 3uL

internal data class VerifiedMessageEvent(val id: String, val roomId: String, val preview: String? = null)

class MatrixRepository internal constructor(
    context: Context,
    private val sessionNamespace: String,
    private val newSdkClientBuilder: () -> ClientBuilder,
) {
    // The upgrade fixture uses the original constructor while the preceding APK is still installed.
    constructor(context: Context, sessionNamespace: String = "default") :
        this(context, sessionNamespace, { ClientBuilder() })

    private val appContext = context.applicationContext
    private val primarySession = sessionNamespace == "default"
    private val mediaTransfers = Mutex()
    private val auth = MessengerEmailAuth(context.applicationContext)
    private val sessionStore = MessengerSessionStore(context.applicationContext, sessionNamespace)
    private val erasure = MessengerErasure(context.applicationContext, sessionNamespace)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private val mutableState = MutableStateFlow(MessengerState(hasSavedSession = sessionStore.exists()))
    val state: StateFlow<MessengerState> = mutableState.asStateFlow()
    private val mutableBackgroundMessageEvents =
        MutableSharedFlow<VerifiedMessageEvent>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** In-process routing only. Neither identifier is included in an Android notification. */
    internal val backgroundMessageEvents: SharedFlow<VerifiedMessageEvent> = mutableBackgroundMessageEvents.asSharedFlow()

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

    private val incomingCalls = MessengerIncomingCalls(scope, { invite ->
        MessengerCallRelay(appContext, invite.callee, sessionNamespace).isRinging(invite.callId)
    })
    internal val incomingCall: StateFlow<MessengerCallInvite?> = incomingCalls.incoming
    internal fun consumeIncomingCall(callId: String): Boolean = incomingCalls.take(callId) != null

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

    private var connection: Connection? = null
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

    suspend fun createDirectMessage(userId: String): String? =
        operation(null, "Could not create the encrypted invitation.") {
            val c = requireConnection()
            val peer = matrixUserId(userId)?.takeIf { isOtherLocalUser(c, it) }
                ?: fail("Enter another account ID on this messaging service.")
            c.client.getDmRoom(peer)?.use { prior ->
                if (roomSnapshot(c, prior)?.let { !it.isGroup && it.encrypted && it.peerId == peer } == true) {
                    refresh(c)
                    return@operation prior.id()
                }
            }
            val id = createPrivateRoom(c, null, listOf(peer))
            refresh(c)
            id
        }

    suspend fun createGroup(name: String, invitees: List<String>): String? =
        operation(null, "Could not create the encrypted group.") {
            val c = requireConnection()
            val title = normalizedGroupName(name) ?: fail("Enter a group name of up to $GROUP_MAX_NAME_LENGTH characters.")
            if (!validGroupInvitees(c.client.userId(), invitees)) {
                fail("Choose between 2 and ${GROUP_MAX_MEMBERS - 1} different verified contacts.")
            }
            for (id in invitees) requireVerifiedContact(c, id)
            val id = createPrivateRoom(c, title, invitees)
            refresh(c)
            id
        }

    private suspend fun createPrivateRoom(c: Connection, groupName: String?, peers: List<String>): String {
        val conference = if (groupName == null) false else try {
            discoverConference(c, auth.checkedBaseUrl(c.client.session().homeserverUrl)) != null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { false }
        return c.client.createRoom(CreateRoomParameters(
            name = groupName,
            isEncrypted = true,
            isDirect = groupName == null,
            visibility = RoomVisibility.Private,
            preset = RoomPreset.PRIVATE_CHAT,
            invite = peers,
            // Omit a creator override, retaining the homeserver's room-version-specific defaults.
            powerLevelContentOverride = PowerLevels(
                usersDefault = null, eventsDefault = null, stateDefault = 100,
                ban = null, kick = null, redact = null, invite = 100, notifications = null,
                users = emptyMap(), events = if (conference) mapOf(CONFERENCE_MEMBER_EVENT to 0) else emptyMap(),
            ),
            joinRuleOverride = JoinRule.Invite,
            historyVisibilityOverride = RoomHistoryVisibility.Joined,
        ))
    }

    private suspend fun requireVerifiedContact(c: Connection, id: String) {
        val contact = state.value.rooms.firstOrNull {
            it.peerId == id && !it.isGroup && it.membership == MessengerMembership.Joined && it.encrypted
        }
        if (contact == null || !isOtherLocalUser(c, id) || !isVerifiedIdentity(c, id)) {
            fail("Choose a verified direct contact on this messaging service.")
        }
    }

    suspend fun inviteGroupMember(roomId: String, userId: String): Boolean =
        operation(false, "Could not invite that contact to the group.") {
            val c = requireConnection()
            requireVerifiedContact(c, userId)
            requireRoom(c, roomId).use { room ->
                val info = roomSnapshot(c, room)
                if (info?.canInvite != true || !info.isGroup || info.members.any { it.userId == userId } ||
                    room.latestEncryptionState() != EncryptionState.ENCRYPTED) {
                    fail("Open a group you created with space for another verified contact.")
                }
                room.inviteUserById(userId)
            }
            refresh(c)
            true
        }

    suspend fun leaveGroup(roomId: String): Boolean = operation(false, "Could not leave this group.") {
        val c = requireConnection()
        requireRoom(c, roomId).use { room ->
            if (roomSnapshot(c, room)?.isGroup != true) fail("Choose a group invitation or joined group.")
            room.leave()
        }
        if (state.value.selectedRoomId == roomId) closeTimeline()
        refresh(c)
        true
    }

    suspend fun setConversationPinned(roomId: String, pinned: Boolean): Boolean =
        operation(false, "Could not update the pinned conversation. Check your connection and try again.") {
            val c = requireConnection()
            requireRoom(c, roomId).use { room ->
                if (roomSnapshot(c, room)?.membership != MessengerMembership.Joined) {
                    fail("Open a joined conversation to pin it.")
                }
                room.setIsFavourite(pinned, null)
            }
            refresh(c)
            true
        }

    suspend fun declineInvitation(roomId: String): Boolean = operation(false, "Could not decline this invitation.") {
        val c = requireConnection()
        requireRoom(c, roomId).use { room ->
            if (roomSnapshot(c, room)?.membership != MessengerMembership.Invited) {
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
            if (invite.members.none { it.membership == MessengerMembership.Joined && it.verified }) {
                fail("Verify the person who invited you in a direct conversation first.")
            }
        } else {
            preparePeerIdentity(c, requireNotNull(invite.peerId))
        }
        requireRoom(c, roomId).use { it.join() }
        closeTimeline()
        mutableState.update { it.copy(selectedRoomId = roomId) }
        refresh(c)
        true
    }

    suspend fun openRoom(roomId: String): Boolean = operation(false, "Could not open the conversation.") {
        val c = requireConnection()
        val room = requireRoom(c, roomId)
        room.use {
            val info = roomSnapshot(c, it) ?: fail("This conversation is unavailable on this service.")
            if (!info.encrypted) fail("This conversation is not confirmed encrypted.")
            val joined = info.membership == MessengerMembership.Joined
            if (joined && !info.isGroup) preparePeerIdentity(c, requireNotNull(info.peerId))
            updateSdkRoomSubscriptions(c, state.value.rooms, info.id.takeIf { joined })
            closeTimeline()
            mutableState.update { s -> s.copy(selectedRoomId = roomId, messages = emptyList()) }
            if (joined && (!info.isGroup || info.canReadHistory)) attachTimeline(c, it, info)
        }
        true
    }

    suspend fun closeRoom(): Unit = operation(Unit, "Could not close the conversation.") {
        closeTimeline()
        connection?.let { updateSdkRoomSubscriptions(it, state.value.rooms) }
    }

    suspend fun sendMessage(text: String): Boolean =
        operation(false, "Could not queue that message. Check the conversation and connection.") {
            val c = requireConnection()
            val selected = opened ?: fail("Open a conversation first.")
            if (text.isBlank() || !fitsTextOrCipherPackage(text)) {
                fail("Enter a message of at most 4,096 UTF-8 bytes.")
            }
            // Re-check the SDK's authoritative room and identity state at the send boundary.
            checkCanSend(c, selected)
            if (selected.room.isGroup) {
                // Validate and send together. The ordinary timeline queue may retry after the roster changes.
                if (state.value.connection != MessengerConnection.Synced) fail("Connect before sending a group message.")
                val content = JSONObject().put("msgtype", "m.text").put("body", text)
                requireRoom(c, selected.room.id).use {
                    it.sendRaw("m.room.message", content.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
                }
                return@operation true
            }
            val content = selected.timeline.createMessageContent(MessageType.Text(TextMessageContent(text, null)))
                ?: fail("Could not prepare the text message.")
            content.use { message -> selected.timeline.send(message).use { } }
            true
        }

    internal suspend fun sendLocation(account: String, audience: MessengerRoom, fix: MessengerLocationFix): String? =
        operation(null, "Could not share this location.") {
            val c = requireConnection()
            val slot = opened?.takeIf { it.ownUserId == account && it.room.sameLocationAudience(audience) }
                ?: fail("The recipients changed. Open the conversation and confirm again.")
            if (state.value.connection != MessengerConnection.Synced) fail("Connect before sharing a location.")
            checkCanSend(c, slot, requireJoinedPeer = true)
            if (!appContext.permitsLocationFix(fix)) fail("Check Android location permission and find your location again.")
            if (!fix.fresh(android.os.SystemClock.elapsedRealtime())) fail("Find a recent location before sharing.")
            requireRoom(c, audience.id).use { room ->
                room.sendRaw("m.room.message", fix.point.content().toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
            }
        }

    suspend fun sendReply(roomId: String, messageId: String, text: String): Boolean =
        operation(false, "Could not send this reply.") {
            if (text.isBlank() || !fitsTextOrCipherPackage(text)) fail("Choose a short reply or valid V Cipher package.")
            val relation = JSONObject().put("m.in_reply_to", JSONObject().put("event_id", messageId))
            sendRelatedContent(roomId, messageId, JSONObject().put("msgtype", "m.text").put("body", text)
                .put("m.relates_to", relation))
            true
        }

    internal suspend fun sendTimedText(roomId: String, text: String, expiry: ChatExpiry, replyTo: String? = null): Boolean =
        operation(false, "Could not send this disappearing message.") {
            if (text.isBlank() || text.encodeToByteArray().size > MAX_TEXT_BYTES) fail("Enter a message of at most 4,096 UTF-8 bytes.")
            val content = timedTextContent(text, expiry)
            val c = requireConnection()
            val slot = opened?.takeIf { it.room.id == roomId } ?: fail("Open the conversation first.")
            if (replyTo != null) {
                content.put("m.relates_to", JSONObject().put("m.in_reply_to", JSONObject().put("event_id", replyTo)))
                sendRelatedContent(roomId, replyTo, content)
            } else {
                requireMediaSend(c, slot)
                requireRoom(c, roomId).use { it.sendRaw("m.room.message", content.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null)) }
            }
            true
        }

    suspend fun editText(roomId: String, messageId: String, text: String): Boolean =
        operation(false, "Could not edit this message.") {
            val original = state.value.messages.firstOrNull { it.id == messageId }
            if (original?.canEdit() != true || text.isBlank() || text.encodeToByteArray().size > MAX_TEXT_BYTES ||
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
        operation(false, "Could not load earlier messages. Check the connection and try again.") {
            val slot = opened?.takeIf { it.room.id == roomId } ?: return@operation false
            if (slot.visibleLimit >= MAX_SEARCH_HISTORY) return@operation false
            val hasCached = synchronized(slot) { slot.items.count { it != null && it.reaction == null && it.ballot == null } > slot.visibleLimit }
            val reachedStart = if (hasCached || slot.reachedStart) slot.reachedStart else slot.timeline.paginateBackwards(100u)
            synchronized(slot) {
                slot.reachedStart = reachedStart
                slot.visibleLimit = (slot.visibleLimit + 100).coerceAtMost(MAX_SEARCH_HISTORY)
                val rendered = visibleMessages(slot)
                mutableState.update { if (it.selectedRoomId == roomId) it.copy(messages = rendered) else it }
                slot.visibleLimit < MAX_SEARCH_HISTORY && (!slot.reachedStart || slot.items.size > slot.visibleLimit)
            }
        }

    suspend fun forwardMessage(roomId: String, messageId: String, destinationId: String): Boolean {
        val message = state.value.messages.firstOrNull { it.id == messageId && it.canForward() } ?: return false
        val attachment = message.attachment
        val data = if (attachment != null) readAttachment(roomId, messageId) ?: return false else null
        return try {
            mediaTransfer(false, "Could not forward this message. Check both conversations and try again.") {
                val target = operation<Triple<Connection, OpenTimeline, MessengerRoom>?>(null, "Verify the recipient before forwarding.") {
                    val c = requireConnection()
                    val slot = opened?.takeIf { it.room.id == roomId } ?: fail("Open the original conversation.")
                    requireMediaSend(c, slot)
                    if (state.value.messages.none { it == message && it.canForward() }) fail("The original message changed.")
                    val info = requireRoom(c, destinationId).use { room -> roomSnapshot(c, room) }
                        ?.takeIf { it.isForwardDestination(roomId) } ?: fail("Choose another verified conversation.")
                    checkCanSendTo(c, info, requireJoinedPeer = true)
                    Triple(c, slot, info)
                } ?: return@mediaTransfer false
                val (c, slot, destination) = target
                val content = if (data != null && attachment != null) {
                    val upload = MatrixMediaUpload.seal(data)
                    val url = try {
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
                    checkCanSendTo(c, destination, requireJoinedPeer = true)
                    requireRoom(c, destination.id).use { room ->
                        val retries = if (attachment == null) 0uL else MEDIA_EVENT_RETRY_LIMIT
                        room.sendRaw("m.room.message", content.toString(), RequestConfigOverride(retryLimit = retries, timeout = null))
                    }
                    true
                }
            }
        } finally { data?.fill(0) }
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
            if (!poll.accepts(selection)) fail("Choose valid options in this poll.")
            sendPollContent(roomId, MessengerPollVote(eventId, selection.sorted()).toVoteContent())
        }

    private suspend fun sendPollContent(roomId: String, content: JSONObject): String {
        val c = requireConnection()
        val slot = opened?.takeIf { it.room.id == roomId && it.room.isGroup } ?: fail("Open a private group to use polls.")
        if (state.value.connection != MessengerConnection.Synced) fail("Connect before sending a poll or vote.")
        if (slot.ownUserId !in slot.pollVoters) fail("Verify this group before voting.")
        checkCanSend(c, slot, requireJoinedPeer = true)
        return requireRoom(c, roomId).use { room ->
            // Put the ballot and target together inside the encrypted content. Do not queue votes for a later roster.
            room.sendRaw("m.room.message", content.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
        }
    }

    suspend fun setReaction(roomId: String, messageId: String, emoji: String, active: Boolean): Boolean =
        operation(false, "Could not update that reaction.") {
            if (emoji !in MESSENGER_REACTIONS) fail("Choose a supported reaction.")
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
        if (!messageId.startsWith('$') || state.value.messages.none { it.id == messageId && it.delivery in
                setOf(MessengerDelivery.Received, MessengerDelivery.Sent) }) fail("Choose a delivered message in this conversation.")
        requireMediaSend(c, slot)
        requireRoom(c, roomId).use { room ->
            room.sendRaw("m.room.message", content.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
        }
    }

    suspend fun checkCallPeer(roomId: String, peerId: String): Boolean =
        operation(false, "Verify this contact and reconnect before calling.") {
            requireCallRoom(requireConnection(), roomId, peerId)
            true
        }

    private suspend fun requireCallRoom(c: Connection, roomId: String, peerId: String) {
        if (state.value.connection != MessengerConnection.Synced || !isOtherLocalUser(c, peerId)) {
            fail("Connect to a verified contact before calling.")
        }
        requireRoom(c, roomId).use { room ->
            val info = roomSnapshot(c, room)
            if (info == null || info.isGroup || info.peerId != peerId || !info.peerVerified ||
                info.membership != MessengerMembership.Joined || !info.encrypted || !hasJoinedPair(room) ||
                room.latestEncryptionState() != EncryptionState.ENCRYPTED) fail("Verify this contact before calling.")
        }
    }

    private suspend fun discoverConference(c: Connection, origin: String): ConferenceService? {
        val http = MessengerCallHttp(appContext, c.client.userId(), sessionNamespace, group = true)
        val advertised = http.post("capabilities", JSONObject()).optJSONObject("conference") ?: return null
        val service = ConferenceService.parse(advertised, origin) ?: return null
        val transport = c.client.discoverRtcTransports()?.singleOrNull() as? org.matrix.rustcomponents.sdk.RtcTransport.LiveKit
        return service.takeIf { transport?.url == it.sfu && transport.serviceUrl == null }
    }

    internal suspend fun conferenceAvailability(roomId: String): ConferenceAvailability? = withContext(Dispatchers.IO) {
        val current = gate.withLock {
            val c = connection ?: return@withLock null
            if (closed || !state.value.permitsConference(roomId)) return@withLock null
            c to auth.checkedBaseUrl(c.client.session().homeserverUrl)
        } ?: return@withContext null
        val (c, origin) = current
        val service = discoverConference(c, origin) ?: return@withContext null
        gate.withLock {
            if (connection !== c || !state.value.permitsConference(roomId)) return@withLock null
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
        if (expected.powerEvent == null || !expected.mayEnable || conferenceAvailability(roomId) != expected) return@withContext false
        val self = state.value.userId ?: return@withContext false
        MessengerCallHttp(appContext, self, sessionNamespace, group = true).enableConference(roomId, expected.powerEvent)
            .optString("eventId").startsWith("$")
    }

    internal suspend fun openConference(roomId: String, service: ConferenceService, video: Boolean): MessengerConferenceSession =
        withContext(Dispatchers.IO) {
            require(conferenceAvailability(roomId) == ConferenceAvailability(service, null, false))
            gate.withLock {
                val c = requireConnection()
                check(!closed && erasure.permitsSessionAccess() && state.value.permitsConference(roomId))
                val room = requireRoom(c, roomId)
                try {
                    val snapshot = requireNotNull(roomSnapshot(c, room))
                    check(snapshot.canUseConference() && room.latestEncryptionState() == EncryptionState.ENCRYPTED)
                    val self = c.client.userId()
                    val http = MessengerCallHttp(appContext, self, sessionNamespace, group = true)
                    MessengerConferenceSession.open(c.client, room, service, video, snapshot.hasConferenceCall,
                        lease = { withContext(Dispatchers.IO) { http.conferenceDevices(roomId) } },
                        current = { state.value.userId == self && state.value.permitsConference(roomId) })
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
            val self = c.client.userId()
            if (event.sender != self || (!event.isInvitation && event.deviceId != c.client.deviceId())) return@operation false
            requireRoom(c, event.call.roomId).use { room ->
                val current = currentGroupCallRoom(c, room) ?: return@operation false
                val content = event.toGroupCallContent()
                if (parseMessengerGroupCallEvent(JSONObject(content), current, self) != event) return@operation false
                room.sendRaw("m.room.message", content, RequestConfigOverride(retryLimit = 0uL, timeout = null))
            }
            true
        }

    suspend fun sendCallInvite(roomId: String, invite: MessengerCallInvite): Boolean =
        operation(false, "Could not send the call invitation.") {
            val c = requireConnection()
            requireCallRoom(c, roomId, invite.callee)
            if (!invite.isCurrent(roomId, c.client.userId(), invite.callee)) fail("This call invitation has expired.")
            requireRoom(c, roomId).use { room ->
                room.sendRaw("m.room.message", invite.toCallContent(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
            }
            true
        }

    /** Upload only ciphertext outside the repository lock. The decryption key leaves this device
     * in the encrypted room event after a second check of the exact room, roster and session. */
    suspend fun sendAttachment(
        roomId: String, name: String, mimeType: String, bytes: ByteArray,
        voiceNote: Boolean = false, durationMillis: Long? = null, caption: String = "", viewOnce: Boolean = false,
    ): Boolean = mediaTransfer(false, "Could not send the attachment. Check its size and your connection.") {
        val meta = attachmentMetadata(name, mimeType, bytes.size.toLong(), voiceNote, durationMillis)
        require(caption.encodeToByteArray().size <= 1024)
        require(!viewOnce || (meta.allowsViewOnce() && caption.isEmpty()))
        val target = operation<Pair<Connection, OpenTimeline>?>(null, "Verify the conversation before attaching a file.") {
            val c = requireConnection()
            val slot = opened?.takeIf { it.room.id == roomId } ?: fail("Open the conversation first.")
            requireMediaSend(c, slot)
            c to slot
        } ?: return@mediaTransfer false
        val (c, slot) = target
        val epoch = if (viewOnce) {
            val session = c.client.session()
            viewOnceRequest(session, auth.checkedBaseUrl(session.homeserverUrl), JSONObject().put("action", "epoch")).getString("epoch")
        } else null
        val upload = MatrixMediaUpload.seal(bytes)
        val url = try {
            withTimeoutOrNull(120_000) { c.client.uploadMedia("application/octet-stream", upload.bytes, null) }
                ?: fail("The attachment upload timed out. Try again.")
        } finally {
            upload.bytes.fill(0)
        }
        operation(false, "Could not send the attachment. Verify the conversation and try again.") {
            if (connection !== c || opened !== slot) fail("The conversation changed during upload.")
            requireMediaSend(c, slot)
            val file = upload.fileAt(url)
            check(MatrixMediaFile.parse(file, c.client.userIdServerName()) != null)
            val content = if (epoch != null) viewOnceContent(meta, file, epoch) else mediaContent(meta, caption, file)
            requireRoom(c, roomId).use {
                it.sendRaw("m.room.message", content.toString(), RequestConfigOverride(retryLimit = MEDIA_EVENT_RETRY_LIMIT, timeout = null))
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

    suspend fun readAttachment(roomId: String, messageId: String): ByteArray? =
        readMedia(roomId, messageId, openingOnce = false)

    internal suspend fun openViewOnce(roomId: String, messageId: String): ByteArray? =
        readMedia(roomId, messageId, openingOnce = true)

    private suspend fun readMedia(roomId: String, messageId: String, openingOnce: Boolean): ByteArray? =
        mediaTransfer(null, "Could not verify or download this attachment.") {
            val request = operation<MediaRead?>(null, "Reopen the verified conversation to download this attachment.") {
                val c = requireConnection()
                val slot = opened?.takeIf { it.room.id == roomId } ?: fail("Open the conversation first.")
                val message = checkedMediaMessage(c, slot, messageId)
                val meta = checkNotNull(message.message.attachment)
                if (openingOnce != meta.viewOnce || (openingOnce &&
                        (message.message.own || slot.receipts.contains(roomId, messageId)))) return@operation null
                val session = c.client.session()
                MediaRead(c, slot, checkNotNull(message.file), checkNotNull(message.message.attachment).size,
                    session, auth.checkedBaseUrl(session.homeserverUrl), message.ticket?.claimFor(slot.ownUserId))
            } ?: return@mediaTransfer null
            val bytes = downloadMedia(request.session, request.origin, request.file, request.size)
            var released = false
            try {
                if (openingOnce) {
                    val claim = request.claim ?: return@mediaTransfer null
                    val granted = claimForCurrentView(stillCurrent = {
                        operation(false, "The conversation changed during download.") {
                            currentMedia(request, messageId, openingOnce = true) != null &&
                                !request.slot.receipts.contains(roomId, messageId)
                        }
                    }, claim = { viewOnceRequest(request.session, request.origin, claim).opt("granted") == true })
                    if (!granted) return@mediaTransfer null
                }
                val allowed = operation(false, "The conversation changed during download.") {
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
                if (!allowed) return@mediaTransfer null
                released = true
                bytes
            } finally {
                if (!released) bytes.fill(0)
            }
        }

    private suspend fun currentMedia(request: MediaRead, messageId: String, openingOnce: Boolean): TimelineEntry? {
        if (connection !== request.connection || opened !== request.slot || state.value.recovery != MessengerRecovery.Ready) return null
        return checkedMediaMessage(request.connection, request.slot, messageId).takeIf { message ->
            message.file?.sameAs(request.file) == true && message.message.attachment?.viewOnce == openingOnce &&
                (!openingOnce || !message.message.own)
        }
    }

    private suspend fun checkedMediaMessage(c: Connection, slot: OpenTimeline, messageId: String): TimelineEntry {
        requireRoom(c, slot.room.id).use { room ->
            val current = roomSnapshot(c, room)
            if (current == null || !slot.matches(current) || room.latestEncryptionState() != EncryptionState.ENCRYPTED ||
                (if (current.isGroup) !current.canReadHistory else !current.peerVerified)
            ) fail("Verify the conversation before downloading attachments.")
        }
        return synchronized(slot) { slot.items.lastOrNull { it?.message?.id == messageId && it.file != null } }
            ?: fail("This attachment is no longer available.")
    }

    private suspend fun <T> mediaTransfer(failure: T, error: String, action: suspend () -> T): T =
        withContext(Dispatchers.IO) {
            if (!mediaTransfers.tryLock()) {
                mutableState.update { it.withOperationError("Another attachment is transferring.") }
                return@withContext failure
            }
            try {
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
        val size: Long, val session: org.matrix.rustcomponents.sdk.Session, val origin: String, val claim: JSONObject?)

    private fun fitsTextOrCipherPackage(text: String): Boolean =
        text.length <= MessengerCipherRelay.LIMIT &&
            (text.encodeToByteArray().size <= MAX_TEXT_BYTES || MessengerCipherRelay.isPackage(text))

    suspend fun retryMessage(id: String): Boolean = operation(false, "Could not retry that message.") {
        val c = requireConnection()
        val selected = opened ?: fail("Open the conversation first.")
        if (selected.room.isGroup) fail("Check the group and send your message again.")
        val failed = synchronized(selected) {
            selected.items.any { it?.message?.let { m -> m.id == id && m.own && m.delivery == MessengerDelivery.Failed } == true }
        }
        if (!failed) fail("This message is no longer waiting to retry.")
        checkCanSend(c, selected)
        selected.timeline.retrySend(EventOrTransactionId.TransactionId(id), SendTarget.Event)
    }

    suspend fun beginVerification(): Unit = operation(Unit, "Could not start verification.") {
        val c = requireConnection()
        val selected = state.value.selectedRoom
        val peer = selected?.peerId ?: fail("Open a conversation before verifying its contact.")
        if (!selected.encrypted || selected.membership != MessengerMembership.Joined) {
            fail("Open a joined encrypted conversation before verifying its contact.")
        }
        if (c.verificationPeer != null) fail("Finish or cancel the current verification first.")
        c.verificationPeer = peer
        mutableState.update { it.copy(verification = MessengerVerification(peer, MessengerVerificationStage.Waiting)) }
        try {
            c.verification.requestPeerDeviceVerification(peer)
        } catch (e: Exception) {
            finishVerification(c, MessengerVerificationStage.Failed)
            throw e
        }
    }

    suspend fun acceptVerification(): Unit = operation(Unit, "Could not accept the verification request.") {
        val c = requireConnection()
        val incoming = c.incoming ?: fail("No verification request is pending.")
        if (state.value.rooms.none { it.peerId == incoming.userId && it.encrypted && it.membership == MessengerMembership.Joined }) {
            fail("Open a joined encrypted conversation with this contact first.")
        }
        c.verificationPeer = incoming.userId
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

    suspend fun confirmVerification(): Unit = operation(Unit, "Could not confirm verification.") {
        val c = requireConnection()
        val verification = state.value.verification
        if (verification?.stage != MessengerVerificationStage.Compare || c.verificationPeer != verification.userId) {
            fail("Compare the verification symbols on both devices first.")
        }
        mutableState.update {
            it.copy(verification = MessengerVerification(verification.userId, MessengerVerificationStage.Waiting))
        }
        try {
            c.verification.approveVerification()
        } catch (e: Exception) {
            finishVerification(c, MessengerVerificationStage.Failed)
            throw e
        }
    }

    suspend fun rejectVerification(): Unit = operation(Unit, "Could not reject the verification codes.") {
        val c = requireConnection()
        val verification = state.value.verification
        if (verification?.stage != MessengerVerificationStage.Compare || c.verificationPeer != verification.userId) {
            fail("There are no verification codes to compare.")
        }
        c.verification.declineVerification()
        finishVerification(c, MessengerVerificationStage.Failed)
    }

    suspend fun cancelVerification(): Unit = operation(Unit, "Could not cancel verification.") {
        val c = requireConnection()
        val pending = c.incoming
        if (pending != null) c.verification.acknowledgeVerificationRequest(pending.userId, pending.flowId)
        if (pending != null || c.verificationPeer != null) c.verification.cancelVerification()
        c.incoming = null
        c.verificationPeer = null
        mutableState.update { it.copy(verification = null) }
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
                            override fun onUpdate(state: BackupUploadState) = Unit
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
                        .disableWellKnownLookup(true)
                        .sqliteStore(sqlite)
                        .slidingSyncVersionBuilder(SlidingSyncVersionBuilder.NATIVE)
                        .autoEnableCrossSigning(true)
                        .autoEnableBackups(false)
                        .backupDownloadStrategy(BackupDownloadStrategy.AFTER_DECRYPTION_FAILURE)
                        .enableShareHistoryOnInvite(false)
                        .roomKeyRecipientStrategy(CollectStrategy.ONLY_TRUSTED_DEVICES)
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
                    val c = Connection(client, sync, client.getSessionVerificationController(), saved.storeId, recoveryConfirmed)
                    connection = c
                    challenge = null
                    mutableState.update {
                        it.copy(userId = userId, hasSavedSession = true,
                            connection = MessengerConnection.Syncing, pendingSignInEmail = null,
                            recovery = MessengerRecovery.Checking, recoveredWithKey = recoveryConfirmed && saved.recoveredWithKey)
                    }
                    c.verification.setDelegate(verificationDelegate(c))
                    c.syncObserver = sync.state(object : SyncServiceStateObserver {
                        @Volatile private var latestState = SyncServiceState.IDLE

                        override fun onUpdate(state: SyncServiceState) {
                            // IO jobs may acquire the gate in a different order from the SDK callbacks.
                            latestState = state
                            scope.launch {
                                gate.withLock {
                                    if (connection !== c) return@withLock
                                    val phase = when (latestState) {
                                        SyncServiceState.RUNNING -> MessengerConnection.Synced
                                        SyncServiceState.IDLE -> MessengerConnection.Syncing
                                        SyncServiceState.OFFLINE, SyncServiceState.ERROR, SyncServiceState.TERMINATED ->
                                            MessengerConnection.Offline
                                    }
                                    mutableState.update { it.copy(connection = phase) }
                                }
                            }
                        }
                    })
                    refreshStoredRooms(c)
                    sync.start()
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

    private suspend fun refreshStoredRooms(c: Connection) {
        try {
            val recovery = c.client.encryption().use { encryption ->
                val verified = encryption.verificationState()
                val sdkRecovery = encryption.recoveryState()
                when (sdkRecovery) {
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
            }
            val previous = state.value.recovery
            if (recovery != previous) {
                mutableState.update {
                    if (recovery == MessengerRecovery.Ready) it.copy(recovery = recovery)
                    else it.copy(recovery = recovery, rooms = emptyList(), selectedRoomId = null,
                        messages = emptyList(), verification = null)
                }
                if (previous == MessengerRecovery.Ready) {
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

    private suspend fun refresh(c: Connection) {
        val all = c.client.rooms()
        val visible = try {
            all.mapNotNull { room ->
                try {
                    roomSnapshot(c, room)
                } catch (_: ClientException) {
                    // An unavailable room must not keep a stale group timeline open or hide unrelated rooms.
                    null
                }
            }.sortedWith(compareByDescending<MessengerRoom> { it.pinned }.thenBy { it.title.lowercase() }.thenBy { it.id })
        } finally {
            all.forEach(Room::close)
        }
        val current = opened
        val selectedRoom = visible.firstOrNull { it.id == state.value.selectedRoomId }
        if (current != null && (selectedRoom == null || !current.matches(selectedRoom) ||
                current.room.peerVerified != selectedRoom.peerVerified)) {
            // A verification change must re-evaluate the open timeline's authenticated controls
            // in both directions, including a comparison just completed in this conversation.
            val keepSelection = selectedRoom?.takeIf { it.isGroup || current.matches(it) }
            closeTimeline(keepSelection?.id)
        }
        val joinedSelection = selectedRoom?.takeIf {
            it.id == state.value.selectedRoomId && it.encrypted && it.membership == MessengerMembership.Joined
        }
        updateBackgroundSubscriptions(c, visible)
        updateSdkRoomSubscriptions(c, visible, joinedSelection?.id)
        if (opened == null && joinedSelection != null && (!joinedSelection.isGroup || joinedSelection.canReadHistory)) {
            requireRoom(c, joinedSelection.id).use { attachTimeline(c, it, joinedSelection) }
        }
        mutableState.update { it.copy(rooms = visible) }
    }

    private suspend fun updateSdkRoomSubscriptions(c: Connection, rooms: List<MessengerRoom>, selectedRoomId: String? = null) {
        val roomIds = rooms.filter(::isNotificationRoom).mapTo(mutableSetOf()) { it.id }
        if (selectedRoomId != null) roomIds.add(selectedRoomId)
        if (roomIds == c.syncedRoomIds) return
        // The SDK replaces the complete set and can interrupt the current sync request.
        c.sync.roomListService().use { it.setRoomSubscriptions(roomIds.toList()) }
        c.syncedRoomIds = roomIds
    }

    private suspend fun updateBackgroundSubscriptions(c: Connection, rooms: List<MessengerRoom>) {
        incomingCalls.retainOnly(rooms)
        groupInvitations.retainOnly(rooms)
        val eligible = rooms.filter(::isNotificationRoom).associateBy { it.id }
        for (roomId in c.backgroundSubscriptions.keys - eligible.keys) {
            c.backgroundSubscriptions.remove(roomId)?.apply { cancel(); close() }
        }
        for (roomId in eligible.keys - c.backgroundSubscriptions.keys) {
            val room = c.client.getRoom(roomId) ?: continue
            room.use {
                c.backgroundSubscriptions[roomId] = it.subscribeToMessageLikeEvents(MessageLikeEventType.RoomMessage,
                    object : RoomMessageLikeEventsListener {
                        override fun onEvent(event: RoomMessageLikeEvent) {
                            rememberGroupCallOrigin(c, roomId, event)
                            onBackgroundMessage(c, roomId, event)
                        }
                    })
                // The live subscription starts with the next sync. A cold restore can already
                // have received the ringing event before recovery made this room eligible.
                val info = eligible.getValue(roomId)
                if (!info.isGroup || info.members.size == 3) catchUpLatestCall(c, it, info)
            }
        }
    }

    private suspend fun catchUpLatestCall(c: Connection, room: Room, info: MessengerRoom) {
        try {
            val latest = room.latestEvent()
            try {
                if (latest !is LatestEventValue.Remote || latest.isOwn || !info.acceptsSender(latest.sender) ||
                    latest.timestamp.toLong() < System.currentTimeMillis() - CALL_INVITE_LIFETIME) return
                val kind = (latest.content as? TimelineItemContent.MsgLike)?.content?.kind as? MsgLikeKind.Message
                val text = kind?.content?.msgType as? MessageType.Text ?: return
                if (text.content.body !in (if (info.isGroup) GROUP_CALL_FALLBACKS else CALL_INVITE_BODIES)) return
            } finally { latest.destroy() }
            room.timeline().use { timeline ->
                val id = timeline.latestEventId() ?: return
                val event = timeline.getEventTimelineItemByEventId(id)
                try {
                    if (!event.isRemote || event.isOwn || !info.acceptsSender(event.sender) ||
                        !canRenderStrictTimelineText(true, event.lazyProvider.getShields(true))) return
                    val original = originalContent(event) ?: return
                    if (info.isGroup) {
                        val groupEvent = parseMessengerGroupCallEvent(original, info, event.sender) ?: return
                        // The caller posts its own acceptance shortly after the invitation. A
                        // restored client may see that acceptance as the latest room message.
                        val invite = if (groupEvent.isInvitation) groupEvent
                            else cachedGroupInvitation(timeline, info, groupEvent.call, c.client.userId())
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

    private suspend fun cachedGroupInvitation(timeline: Timeline, room: MessengerRoom, call: MessengerGroupCall,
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
                                    !canRenderStrictTimelineText(true, event.lazyProvider.getShields(true))) continue
                                val invitation = originalContent(event)?.let { parseMessengerGroupCallEvent(it, room, event.sender) }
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
    private fun rememberGroupCallOrigin(c: Connection, roomId: String, event: RoomMessageLikeEvent) {
        val encryption = event.encryptionInfo ?: return
        if (encryption.senderId != event.sender || encryption.shieldStateStrict != ShieldState.None ||
            encryption.senderCurve25519Key.isNullOrBlank() || encryption.sessionId.isNullOrBlank()) return
        val content = try { JSONObject(event.contentJson) } catch (_: JSONException) { return }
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

    private fun onBackgroundMessage(c: Connection, roomId: String, event: RoomMessageLikeEvent) {
        val sender = event.sender
        val encryption = event.encryptionInfo ?: return
        if (encryption.senderId != sender || encryption.shieldStateStrict != ShieldState.None) return

        val content = try {
            JSONObject(event.contentJson)
        } catch (_: JSONException) {
            return
        }
        if (content.has(REACTION_FIELD) || content.opt("body") !is String || content.optJSONObject("m.relates_to")?.optString("rel_type") == "m.replace") return
        val groupControl = content.has(GROUP_CALL_FIELD)
        if (groupControl && content.optJSONObject(GROUP_CALL_FIELD)?.optString("type") != "invite") return
        val textMessage = content.optString("msgtype") == "m.text"
        val locationMessage = content.optString("msgtype") == "m.location" && MessengerLocation.parse(content.optString("geo_uri")) != null
        if (!textMessage && !locationMessage && content.optString("msgtype") !in setOf("m.image", "m.video", "m.audio", "m.file")) return

        val eventId = event.eventId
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
                if (room == null || !isNotificationRoom(room) || sender == c.client.userId() || !room.acceptsSender(sender)) return@withLock
                if (groupControl) {
                    if (encryption.senderDeviceId.isNullOrBlank() || encryption.senderCurve25519Key.isNullOrBlank() || encryption.sessionId.isNullOrBlank()) return@withLock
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
                if (content.has(EXPIRY_FIELD) &&
                    (parseTimedText(content, event.timestamp.toLong())?.expiresAt ?: 0L) <= System.currentTimeMillis()) return@withLock
                val preview = if (textMessage && !content.has(VIEW_ONCE_FIELD) && !content.has(EXPIRY_FIELD) && primarySession && !groupControl && !content.has("com.vellivex.call") &&
                    messengerTransferName(text) == null) app.alertPreferences.previewForVerifiedText(text, app.emergency.lock.enabled)
                else null
                mutableBackgroundMessageEvents.tryEmit(VerifiedMessageEvent(eventId, roomId, preview))
            }
        }
    }

    private fun isNotificationRoom(room: MessengerRoom): Boolean =
        room.membership == MessengerMembership.Joined && room.encrypted && room.peerVerified

    private suspend fun roomSnapshot(c: Connection, room: Room): MessengerRoom? {
        val info = room.roomInfo()
        return try {
            if (info.isSpace || info.isPublic == true) return null
            val membership = when (info.membership) {
                Membership.INVITED -> MessengerMembership.Invited
                Membership.JOINED -> MessengerMembership.Joined
                else -> return null
            }
            val snapshot = if (!info.isDirect && !info.isDm) groupSnapshot(c, room, info, membership)
                else directSnapshot(c, room, info, membership)
            snapshot?.copy(pinned = info.isFavourite)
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
        val verified = membership == MessengerMembership.Joined && isVerifiedIdentity(c, peer)
        return MessengerRoom(
            id = info.id,
            title = info.heroes.firstOrNull { it.userId == peer }?.displayName?.let { name ->
                name.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                    .trim().take(60).takeIf { it.isNotEmpty() }
            } ?: peer.substringBefore(':').removePrefix("@"),
            peerId = peer,
            membership = membership,
            encrypted = info.encryptionState == EncryptionState.ENCRYPTED,
            peerVerified = verified,
        )
    }

    private suspend fun isVerifiedIdentity(c: Connection, id: String): Boolean =
        c.client.encryption().use { encryption ->
            encryption.userIdentity(id, false)?.use { it.isVerified() && !it.hasVerificationViolation() } == true
        }

    private suspend fun groupSnapshot(
        c: Connection, room: Room, info: RoomInfo, membership: MessengerMembership,
    ): MessengerRoom? {
        val title = info.rawName?.let(::normalizedGroupName) ?: return null
        if (info.encryptionState != EncryptionState.ENCRYPTED || info.joinRule != JoinRule.Invite) return null
        val ownId = c.client.userId()
        val base = MessengerRoom(info.id, title, null, membership, encrypted = true, peerVerified = false, isGroup = true)
        if (membership == MessengerMembership.Invited) {
            // Invite state is stripped. Only the inviter is known until the full joined roster arrives.
            val inviter = info.inviter?.userId?.takeIf { isOtherLocalUser(c, it) } ?: return null
            return base.copy(members = listOf(
                MessengerGroupMember(inviter, MessengerMembership.Joined, isVerifiedIdentity(c, inviter)),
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
                    roster += MessengerGroupMember(member.userId, status, member.userId == ownId || isVerifiedIdentity(c, member.userId))
                }
            }
        }
        val joinedCount = roster.count { it.membership == MessengerMembership.Joined }
        val complete = roster.isCompleteGroupRoster(ownId, info.activeMembersCount, info.joinedMembersCount, info.invitedMembersCount)
        val trusted = complete && roster.all { it.verified }
        val revisions = if (trusted && joinedCount == 3 && roster.size == 3) joinedMembershipEvents(room, roster) else emptyMap()
        return base.copy(
            members = roster.sortedBy { it.userId }.map { it.copy(membershipEvent = revisions[it.userId]) },
            peerVerified = trusted && joinedCount >= 2,
            canReadHistory = trusted,
            hasConferenceCall = trusted && info.hasRoomCall,
            canPublishConferenceMembership = trusted && info.powerLevels?.canOwnUserSendState(StateEventType.CallMember) == true,
            canInvite = trusted && roster.size < GROUP_MAX_MEMBERS && info.creators?.contains(ownId) == true &&
                info.powerLevels?.canOwnUserInvite() == true,
        )
    }

    private suspend fun joinedMembershipEvents(room: Room, roster: List<MessengerGroupMember>): Map<String, String> {
        // Membership events distinguish an uninterrupted join from a leave followed by rejoining.
        // Incomplete or changing state disables calls while leaving verified text history usable.
        val revisions = mutableMapOf<String, String>()
        try {
            for (event in room.stateEvents(StateEventType.RoomMember)) {
                when (JSONObject(event.contentJson).optString("membership")) {
                    "invite", "knock" -> return emptyMap()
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
        return revisions.takeIf { it.keys == roster.map { member -> member.userId }.toSet() && it.values.toSet().size == 3 } ?: emptyMap()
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
                !info.peerVerified || !sameRoomRoster(selected, info) || (requireJoinedPeer && !info.isGroup && !hasJoinedPair(it)) ||
                it.latestEncryptionState() != EncryptionState.ENCRYPTED
            ) fail("The conversation changed. Verify its members before sending.")
        }
    }

    private val chatPrivacy by lazy { if (primarySession) (appContext as MessengerApplication).alertPreferences
        else MessengerAlertPreferences(appContext, sessionNamespace) }
    private var typingVisit: ChatVisit? = null

    internal suspend fun textTimer(account: String, room: String) = withContext(Dispatchers.IO) {
        chatPrivacy.textTimer(account, room)
    }

    internal suspend fun setTextTimer(account: String, room: String, choice: ChatTimerChoice) = withContext(Dispatchers.IO) {
        gate.withLock {
            val current = state.value
            current.userId == account && current.selectedRoomId == room && !closed && erasure.permitsSessionAccess() &&
                chatPrivacy.setTextTimer(account, room, choice)
        }
    }

    internal suspend fun chatSharing(account: String, id: String) = withContext(Dispatchers.IO) {
        chatPrivacy.chatSharing(account, id)
    }

    internal suspend fun setChatSharing(account: String, id: String, value: ChatSharing) = withContext(Dispatchers.IO) {
        gate.withLock {
            val s = state.value
            s.userId == account && s.selectedRoomId == id && !closed && erasure.permitsSessionAccess() &&
                chatPrivacy.setChatSharing(account, id, value)
        }
    }

    private fun currentVisit(visit: ChatVisit): OpenTimeline? {
        val s = state.value
        val room = s.selectedRoom ?: return null
        return opened?.takeIf { visit.visible && !closed && s.canSend && s.connection == MessengerConnection.Synced &&
            s.userId == visit.account && room.id == visit.roomId && it.ownUserId == visit.account && it.matches(room) &&
            erasure.permitsSessionAccess() }
    }

    internal suspend fun updateChatActivity(visit: ChatVisit, visible: String?, typing: Boolean,
        sharing: ChatSharing): ChatActivityStatus = withContext(Dispatchers.IO) {
        gate.withLock {
            val slot = currentVisit(visit) ?: return@withLock ChatActivityStatus()
            val c = connection ?: return@withLock ChatActivityStatus()
            val peers = slot.room.activityPeers(visit.account)
            if (peers.isEmpty()) return@withLock ChatActivityStatus()
            val enabled = chatPrivacy.chatSharing(visit.account, visit.roomId)
            val shareTyping = enabled.typing && sharing.typing
            val shareRead = enabled.read && sharing.read
            val messages = state.value.messages
            val latestRead = visible?.takeIf { shareRead && it != visit.lastRead && visibleReadTarget(messages, setOf(it)) == it }
            if (latestRead != null || (shareTyping && typing && typingVisit !== visit)) checkCanSend(c, slot, requireJoinedPeer = true)
            requireRoom(c, visit.roomId).use { room ->
                if (shareTyping && typing && visit.visible) {
                    typingVisit = visit
                    room.typingNotice(true) // The pinned SDK throttles renewals and expires them on disconnect.
                } else if (typingVisit === visit) {
                    room.typingNotice(false)
                    typingVisit = null
                }
                if (latestRead != null && visit.visible) {
                    slot.timeline.sendReadReceipt(ReceiptType.READ, latestRead)
                    visit.lastRead = latestRead
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (shareRead && now >= visit.refreshReceiptsAt) {
                    // The SDK serves these positions from the local sync store.
                    visit.receiptPositions = peers.map { peer ->
                        setOfNotNull(room.loadUserReceipt(ReceiptType.READ, ReceiptThread.Unthreaded, peer)?.eventId,
                            room.loadUserReceipt(ReceiptType.READ, ReceiptThread.Main, peer)?.eventId)
                    }
                    visit.refreshReceiptsAt = now + 4_000
                }
                val typingCount = if (shareTyping && now < slot.typingUntil) slot.typingUsers.count { it in peers } else 0
                ChatActivityStatus(typingCount, if (shareRead) readCounts(messages, visit.receiptPositions) else emptyMap())
            }
        }
    }

    internal suspend fun endChatVisit(visit: ChatVisit) = withContext(Dispatchers.IO) {
        gate.withLock {
            if (typingVisit !== visit) return@withLock
            typingVisit = null
            val c = connection ?: return@withLock
            if (!closed && state.value.userId == visit.account && erasure.permitsSessionAccess()) {
                requireRoom(c, visit.roomId).use { it.typingNotice(false) }
            }
        }
    }

    private suspend fun attachTimeline(c: Connection, room: Room, info: MessengerRoom) {
        val timeline = room.timeline()
        val slot = OpenTimeline(info, c.client.userId(), timeline, c.groupCallOrigins, sessionStore.viewOnceReceipts(c.storeId))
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
        } catch (e: Exception) {
            closeTimeline()
            throw e
        }
    }

    private fun applyTimelineDiffs(c: Connection, slot: OpenTimeline, diffs: List<TimelineDiff>) {
        try {
            synchronized(slot) {
                if (slot.closed) return
                // Keep null placeholders so virtual/non-text entries do not shift SDK diff indices.
                for (diff in diffs) when (diff) {
                    is TimelineDiff.Append -> slot.items.addAll(diff.values.map { readMessage(slot, it) })
                    TimelineDiff.Clear -> slot.items.clear()
                    is TimelineDiff.PushFront -> slot.items.add(0, readMessage(slot, diff.value))
                    is TimelineDiff.PushBack -> slot.items.add(readMessage(slot, diff.value))
                    TimelineDiff.PopFront -> slot.items.removeAt(0)
                    TimelineDiff.PopBack -> slot.items.removeAt(slot.items.lastIndex)
                    is TimelineDiff.Insert -> slot.items.add(diff.index.toInt(), readMessage(slot, diff.value))
                    is TimelineDiff.Set -> slot.items[diff.index.toInt()] = readMessage(slot, diff.value)
                    is TimelineDiff.Remove -> slot.items.removeAt(diff.index.toInt())
                    is TimelineDiff.Truncate -> slot.items.subList(diff.length.toInt(), slot.items.size).clear()
                    is TimelineDiff.Reset -> {
                        slot.items.clear()
                        slot.items.addAll(diff.values.map { readMessage(slot, it) })
                    }
                }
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
                            if (connection === c && opened === slot && state.value.recovery == MessengerRecovery.Ready)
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

    private fun visibleMessages(slot: OpenTimeline): List<MessengerMessage> {
        val entries = slot.items.filterNotNull()
        val now = System.currentTimeMillis()
        val messages = entries.filter { it.reaction == null && it.ballot == null && (it.message.expiresAt ?: Long.MAX_VALUE) > now }
            .takeLast(slot.visibleLimit).map { entry ->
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
        val nextExpiry = messages.mapNotNull { it.expiresAt }.minOrNull()
        if (slot.nextExpiry != nextExpiry) {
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
        val polls = messages.mapNotNull { msg -> msg.poll?.let { msg.id to MessengerPollTally(it) } }.toMap()
        for (entry in entries) {
            val vote = entry.ballot ?: continue
            val message = entry.message
            polls[vote.target]?.submitEvent(message.sender, vote.selection, message.timestampMillis, message.id)
        }
        return messages.map { message ->
            val msg = polls[message.id]?.let { message.copy(poll = it.result(slot.ownUserId)) } ?: message
            val byEmoji = reactions[msg.id] ?: return@map msg
            val grouped = MESSENGER_REACTIONS.mapNotNull { emoji ->
                val senders = byEmoji[emoji]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                MessengerReaction(emoji, senders.size, slot.ownUserId in senders)
            }
            msg.copy(reactions = grouped)
        }
    }

    private fun readMessage(slot: OpenTimeline, item: TimelineItem): TimelineEntry? {
        val event = item.asEvent() ?: return null
        try {
            if (event.sender != slot.ownUserId) {
                if (slot.room.isGroup) {
                    // Joined history can include messages sent before someone left. Matrix checks
                    // event membership. Accept a local sender only with the strict remote shield below.
                    if (!event.isRemote || matrixUserId(event.sender) != event.sender ||
                        event.sender.substringAfter(':') != slot.ownUserId.substringAfter(':')) return null
                } else if (event.sender != slot.room.peerId) return null
            }
            val eventKind = (event.content as? TimelineItemContent.MsgLike)?.content?.kind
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
            if (!canRenderStrictTimelineText(event.isRemote, shield)) return null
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
            val original = if (event.isRemote) originalContent(event, allowEdited = true) else null
            if (original?.has(VIEW_ONCE_FIELD) == true) {
                if (type !is MessageType.Text || kind.content.isEdited || !id.startsWith('$')) return null
                val media = parseViewOnce(original, slot.ownUserId.substringAfter(':')) ?: return null
                return TimelineEntry(MessengerMessage(id, event.sender, "", event.timestamp.toLong(), event.isOwn, delivery,
                    attachment = media.meta, openedHere = !event.isOwn && slot.receipts.contains(slot.room.id, id)), media.file, ticket = media.ticket)
            }
            val forwarded = original?.opt(FORWARDED_FIELD) == true
            if (original?.has(POLL_FIELD) == true) {
                // Only confirmed encrypted remote events from the current verified roster can create a poll or vote.
                if (type !is MessageType.Text || event.eventOrTransactionId !is EventOrTransactionId.EventId ||
                    event.sender !in slot.pollVoters || kind.content.isEdited || originalContent(event) == null ||
                    original.has(VIEW_ONCE_FIELD) || original.has(EXPIRY_FIELD) || original.has(FORWARDED_FIELD)) return null
                val poll = readPollStart(original)
                val ballot = readPollVote(original)
                if (poll == null && ballot == null) return null
                return TimelineEntry(MessengerMessage(id, event.sender, poll?.question.orEmpty(), event.timestamp.toLong(),
                    event.isOwn, delivery, poll = poll), ballot = ballot)
            }
            if (original?.has(EXPIRY_FIELD) == true) {
                val timed = parseTimedText(original, event.timestamp.toLong()) ?: return null
                if (timed.expiresAt <= System.currentTimeMillis()) return null
                return TimelineEntry(MessengerMessage(id, event.sender, timed.text, event.timestamp.toLong(), event.isOwn,
                    delivery, replyToId = replyToId, expiresAt = timed.expiresAt))
            }
            if (type is MessageType.Text) {
                val raw = type.content.body
                val text = if (fitsTextOrCipherPackage(raw)) raw else raw.take(MAX_TEXT_BYTES)
                if (raw == REACTION_FALLBACK && event.isRemote) {
                    val payload = originalContent(event)?.optJSONObject(REACTION_FIELD)
                    if (payload != null) {
                        val target = payload.optString("event_id")
                        val emoji = payload.optString("key")
                        val active = payload.opt("active") as? Boolean ?: return null
                        if (!target.startsWith('$') || target.length > 256 || emoji !in MESSENGER_REACTIONS) return null
                        val message = MessengerMessage(id, event.sender, "", event.timestamp.toLong(), event.isOwn, delivery)
                        return TimelineEntry(message, reaction = PrivateReaction(target, emoji, active))
                    }
                }
                val peer = slot.room.peerId
                val caller = if (event.isOwn) slot.ownUserId else peer
                val callee = if (event.isOwn) peer else slot.ownUserId
                val call = if (event.isRemote && !slot.room.isGroup && slot.room.encrypted && slot.room.peerVerified &&
                    caller == event.sender && callee != null && raw in CALL_INVITE_BODIES) {
                    originalContent(event)?.let(::parseMessengerCallInvite)?.takeIf {
                        // History remains recognisable after ringing ends. Validate the original room event and its time.
                        it.isCurrent(slot.room.id, event.sender, callee, event.timestamp.toLong()) ||
                            it.isCurrent(slot.room.id, event.sender, callee)
                    }
                } else null
                val groupCall = if (slot.room.isGroup && event.isRemote && event.eventOrTransactionId is EventOrTransactionId.EventId &&
                    raw in GROUP_CALL_FALLBACKS) {
                    originalContent(event)?.takeUnless { it.has("m.relates_to") }?.let {
                        parseMessengerGroupCallEvent(it, slot.room, event.sender)
                    }
                } else null
                val label = if (call == null) text else {
                    val direction = if (event.isOwn) "Outgoing" else "Incoming"
                    if (call.video) "$direction video call" else "$direction voice call"
                }
                val ringing = call?.takeIf { !event.isOwn && it.isCurrent(slot.room.id, event.sender, slot.ownUserId) }
                return TimelineEntry(MessengerMessage(id, event.sender, label, event.timestamp.toLong(), event.isOwn,
                    delivery, callInvite = ringing, replyToId = replyToId, edited = kind.content.isEdited, forwarded = forwarded,
                    callRecord = original?.has(CALL_INVITE_KEY) == true || groupCall != null || raw in GROUP_CALL_FALLBACKS), groupCall = groupCall)
            }
            if (type is MessageType.Location) {
                if (!slot.room.peerVerified || (slot.room.isGroup && !slot.room.canReadHistory)) return null
                val point = MessengerLocation.parse(type.content.geoUri) ?: return null
                return TimelineEntry(MessengerMessage(id, event.sender, "Shared location", event.timestamp.toLong(),
                    event.isOwn, delivery, replyToId = replyToId, location = point))
            }
            val media = incomingMedia(type, slot.ownUserId.substringAfter(':')) ?: return null
            return TimelineEntry(MessengerMessage(id, event.sender, media.caption, event.timestamp.toLong(), event.isOwn,
                delivery, media.meta, replyToId = replyToId, forwarded = forwarded), media.file)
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
                if (c.verificationPeer == null && c.incoming == null && isOtherLocalUser(c, peer) &&
                    state.value.rooms.any { it.peerId == peer && it.encrypted && it.membership == MessengerMembership.Joined }
                ) {
                    c.incoming = request
                    mutableState.update { it.copy(verification = MessengerVerification(peer, MessengerVerificationStage.Incoming)) }
                }
            }
        }

        override fun didAcceptVerificationRequest() = then {
            if (c.verificationPeer != null) c.verification.startSasVerification()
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
            then {
                c.verificationPeer?.let { peer ->
                    mutableState.update {
                        it.copy(verification = MessengerVerification(peer, MessengerVerificationStage.Compare, symbols, numbers))
                    }
                }
            }
        }

        override fun didFail() = then { finishVerification(c, MessengerVerificationStage.Failed) }
        override fun didCancel() = then {
            if (c.incoming == null && c.verificationPeer != null && c.verification.activeRequestIsCancelled()) {
                finishVerification(c, MessengerVerificationStage.Failed)
            }
        }
        override fun didFinish() = then {
            finishVerification(c, MessengerVerificationStage.Done)
            refresh(c)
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
        val peer = c.verificationPeer ?: c.incoming?.userId ?: return
        c.verificationPeer = null
        c.incoming = null
        mutableState.update { it.copy(verification = MessengerVerification(peer, stage)) }
    }

    private fun closeTimeline(keepSelectedRoomId: String? = null) {
        val old = opened
        opened = null
        if (old != null) {
            synchronized(old) {
                old.closed = true
                old.expiryJob?.cancel()
                old.items.clear()
            }
            old.typingListener?.apply { cancel(); close() }
            old.listener?.apply { cancel(); close() }
            old.timeline.close()
        }
        mutableState.update { it.copy(selectedRoomId = keepSelectedRoomId, messages = emptyList()) }
    }

    private suspend fun disconnect() = withContext(NonCancellable) {
        val old = connection
        connection = null
        incomingCalls.reset()
        groupInvitations.reset()
        closeTimeline()
        if (old != null) {
            old.pendingRecoveryKey?.close()
            old.roomWatch?.cancel()
            old.syncObserver?.apply { cancel(); close() }
            old.backgroundSubscriptions.values.forEach { it.cancel(); it.close() }
            old.backgroundSubscriptions.clear()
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
                    val message = (e as? MessengerFailure)?.message ?: genericError
                    mutableState.update { it.withSavedSessionPresence(sessionStore.exists()).withOperationError(message) }
                    failure
                } finally {
                    mutableState.update { it.withSavedSessionPresence(sessionStore.exists()).copy(busy = false) }
                }
            }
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

    private class Connection(
        val client: Client,
        val sync: SyncService,
        val verification: SessionVerificationController,
        val storeId: String,
        var recoveryConfirmed: Boolean,
    ) {
        var pendingRecoveryKey: SecretStorageKey? = null
        val backgroundSubscriptions = mutableMapOf<String, TaskHandle>()
        val notifiedEvents = linkedSetOf<String>()
        val groupCallOrigins = linkedMapOf<String, GroupCallOrigin>()
        var syncedRoomIds: Set<String>? = null
        var syncObserver: TaskHandle? = null
        var roomWatch: Job? = null
        var verificationPeer: String? = null
        var incoming: IncomingVerification? = null
    }

    // Keep the file key in the selected timeline. UI state contains only displayable metadata.
    private data class GroupCallOrigin(val roomId: String, val sender: String, val deviceId: String)
    private class TimelineEntry(
        val message: MessengerMessage,
        val file: MatrixMediaFile? = null,
        val ticket: ViewOnceTicket? = null,
        val reaction: PrivateReaction? = null,
        val ballot: MessengerPollVote? = null,
        val groupCall: MessengerGroupCallEvent? = null,
    )
    private class PrivateReaction(val target: String, val emoji: String, val active: Boolean)

    private class OpenTimeline(
        val room: MessengerRoom,
        val ownUserId: String,
        val timeline: Timeline,
        val groupCallOrigins: Map<String, GroupCallOrigin>,
        val receipts: ViewOnceReceipts,
    ) {
        val openedHere = mutableSetOf<String>()
        val pollVoters = eligiblePollVoters(room)
        fun matches(current: MessengerRoom) = sameRoomRoster(room, current)

        var visibleLimit = MAX_VISIBLE_MESSAGES
        var reachedStart = false
        var expiryJob: Job? = null
        var nextExpiry: Long? = null
        var typingListener: TaskHandle? = null
        @Volatile var typingUsers: Set<String> = emptySet()
        @Volatile var typingUntil = 0L

        var listener: TaskHandle? = null
        var closed = false
        val items = mutableListOf<TimelineEntry?>()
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
        const val MAX_VISIBLE_MESSAGES = 200
        const val MAX_SEARCH_HISTORY = 5000

        fun sameRoomRoster(room: MessengerRoom, current: MessengerRoom): Boolean = current.id == room.id &&
            current.membership == MessengerMembership.Joined && current.encrypted && current.isGroup == room.isGroup &&
            current.peerId == room.peerId && (!current.isGroup || (current.canReadHistory && current.members == room.members))
    }
}

internal fun canRenderStrictTimelineText(isRemote: Boolean, shield: ShieldState?): Boolean =
    !isRemote || shield == ShieldState.None
