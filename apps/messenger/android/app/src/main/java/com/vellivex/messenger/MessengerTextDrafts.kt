package com.vellivex.messenger

import android.os.SystemClock
import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

internal val LocalTextDrafts = staticCompositionLocalOf<MessengerTextDrafts?> { null }
internal const val TEXT_DRAFT_LIFETIME = 30 * 60_000L
internal const val TEXT_DRAFT_LIMIT = 12

// Titles, private nicknames and unread markers may change without changing who can read a text.
internal data class TextDraftAudience(
    val owner: String, val room: String, val peer: String?, val key: ContactKeyRevision?,
    val comparison: ContactComparison, val group: GroupDeliveryAudience?,
) {
    override fun toString() = "TextDraftAudience(private)"
}

internal fun MessengerRoom.textDraftAudience(owner: String, verifying: String? = null): TextDraftAudience? {
    if (membership != MessengerMembership.Joined || !encrypted || !canPost || !peerVerified ||
        contactKeyChanged || contactComparison.requiresCheck || sharedTextMillis != 0L || sharedTimerUnavailable) return null
    if (verifying != null && (verifying == owner || verifying == peerId || members.any { it.userId == verifying })) return null
    val group = when {
        isGroup -> groupDeliveryAudience(owner) ?: return null
        selfNotes -> if (peerId == null) null else return null
        peerId == null || peerId == owner || contactKeyRevision == null -> return null
        else -> null
    }
    return TextDraftAudience(owner, id, peerId, contactKeyRevision, contactComparison, group)
}

// A send callback can finish after the user switches rooms, returns and writes the same words.
// Share one revision across a restore so acceptance clears only that exact edit.
internal class TextDraftRevision(text: String) {
    var text by mutableStateOf(text)
        private set
    fun clear() { text = "" }
}

internal class MessengerTextDraftEditor {
    var revision by mutableStateOf<TextDraftRevision?>(null)
    var text: String
        get() = revision?.text.orEmpty()
        set(value) { revision = TextDraftRevision(value) }
}

/** Activity session only. Never use a saved-state handle, preference, database or Matrix draft event. */
internal class MessengerTextDrafts(val owner: String, private val now: () -> Long = SystemClock::elapsedRealtime) {
    private class Entry(val audience: TextDraftAudience, val edit: TextDraftRevision, val at: Long,
        var inheritsAccountTimer: Boolean)
    private val entries = mutableStateMapOf<String, Entry>()
    var generation by mutableIntStateOf(0)
        private set

    private fun Entry.current(): Boolean = edit.text.isNotBlank() && (now() - at) in 0L until TEXT_DRAFT_LIFETIME

    fun has(room: MessengerRoom, verifying: String? = null): Boolean {
        val entry = entries[room.id] ?: return false
        return entry.current() && entry.audience == room.textDraftAudience(owner, verifying)
    }

    fun sync(audience: TextDraftAudience, editor: MessengerTextDraftEditor, session: Int,
        defaultTimer: ChatTimerChoice?, reply: Boolean, timerOverride: Boolean, imported: Boolean,
        inheritsAccountTimer: Boolean = true) {
        if (session != generation || audience.owner != owner) return
        val room = audience.room
        val old = entries[room]
        if (old != null && (old.audience != audience || !old.current())) discard(room)
        // Wait for the local timer before restoring. A user edit made while it loads takes precedence.
        if (defaultTimer == null && editor.revision == null && !reply && !timerOverride && !imported) return
        if (reply || timerOverride || imported || defaultTimer == null || defaultTimer.duration != null) {
            entries.remove(room)
            return
        }
        val saved = entries[room]
        if (editor.revision == null) {
            if (saved != null) editor.revision = saved.edit
            return
        }
        val edit = requireNotNull(editor.revision)
        if (saved?.edit === edit) {
            saved.inheritsAccountTimer = inheritsAccountTimer
            return
        }
        val body = edit.text
        if (body.isBlank() || body.length > 4096 || body.encodeToByteArray().size > 4096 ||
            messengerTransferName(body) != null) {
            entries.remove(room)
            return
        }
        if (saved == null && entries.size >= TEXT_DRAFT_LIMIT) discard(entries.values.minBy { it.at }.audience.room)
        entries[room] = Entry(audience, edit, now(), inheritsAccountTimer)
    }

    private fun discard(room: String) { entries.remove(room)?.edit?.clear() }

    fun discardInherited() {
        entries.values.filter { it.inheritsAccountTimer }.forEach { discard(it.audience.room) }
    }

    fun clear() {
        generation++
        entries.values.forEach { it.edit.clear() }
        entries.clear()
    }

    fun prune(state: MessengerState) {
        if (state.userId != owner || state.recovery != MessengerRecovery.Ready ||
            state.connection == MessengerConnection.SignedOut) {
            clear()
            return
        }
        if (entries.isEmpty()) return
        val rooms = state.rooms.associateBy { it.id }
        entries.keys.toList().forEach { id ->
            val room = rooms[id]
            if (room == null || !has(room, state.verification?.userId) ||
                room.isGroup && state.connection != MessengerConnection.Synced)
                discard(id)
        }
    }

    suspend fun expire() {
        snapshotFlow { entries.values.minOfOrNull { it.at } }.collectLatest { oldest ->
            if (oldest != null) {
                delay((TEXT_DRAFT_LIFETIME - (now() - oldest)).coerceAtLeast(0L))
                entries.values.filterNot { it.current() }.forEach { discard(it.audience.room) }
            }
        }
    }
}

@Composable
internal fun rememberMessengerTextDrafts(state: MessengerState,
    register: (MessengerTextDrafts?) -> Unit): MessengerTextDrafts? {
    val owner = state.userId?.takeIf { state.recovery == MessengerRecovery.Ready &&
        state.connection != MessengerConnection.SignedOut }
    val drafts = remember(owner) { owner?.let { MessengerTextDrafts(it) } }
    DisposableEffect(drafts) {
        register(drafts)
        onDispose { drafts?.clear(); register(null) }
    }
    LaunchedEffect(drafts) { drafts?.expire() }
    SideEffect { drafts?.prune(state) }
    return drafts
}
