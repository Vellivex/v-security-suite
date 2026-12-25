package com.vellivex.messenger

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal const val QUICK_REPLY_LIFETIME = 5 * 60_000L

// A remote input result is text only. Recipient, identity, event and title are
// taken from a previously decrypted SDK event, never from the fill-in Intent.
internal class QuickReplyTarget private constructor(
    private val audience: TextDraftAudience, private val title: String, val event: String, val sentAt: Long,
) {
    val account get() = audience.owner
    val room get() = audience.room
    val sender get() = requireNotNull(audience.peer)
    // Some contacts have no profile name. Never write a raw account identifier
    // into the system notification, even for an opted-in unlocked preview.
    val label = if (title == sender.substringBefore(':').removePrefix("@") && title.startsWith("vx_") && title.length == 35)
        "Verified contact · " + title.takeLast(6) else title

    fun fresh(now: Long) = sentAt > 0 && sentAt in (now - QUICK_REPLY_LIFETIME + 1)..(now + 30_000L)

    fun matches(info: MessengerRoom): Boolean =
        info.title == title && info.textDraftAudience(account) == audience

    fun matches(state: MessengerState): Boolean {
        if (state.userId != account || !state.hasSavedSession || state.recovery != MessengerRecovery.Ready ||
            state.connection != MessengerConnection.Synced) return false
        // A duplicated public name is ambiguous in a one-line notification.
        val current = state.rooms.singleOrNull { it.id == room } ?: return false
        if (state.rooms.any { other -> other.id != room && (other.title.trim().equals(label, ignoreCase = true) ||
                (label != title && other.title.endsWith(title.takeLast(6), ignoreCase = true))) }) return false
        return matches(current) && current.textDraftAudience(account, state.verification?.userId) == audience
    }

    companion object {
        fun from(account: String, info: MessengerRoom, sender: String, event: String, sentAt: Long,
            now: Long = System.currentTimeMillis()): QuickReplyTarget? {
            if (!verifiedDeliveryPeer(info, account, sender) || !validPollEventId(event) || info.id.isBlank() ||
                info.title.isBlank() || info.title != info.title.trim() || info.title.length > 60 ||
                info.title.any { it.isISOControl() || it in "@:\u2028\u2029" ||
                    Character.getType(it) == Character.FORMAT.toInt() }) return null
            val audience = info.textDraftAudience(account) ?: return null
            return QuickReplyTarget(audience, info.title, event, sentAt).takeIf { it.fresh(now) }
        }
    }
}

internal fun validQuickReplyText(text: String): Boolean =
    text.length in 1..4096 && text.isNotBlank() && text.none { it.isISOControl() && it !in "\n\r\t" } &&
        Charsets.UTF_8.newEncoder().canEncode(text) && text.encodeToByteArray().size <= 4096 &&
        messengerTransferName(text) == null

internal class QuickReplyTicket(val target: QuickReplyTarget, val issued: Long) {
    private val nonce = UUID.randomUUID().toString()
    val action = "com.vellivex.messenger.action.REPLY.$nonce"
    val resultKey = "reply-$nonce"
    var consumed = false

    fun current(now: Long, elapsed: Long) = target.fresh(now) && elapsed - issued in 0L until QUICK_REPLY_LIFETIME
}

// One visible incoming message, one unguessable action. Each post gets a
// distinct PendingIntent identity AND result key. Never update an older action
// to point to a different chat while someone is typing into System UI.
internal class QuickReplyTickets {
    private var active: QuickReplyTicket? = null

    @Synchronized fun issue(target: QuickReplyTarget, elapsed: Long): QuickReplyTicket =
        QuickReplyTicket(target, elapsed).also { active = it }

    @Synchronized fun claim(action: String?): QuickReplyTicket? {
        val ticket = active ?: return null
        if (ticket.consumed || ticket.action != action) return null
        ticket.consumed = true
        return ticket
    }

    @Synchronized fun current(ticket: QuickReplyTicket) = active === ticket
    @Synchronized fun target() = active?.target
    @Synchronized fun invalidate() { active = null }
    @Synchronized fun invalidateFor(account: String, room: String) {
        val target = active?.target ?: return
        if (target.account == account && target.room == room) active = null
    }

    @Synchronized fun finish(ticket: QuickReplyTicket): Boolean {
        if (active !== ticket) return false
        active = null
        return true
    }
}

internal object MessengerQuickReply {
    private val tickets = QuickReplyTickets()
    private const val ID = MessengerBackgroundSyncService.INCOMING_MESSAGE_NOTIFICATION_ID
    fun invalidate() = tickets.invalidate()
    fun invalidateFor(account: String, room: String) = tickets.invalidateFor(account, room)
    fun target() = tickets.target()

