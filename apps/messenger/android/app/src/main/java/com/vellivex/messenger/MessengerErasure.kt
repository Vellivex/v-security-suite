package com.vellivex.messenger

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.security.SecureRandom
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.Session

/** Blocking operations. The UI calls these on Dispatchers.IO. */
internal class MessengerErasure(
    context: Context,
    private val namespace: String = "default",
    private val hardened: MessengerHardenedAccess = MessengerHardenedAccess(context, namespace),
    private val scheduleClosureCheck: (Boolean) -> Unit = { replace ->
        check(namespace == "default")
        MessengerErasureWork.enqueueClosureCheck(context.applicationContext, replace)
    },
    private val scheduleForTest: ((ErasurePhase, Boolean) -> Unit)? = null,
) {
    private val app = context.applicationContext
    private val file = ErasureTicketFile(app, namespace)
    private val closureDraft = ErasureTicketFile(app, namespace, closureDraft = true)
    private val pin = MessengerAppLockStore(app, if (namespace == "default") "primary" else namespace)
    private val sessions = MessengerSessionStore(app, namespace)
    private val http = MessengerErasureHttp(app)


    companion object {
        private val disk = Any()
        private val enrollment = Any()
        private val signingOut = mutableSetOf<String>()
        private val changes = MutableStateFlow(0L)
        val revision: StateFlow<Long> = changes.asStateFlow()
    }

    private fun save(ticket: ErasureTicket) {
        file.write(ticket)
        changes.value += 1
    }

    private fun owner(): Session {
        val stored = sessions.read() ?: throw MessengerFailure("Sign in on this phone to manage account erasure.")
        stored.storeKey.fill(0)
        return stored.session
    }

    private fun requireOwner(ticket: ErasureTicket, session: Session) {
        if (session.userId != ticket.userId || session.deviceId != ticket.deviceId || session.homeserverUrl != ticket.origin)
            throw MessengerFailure("This erasure setup belongs to a different sign-in.")
    }

    private fun readForOwner(): ErasureTicket {
        val t = file.read()
        if (t.phase == ErasurePhase.Preparing || t.phase == ErasurePhase.Armed) {
            // A committed PIN handoff is sufficient to finish after the session has been removed.
            if (!(t.phase == ErasurePhase.Armed && pin.emergencyPending && !sessions.exists())) requireOwner(t, owner())
        }
        return t
    }

    fun phase(): ErasurePhase = synchronized(disk) {
        try { readForOwner().phase } catch (_: Exception) { ErasurePhase.Unavailable }
    }

    fun hardenedUntil(userId: String): Long? = hardened.validUntil(userId)

    private fun requireHardened(userId: String) {
        if (hardenedUntil(userId) == null) throw MessengerFailure("Check Hardened access in Messenger to set up an emergency PIN.")
    }

    /** The disk lock also serializes this decision with normal sign-out and changes to the grant. */
    fun unlock(pinCode: String): MessengerUnlockResult = synchronized(disk) {
        val current = try { readForOwner() } catch (_: Exception) { return@synchronized MessengerUnlockResult.Denied }
        if (current.phase.blocksMessenger || pin.emergencyPending) return@synchronized MessengerUnlockResult.Denied
        if (current.phase == ErasurePhase.Armed && pin.emergencyEnabled) {
            hardened.withValidReceipt(current.userId) { pin.unlock(pinCode) }?.let { result ->
                // Interrupt outgoing copies as soon as App Lock commits the authenticated handoff,
                // even if writing the next ticket or enqueuing its worker must be retried.
                if (result == MessengerUnlockResult.Emergency) changes.value += 1
                return@synchronized result
            }
        }
        pin.unlock(pinCode, acceptEmergency = false)
    }

    internal fun permitsSessionAccess(): Boolean = synchronized(disk) {
        try {
            !pin.emergencyPending && readForOwner().phase in setOf(ErasurePhase.Off, ErasurePhase.Preparing, ErasurePhase.Armed)
        } catch (_: Exception) { false }
    }

    internal suspend fun withNormalSignOut(action: suspend () -> Unit) {
        synchronized(disk) {
            if (phase() != ErasurePhase.Off || pin.emergencyEnabled || pin.emergencyPending || !signingOut.add(namespace))
                throw MessengerFailure("Turn off Emergency PIN in App Lock and finish any erasure request before signing out.")
        }
        try {
            action()
            synchronized(disk) {
                if (!sessions.exists()) closureDraft.clearClosureDraft()
            }
        } finally { synchronized(disk) { signingOut.remove(namespace) } }
    }

    fun pendingChallenge(action: String): String? = safe {
        synchronized(disk) { readForOwner().takeIf { it.action == action }?.challenge?.takeIf { it.isNotEmpty() } }
    }

    fun capabilityAvailable(): Boolean = try {
        val s = owner()
        http.post(s.homeserverUrl, "status", JSONObject(), s.accessToken).optString("state") in setOf("armed", "unarmed", "pending")
    } catch (_: Exception) { false }

    fun beginEnrollment(email: String): String = start("enroll", email)
    fun beginRevocation(email: String): String = start("revoke", email)

    private fun start(action: String, email: String): String = safe {
        synchronized(enrollment) {
            if (!isValidMessengerEmail(email.trim())) throw MessengerFailure("Enter the email address for this account.")
            val s = owner()
            if (action == "enroll") requireHardened(s.userId)
            val ticket = synchronized(disk) {
                if (namespace in signingOut) throw MessengerFailure("Sign-out is in progress.")
                val current = file.read()
                if (action == "enroll" && current.phase == ErasurePhase.Off) {
                    val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
                    val credential = try {
                        Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)
                    } finally { bytes.fill(0) }
                    ErasureTicket(ErasurePhase.Preparing, s.homeserverUrl, credential, s.userId, s.deviceId).also(::save)
                } else {
                    requireOwner(current, s)
                    check(if (action == "enroll") current.phase == ErasurePhase.Preparing else
                        current.phase == ErasurePhase.Armed || current.phase == ErasurePhase.Preparing)
                    current
                }
            }
            val challenge = http.post(ticket.origin, "request", JSONObject().put("action", action).put("email", email.trim()),
                s.accessToken).getString("challenge_id")
            check(challenge.length in 1..256)
            synchronized(disk) {
                check(file.read() == ticket)
                requireOwner(ticket, owner())
                save(ticket.copy(action = action, challenge = challenge, confirming = false))
            }
            challenge
        }
    }

    fun finishEnrollment(challenge: String, emailCode: String) = confirm("enroll", challenge, emailCode)
    fun finishRevocation(challenge: String, emailCode: String) = confirm("revoke", challenge, emailCode)

    private fun confirm(action: String, challenge: String, code: String): Unit = safe {
        synchronized(enrollment) {
            if (!code.matches(Regex("[0-9]{8}"))) throw MessengerFailure("Enter the eight-digit email code.")
            val s = owner()
            if (action == "enroll") requireHardened(s.userId)
            val previous = synchronized(disk) {
                val t = file.read()
                requireOwner(t, s)
                check(t.action == action && t.challenge == challenge && challenge.isNotEmpty())
                save(t.copy(confirming = true, submitted = t.submitted || action == "enroll"))
                t
            }
            val ticket = previous.copy(confirming = true, submitted = previous.submitted || action == "enroll")
            val body = JSONObject().put("action", action).put("challenge_id", challenge).put("code", code)
            if (action == "enroll") body.put("credential", ticket.credential)
            val expected = if (action == "enroll") "armed" else "unarmed"
            val result = try {
                http.post(ticket.origin, "confirm", body, s.accessToken)
            } catch (error: ErasureHttpFailure) {
                if (error.status in setOf(400, 401, 403, 429)) synchronized(disk) {
                    // An explicit rejection did not register this submission. Preserve any older ambiguous attempt.
                    if (file.read() == ticket) save(previous)
                }
                throw error
            }
            check(result.getString("state") == expected)
            synchronized(disk) {
                check(file.read() == ticket)
                requireOwner(ticket, owner())
                save(if (action == "enroll") ticket.copy(phase = ErasurePhase.Armed, action = "", challenge = "", confirming = false)
                    else ErasureTicket(ErasurePhase.Off))
            }
        }
    }

    fun cancelEnrollment(): Unit = safe {
        synchronized(enrollment) {
            synchronized(disk) {
                val t = readForOwner()
                if (t.phase != ErasurePhase.Off) {
                    if (t.phase != ErasurePhase.Preparing || t.submitted)
                        throw MessengerFailure("Confirm or revoke the existing erasure setup first.")
                    save(ErasureTicket(ErasurePhase.Off))
                }
            }
        }
    }

    /** Resolves a lost confirmation response for this device's exact credential. */
    fun reconcileEnrollment(): ErasurePhase = safe {
        synchronized(enrollment) {
            val t = synchronized(disk) { readForOwner() }
            if (t.phase != ErasurePhase.Preparing && t.phase != ErasurePhase.Armed) return@synchronized t.phase
            val s = owner()
            requireOwner(t, s)
            val state = http.post(t.origin, "status", JSONObject().put("credential", t.credential), s.accessToken)
                .getString("state")
            synchronized(disk) {
                check(file.read() == t)
                requireOwner(t, owner())
                when {
                    state == "armed" && t.phase == ErasurePhase.Preparing && t.action != "revoke" ->
                        save(t.copy(phase = ErasurePhase.Armed, action = "", challenge = "", confirming = false))
                    state == "unarmed" && t.action == "revoke" && t.confirming -> save(ErasureTicket(ErasurePhase.Off))
                    state == "unarmed" && t.phase == ErasurePhase.Armed && t.action.isEmpty() -> save(ErasureTicket(ErasurePhase.Off))
                    state !in setOf("armed", "unarmed") -> throw MessengerFailure("The server could not confirm the erasure setup.")
                }
                file.read().phase
            }
        }
    }

    fun voluntarySetup(userId: String): ErasureTicket? = synchronized(disk) {
        val session = owner()
        closureDraft.read().takeIf { it.phase == ErasurePhase.Preparing && it.userId == userId &&
            it.userId == session.userId && it.deviceId == session.deviceId && it.origin == session.homeserverUrl }
    }

    fun uploadErasurePreview(userId: String): Boolean {
        val session = owner()
        check(session.userId == userId)
        return http.post(session.homeserverUrl, "status", JSONObject(), session.accessToken)
            .optBoolean("upload_erasure_preview", false)
    }

    fun profileReplacementAvailable(userId: String): Boolean = safe {
        val session = owner()
        check(session.userId == userId)
        val response = http.post(session.homeserverUrl, "status", JSONObject(), session.accessToken)
        val current = owner()
        check(current.userId == userId && current.deviceId == session.deviceId && current.homeserverUrl == session.homeserverUrl)
        response.opt("replace_profile_v1") == true && response.opt("state") == "unarmed"
    }

    fun requestVoluntaryClosure(userId: String, email: String, removeUploads: Boolean = false): String =
        requestVoluntaryAction(userId, email, if (removeUploads) "close_with_uploads" else "close")

    fun requestProfileReplacement(userId: String, email: String): String =
        requestVoluntaryAction(userId, email, PROFILE_REPLACEMENT)

    private fun requireReplacement(userId: String) {
        if (phase() != ErasurePhase.Off || hardenedUntil(userId) == null || !pin.enabled)
            throw MessengerFailure("Check App Lock, emergency deletion and Hardened access before replacing your profile.")
    }

    private fun requestVoluntaryAction(userId: String, email: String, action: String): String = safe {
        synchronized(enrollment) {
            if (!isValidMessengerEmail(email.trim())) throw MessengerFailure("Enter your account email.")
            val session = owner()
            check(session.userId == userId)
            val replacement = action == PROFILE_REPLACEMENT
            if (replacement) {
                requireReplacement(userId)
                if (!profileReplacementAvailable(userId)) throw MessengerFailure("Keeping this email is unavailable.")
            }
            val earlier = voluntarySetup(userId)
            if (earlier?.submitted == true && earlier.action != action && reconcileVoluntaryClosure())
                throw MessengerFailure("Your earlier request has already been accepted.")
            val draft = synchronized(disk) {
                check(namespace !in signingOut && !phase().blocksMessenger && !pin.emergencyPending)
                val previous = voluntarySetup(userId)
                previous?.takeIf { it.action == action } ?: run {
                    val random = ByteArray(32).also(SecureRandom()::nextBytes)
                    val receipt = try {
                        Base64.encodeToString(random, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)
                    } finally { random.fill(0) }
                    ErasureTicket(ErasurePhase.Preparing, session.homeserverUrl, receipt, userId, session.deviceId, action)
                }
            }
            val body = JSONObject().put("email", email.trim())
            if (!replacement) body.put("action", action)
            val route = if (replacement) "replace-v1/request" else "request"
            val id = http.post(session.homeserverUrl, route, body, session.accessToken).getString("challenge_id")
            check(id.length in 1..256)
            synchronized(disk) {
                requireOwner(draft, owner())
                check(namespace !in signingOut && !phase().blocksMessenger && !pin.emergencyPending)
                closureDraft.write(draft.copy(challenge = id))
            }
            id
        }
    }

    fun confirmVoluntaryClosure(userId: String, challenge: String, code: String) =
        confirmVoluntaryAction(userId, challenge, code, false)

    fun confirmProfileReplacement(userId: String, challenge: String, code: String) =
        confirmVoluntaryAction(userId, challenge, code, true)

    private fun confirmVoluntaryAction(userId: String, challenge: String, code: String, replacement: Boolean): Unit = safe {
        synchronized(enrollment) {
            val session = owner()
            val draft = synchronized(disk) {
                check(namespace !in signingOut && !phase().blocksMessenger && !pin.emergencyPending)
                val saved = checkNotNull(voluntarySetup(userId))
                requireOwner(saved, session)
                if (replacement) {
                    check(saved.action == PROFILE_REPLACEMENT)
                    requireReplacement(userId)
                } else check(saved.action == "close" || saved.action == "close_with_uploads")
                check(challenge.isNotEmpty() && challenge == saved.challenge && code.matches(Regex("[0-9]{8}")))
                saved.copy(submitted = true).also(closureDraft::write)
            }
            // Queue only a receipt check. If Android cannot schedule it now, launch repairs the
            // durable handoff. No worker can submit consent or create a deletion authorization.
            runCatching { scheduleClosureCheck(true) }
            try {
                val body = JSONObject().put("challenge_id", challenge).put("code", code).put("credential", draft.credential)
                if (replacement) {
                    body.put("consent", "retire_profile_keep_email_and_billing_v1")
                    http.post(draft.origin, "replace-v1/confirm", body, session.accessToken)
                } else {
                    body.put("action", draft.action)
                    check(http.post(draft.origin, "confirm", body, session.accessToken).getString("state") == "pending")
                }
                adoptVoluntaryClosure(draft)
            } catch (error: Exception) {
                // A lost reply or revoked token can follow a successful commit. The random receipt
                // can only match this operation once the service has accepted the deletion OTP.
                if (!reconcileVoluntaryClosure()) throw error
            }
        }
    }

    fun resumeVoluntaryClosureCheck() {
        if (synchronized(disk) { closureDraft.read().submitted }) scheduleClosureCheck(false)
    }

    /** A successful retirement invalidates the old bearer. Only query its already submitted
     * receipt here. Never request a code or submit consent from an access or recovery check. */
    fun reconcileProfileReplacement(userId: String): Boolean = synchronized(enrollment) {
        val draft = voluntarySetup(userId)
        draft?.action == PROFILE_REPLACEMENT && draft.submitted && reconcileVoluntaryClosure()
    }

    /** A dropped confirmation can still be committing when the first receipt check returns
     * 403. Allow two more checks with WorkManager backoff. Never replay the confirmation. */
    fun checkSubmittedClosure(attempt: Int): Boolean = synchronized(enrollment) {
        if (reconcileVoluntaryClosure() || attempt >= 2) return@synchronized true
        val draft = synchronized(disk) { closureDraft.read() }
        !(draft.submitted && draft.action == PROFILE_REPLACEMENT)
    }

    fun reconcileVoluntaryClosure(): Boolean = synchronized(enrollment) {
        val draft = synchronized(disk) { closureDraft.read() }
        if (draft.phase == ErasurePhase.Off || !draft.submitted) return@synchronized false
        try {
            check(draft.action in setOf("close", "close_with_uploads", PROFILE_REPLACEMENT))
            http.post(draft.origin, if (draft.action == PROFILE_REPLACEMENT) "replace-v1/status" else "execute",
                JSONObject().put("credential", draft.credential))
        } catch (error: ErasureHttpFailure) {
            if (error.status == 403) return@synchronized false
            throw error
        }
        adoptVoluntaryClosure(draft)
        true
    }

    private fun adoptVoluntaryClosure(draft: ErasureTicket) {
        val needsPurge = synchronized(disk) {
            if (closureDraft.read() != draft) return@synchronized false
            val current = sessions.read()
            val same = try { current?.session?.let { it.userId == draft.userId && it.deviceId == draft.deviceId &&
                it.homeserverUrl == draft.origin } == true } finally { current?.storeKey?.fill(0) }
            val primary = file.read()
            // A sign-out or an intervening account change must never clear another user's local data.
            if (same && !primary.phase.blocksMessenger && !pin.emergencyPending && namespace in signingOut)
                throw IOException("Sign-out is in progress.")
            val adopt = same && !primary.phase.blocksMessenger && !pin.emergencyPending
            if (adopt) save(ErasureTicket(ErasurePhase.LocalPurgeRequired, draft.origin, draft.credential,
                action = if (draft.action == PROFILE_REPLACEMENT) PROFILE_REPLACEMENT else "", voluntary = true))
            if (adopt || !same || primary.phase.blocksMessenger) closureDraft.clearClosureDraft()
            adopt
        }
        if (needsPurge) try { enqueue(ErasurePhase.LocalPurgeRequired) } catch (_: Exception) { }
    }

    fun isVoluntaryClosure(): Boolean = synchronized(disk) { file.read().voluntary }

    fun isProfileReplacement(): Boolean = synchronized(disk) {
        file.read().let { it.voluntary && it.action == PROFILE_REPLACEMENT }
    }

    /** The Activity must authenticate the emergency PIN first. No network access occurs here. */
    fun beginErase(): Unit = safe {
        val phase = synchronized(disk) {
            val t = readForOwner()
            if (t.phase == ErasurePhase.Armed) {
                // This durable PIN decision was already authorized. Completion must survive expiry.
                check(pin.emergencyPending)
                // Erasure workers need only the origin and the deletion-only credential.
                save(ErasureTicket(ErasurePhase.LocalPurgeRequired, t.origin, t.credential))
                ErasurePhase.LocalPurgeRequired
            } else {
                check(t.phase in setOf(ErasurePhase.LocalPurgeRequired, ErasurePhase.PendingServer,
                    ErasurePhase.NeedsAttention, ErasurePhase.Completed))
                t.phase
            }
        }
        // The durable trigger is enough to let the foreground coordinator purge immediately.
        // A scheduler startup failure is reconciled on the next app start.
        try { enqueue(phase) } catch (_: Exception) { }
    }

    fun localPurgeCompleted(): Unit = safe {
        val phase = synchronized(disk) {
            val t = file.read()
            if (t.phase == ErasurePhase.LocalPurgeRequired) {
                closureDraft.clearClosureDraft()
                save(t.copy(phase = ErasurePhase.PendingServer))
                ErasurePhase.PendingServer
            } else {
                check(t.phase in setOf(ErasurePhase.PendingServer, ErasurePhase.NeedsAttention, ErasurePhase.Completed))
                t.phase
            }
        }
        enqueue(phase)
    }

    fun resumePending() { enqueue(phase()) }

    fun retryServer(): Unit = safe {
        synchronized(disk) {
            val t = file.read()
            check(t.phase == ErasurePhase.NeedsAttention || t.phase == ErasurePhase.PendingServer)
            if (t.phase == ErasurePhase.NeedsAttention) save(t.copy(phase = ErasurePhase.PendingServer))
        }
        enqueue(ErasurePhase.PendingServer, replace = true)
    }

    fun dismissCompleted(): Unit = safe {
        synchronized(disk) {
            val current = file.read().phase
            if (current == ErasurePhase.Off) return@synchronized
            check(current == ErasurePhase.Completed)
            save(ErasureTicket(ErasurePhase.Off))
        }
    }

    /** Returns true when scheduling has reached a terminal result. */
    fun submitPending(): Boolean {
        val t = synchronized(disk) { file.read() }
        if (t.phase != ErasurePhase.PendingServer) return true
        val next = try {
            val route = if (t.voluntary && t.action == PROFILE_REPLACEMENT) "replace-v1/status" else "execute"
            val state = http.post(t.origin, route, JSONObject().put("credential", t.credential)).getString("state")
            if (state == "complete") ErasurePhase.Completed else return false
        } catch (e: ErasureHttpFailure) {
            if (e.status in setOf(408, 425, 429) || e.status in 500..599) return false
            ErasurePhase.NeedsAttention
        } catch (_: IOException) {
            return false
        } catch (_: Exception) {
            ErasurePhase.NeedsAttention
        }
        synchronized(disk) {
            if (file.read() == t) save(if (next == ErasurePhase.Completed) ErasureTicket(next, action = t.action, voluntary = t.voluntary) else t.copy(phase = next))
        }
        return true
    }

    private fun enqueue(phase: ErasurePhase, replace: Boolean = false) {
        if (phase != ErasurePhase.LocalPurgeRequired && phase != ErasurePhase.PendingServer) return
        if (scheduleForTest != null) scheduleForTest.invoke(phase, replace)
        else {
            check(namespace == "default")
            MessengerErasureWork.enqueue(app, phase, replace)
        }
    }

    private inline fun <T> safe(block: () -> T): T = try { block() }
    catch (e: MessengerFailure) { throw e }
    catch (e: ErasureHttpFailure) { throw MessengerFailure(when (e.status) {
        401, 403 -> "The server rejected that verification. Check the account and email code."
        429 -> "Too many attempts. Wait before trying again."
        else -> "The service could not confirm the request. Check your connection and try again."
    }) }
    catch (_: Exception) { throw MessengerFailure("Could not confirm or save the erasure settings. Try again.") }
}
