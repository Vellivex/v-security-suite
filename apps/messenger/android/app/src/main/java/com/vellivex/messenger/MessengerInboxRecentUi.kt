package com.vellivex.messenger

import android.app.KeyguardManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Only the resumed, unlocked conversation list owns these strings. The app lock
 * removes this composition completely. Reads use the existing SDK cache, with
 * no pagination, read receipts, notification text or disk index.
 */
@Composable
internal fun rememberInboxRecent(state: MessengerState, inbox: InboxController?): Map<String, InboxRecent> {
    if (inbox == null || inbox.value == null || state.userId != inbox.owner ||
        state.recovery != MessengerRecovery.Ready || state.connection == MessengerConnection.SignedOut ||
        state.selectedRoomId != null) return emptyMap()
    val repository = inbox.repository
    val owner = inbox.owner
    val showText = !LocalHoldToRead.current && !inbox.previewsHidden
    val safety by repository.blockSync.collectAsStateWithLifecycle()
    val rows = remember(inbox, safety.revision, showText) { mutableStateMapOf<String, InboxRecent>() }
    val context = LocalContext.current
    var visible by remember(inbox) { mutableStateOf(false) }
    var generation by remember(inbox) { mutableIntStateOf(0) }
    LifecycleResumeEffect(inbox, safety.revision, showText) {
        visible = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
            context.getSystemService(PowerManager::class.java)?.isInteractive == true
        onPauseOrDispose {
            visible = false
            generation++
            rows.clear()
        }
    }
    if (!visible) return emptyMap()

    val live by rememberUpdatedState(state)
    val epoch = generation
    LaunchedEffect(inbox, safety.revision, showText, epoch) {
        val wake = Channel<Unit>(Channel.CONFLATED)
        // Coalesce rapid sync batches. Never run a second reader for one chat
        // or block the account while waiting for a callback from another room.
        val due = linkedMapOf<String, Long>()
        fun request(id: String, settle: Boolean = false) {
            due[id] = SystemClock.elapsedRealtime() + if (settle) 180L else 0L
            wake.trySend(Unit)
        }
        launch {
            repository.inboxChanges.collect { id ->
                if (live.rooms.any { it.id == id }) {
                    rows.remove(id)
                    request(id, settle = true)
                }
            }
        }
        launch {
            var previous = emptyMap<String, MessengerRoom>()
            snapshotFlow { live.rooms to live.verification?.userId }.collect { (rooms, verifying) ->
                val eligible = rooms.filter { it.inboxReadable(owner, verifying) }.associateBy { it.id }
                for (id in previous.keys - eligible.keys) {
                    rows.remove(id)
                    due.remove(id)
                }
                for ((id, room) in eligible) if (room != previous[id]) request(id)
                previous = eligible
            }
        }
        launch {
            snapshotFlow { rows.values.mapNotNull { it.expiresAt }.minOrNull() }.collectLatest { expires ->
                if (expires != null) {
                    while (true) {
                        val remaining = expires - System.currentTimeMillis()
                        if (remaining <= 0) break
                        delay(remaining.coerceAtMost(60_000L))
                    }
                    rows.filterValues { (it.expiresAt ?: Long.MAX_VALUE) <= System.currentTimeMillis() }.keys.forEach {
                        rows.remove(it)
                        request(it)
                    }
                }
            }
        }
        while (isActive && visible && epoch == generation) {
            val next = due.minByOrNull { it.value }
            if (next == null) {
                wake.receive()
                continue
            }
            val wait = next.value - SystemClock.elapsedRealtime()
            if (wait > 0) {
                withTimeoutOrNull(wait) { wake.receive() }
                continue
            }
            val id = next.key
            due.remove(id)
            val room = live.rooms.firstOrNull { it.id == id } ?: continue
            if (!room.inboxReadable(owner, live.verification?.userId)) continue
            val latest = repository.localInboxMessages(owner, room, preview = true)?.singleOrNull()
            if (!isActive || !visible || epoch != generation || id in due) continue
            val policy = repository.safetyPolicy(owner)
            val recent = if (policy != null && latest != null)
                InboxRecent.from(owner, room, latest, policy, showText) else null
            if (recent == null || !visible) rows.remove(id) else rows[id] = recent
        }
    }
    // Any change in identity, verification, policy, recovery or membership
    // invalidates the displayed snippet synchronously, before another read.
    val policy = repository.safetyPolicy(owner) ?: return emptyMap()
    val now = System.currentTimeMillis()
    return buildMap {
        for (room in state.rooms) {
            val recent = rows[room.id] ?: continue
            if (recent.current(owner, room, policy, state.verification?.userId, now)) put(room.id, recent)
        }
    }
}

@Composable
internal fun InboxRecentText(recent: InboxRecent, bright: Boolean) {
    if (LocalHoldToRead.current) return
    val text = recent.line ?: return
    Text(buildAnnotatedString {
        recent.author?.let { author ->
            withStyle(SpanStyle(color = if (bright) VxBlue else VxMuted, fontWeight = FontWeight.SemiBold)) {
                append(author + " · ")
            }
        }
        append(text)
    }, style = MaterialTheme.typography.bodyMedium, fontSize = 14.sp, lineHeight = 19.sp,
        color = if (bright) VxWhite else VxMuted,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}
