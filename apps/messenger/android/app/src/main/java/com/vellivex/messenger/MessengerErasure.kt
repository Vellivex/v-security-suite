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
    private val scheduleForTest: ((ErasurePhase, Boolean) -> Unit)? = null,
) {
    private val app = context.applicationContext
    private val file = ErasureTicketFile(app, namespace)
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
        if (t.phase == ErasurePhase.Preparing || t.phase == ErasurePhase.Armed) requireOwner(t, owner())
        return t
    }

    fun phase(): ErasurePhase = synchronized(disk) {
        try { readForOwner().phase } catch (_: Exception) { ErasurePhase.Unavailable }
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
        try { action() } finally { synchronized(disk) { signingOut.remove(namespace) } }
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

    /** The Activity must authenticate the emergency PIN first. No network access occurs here. */
    fun beginErase(): Unit = safe {
        val phase = synchronized(disk) {
            val t = readForOwner()
            if (t.phase == ErasurePhase.Armed) {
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
            check(file.read().phase == ErasurePhase.Completed)
            save(ErasureTicket(ErasurePhase.Off))
        }
    }

    /** Returns true when scheduling has reached a terminal result. */
    fun submitPending(): Boolean {
        val t = synchronized(disk) { file.read() }
        if (t.phase != ErasurePhase.PendingServer) return true
        val next = try {
            val state = http.post(t.origin, "execute", JSONObject().put("credential", t.credential)).getString("state")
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
            if (file.read() == t) save(if (next == ErasurePhase.Completed) ErasureTicket(next) else t.copy(phase = next))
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