    fun unlocked(context: Context): Boolean {
        val lock = context.getSystemService(KeyguardManager::class.java) ?: return false
        return lock.isDeviceSecure && !lock.isDeviceLocked && !lock.isKeyguardLocked &&
            context.getSystemService(PowerManager::class.java)?.isInteractive == true
    }

    fun action(context: Context, target: QuickReplyTarget): NotificationCompat.Action {
        val ticket = tickets.issue(target, SystemClock.elapsedRealtime())
        // Only this non-exported, explicit broadcast accepts mutable remote input.
        val intent = Intent(context, MessengerQuickReplyReceiver::class.java)
            .setPackage(context.packageName).setAction(ticket.action)
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val reply = PendingIntent.getBroadcast(context, ID, intent, mutable or PendingIntent.FLAG_ONE_SHOT)
        val input = RemoteInput.Builder(ticket.resultKey).setLabel("Reply to " + target.label)
            .setAllowFreeFormInput(true).build()
        return NotificationCompat.Action.Builder(0, "Reply", reply).addRemoteInput(input)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setAllowGeneratedReplies(false).setAuthenticationRequired(true).build()
    }

    fun claim(intent: Intent) = tickets.claim(intent.action)

    private fun stillPosted(app: MessengerApplication, ticket: QuickReplyTicket): Boolean {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled() || !MessengerBackgroundSyncService.channelEnabled(manager,
                MessengerBackgroundSyncService.INCOMING_MESSAGES_CHANNEL)) return false
        return manager.activeNotifications.any {
            it.id == ID && it.tag == null && it.notification.visibility == Notification.VISIBILITY_SECRET &&
                it.notification.flags and Notification.FLAG_LOCAL_ONLY != 0 &&
                it.notification.timeoutAfter in 1L..QUICK_REPLY_LIFETIME &&
                it.notification.actions?.singleOrNull()?.remoteInputs?.singleOrNull()?.resultKey == ticket.resultKey
        }
    }

    // Check before reading RemoteInput, again before sending, and before posting
    // a result. A recording cover stays in force until the user returns explicitly.
    private fun permitsReply(app: MessengerApplication, ticket: QuickReplyTicket): Boolean =
        MessengerBackgroundSyncService.running.value && !app.screenGuard.blocked &&
            !app.emergency.phase().blocksMessenger && !app.emergency.lock.enabled &&
            !app.emergency.lock.quietUntilPin && unlocked(app) && app.repository.state.value.userId == ticket.target.account &&
            app.alertPreferences.enabled.value && app.alertPreferences.messagesAllowedNow() &&
            !app.alertPreferences.isMuted(ticket.target.account, ticket.target.room) &&
            app.alertPreferences.quickRepliesAllowed(ticket.target.account, ticket.target.room)

    fun available(app: MessengerApplication, ticket: QuickReplyTicket): Boolean =
        permitsReply(app, ticket) && stillPosted(app, ticket) && tickets.current(ticket) &&
            ticket.current(System.currentTimeMillis(), SystemClock.elapsedRealtime())

    @SuppressLint("MissingPermission") // Recheck the posted action and notification permission immediately below.
    fun finish(app: MessengerApplication, ticket: QuickReplyTicket, confirmed: Boolean) {
        if (!tickets.finish(ticket) || !stillPosted(app, ticket)) return
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        if (!permitsReply(app, ticket)) {
            manager.cancel(ID)
            return
        }
        // Clear System UI's spinner without posting the text back to Android or
        // claiming a failed network response means the server rejected the send.
        val status = if (confirmed) "Reply sent" else "Reply unconfirmed. Check the chat before trying again."
        val update = MessengerBackgroundSyncService.incomingNotification(app, status, quietUpdate = true)
        manager.notify(ID, update)
    }
}

class MessengerQuickReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ticket = MessengerQuickReply.claim(intent) ?: return
        val app = context.applicationContext as MessengerApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main.immediate).launch {
            var confirmed = false
            try {
                if (!MessengerQuickReply.available(app, ticket)) return@launch
                val input = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(ticket.resultKey) ?: return@launch
                if (input.length !in 1..4096) return@launch
                val text = input.toString()
                // No queued job, draft store or repeat send after a timeout.
                confirmed = withTimeoutOrNull(8_000L) {
                    app.repository.sendQuickReply(ticket.target, text) { MessengerQuickReply.available(app, ticket) }
                } == true
            } catch (_: Exception) {
                // Invalid input or a vanished session produces no retry or sensitive log.
            } finally {
                try { MessengerQuickReply.finish(app, ticket, confirmed) }
                catch (_: RuntimeException) { /* The notification may already be gone. */ }
                finally { pending.finish() }
            }
        }
    }
}
