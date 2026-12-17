package com.vellivex.messenger

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.IntentCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val MAX_SHARED_STREAMS = 10
private const val SHARE_LIFETIME = 300_000L

// No URI, text, or file bytes are written to a saved state bundle. A new share never sends
// anything automatically. Only open provider streams after unlock and recipient selection.
internal class SharedContent(
    val text: String,
    val streams: List<Uri>,
    val received: Long = SystemClock.elapsedRealtime(),
    val pageTitle: String? = null,
) {
    fun stillCurrent(now: Long) = now - received in 0..SHARE_LIFETIME
    fun remainingMillis() = (SHARE_LIFETIME - (SystemClock.elapsedRealtime() - received)).coerceIn(0L, SHARE_LIFETIME)
}

internal class RoutedShare(val owner: String, val room: String, val content: SharedContent, val index: Int = 0) {
    fun matches(account: String?, destination: String?, now: Long) =
        owner == account && room == destination && content.stillCurrent(now)

    fun next() = if (index + 1 < content.streams.size) RoutedShare(owner, room, content, index + 1) else null
}

internal fun checkedShareText(text: String, streamCount: Int): String? {
    if (streamCount !in 0..MAX_SHARED_STREAMS || (streamCount == 0 && text.isBlank())) return null
    val max = if (streamCount == 0) 4096 else 1024
    if (text.length > max || text.encodeToByteArray().size > max || text.any { (it.isISOControl() && it !in "\n\t\r") ||
            it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) return null
    return text
}

internal fun checkedShareAuthority(authority: String?, ownPackage: String): Boolean =
    authority != null && authority.length in 1..255 && authority.matches(Regex("[A-Za-z0-9_.-]+")) &&
        !authority.equals(ownPackage, true) && !authority.startsWith("$ownPackage.", true)

internal fun canReadSharedUri(context: Context, uri: Uri): Boolean = uri.scheme == "content" &&
    uri.toString().length <= 4096 && checkedShareAuthority(uri.encodedAuthority, context.packageName) &&
    context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
        Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED

private fun parseShare(context: Context, intent: Intent): SharedContent? {
    val clip = intent.clipData
    val items = when {
        intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE) -> return null
        !intent.hasExtra(Intent.EXTRA_STREAM) -> {
            if (clip == null) emptyList() else {
                if (clip.itemCount !in 1..MAX_SHARED_STREAMS) return null
                (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            }
        }
        intent.action == Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.toList() ?: return null
        else -> listOf(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: return null)
    }
    if (items.size > MAX_SHARED_STREAMS || (items.size > 1 && intent.action != Intent.ACTION_SEND_MULTIPLE) ||
        (items.isEmpty() && intent.action == Intent.ACTION_SEND_MULTIPLE)) return null
    if (items.isNotEmpty()) {
        if ((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0 || items.any { !canReadSharedUri(context, it) }) return null
    }
    val sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        ?: clip?.takeIf { it.itemCount == 1 && items.isEmpty() }?.getItemAt(0)?.text
    val text = checkedShareText(sharedText?.toString().orEmpty(), items.size) ?: return null
    val title = if (items.isEmpty() && localSiteUri(text) != null)
        (intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: intent.getCharSequenceExtra(Intent.EXTRA_TITLE)?.toString())
            ?.takeIf { validPreviewLine(it, 112) } else null
    return SharedContent(text, items, pageTitle = title)
}

internal class MessengerShares {
    var pending by mutableStateOf<SharedContent?>(null)
    var routed by mutableStateOf<RoutedShare?>(null)
    var error by mutableStateOf<String?>(null)
    fun offer(context: Context, intent: Intent) {
        if (routed != null || pending != null) {
            error = "Finish the current share, then share again."
            return
        }
        pending = try { parseShare(context, intent) } catch (_: RuntimeException) { null }
        if (pending == null) error = "Share a short message or up to ten readable files. Check the app has granted access."
    }
    fun clear() { pending = null; routed = null; error = null }
}

@Composable
internal fun ShareRecipientDialog(shares: MessengerShares, state: MessengerState, repo: MatrixRepository) {
    val owner = state.userId ?: return
    val scope = rememberCoroutineScope()
    val request = shares.pending
    val route = shares.routed
    LaunchedEffect(route, owner, state.selectedRoomId) {
        if (route != null && !route.matches(owner, state.selectedRoomId, SystemClock.elapsedRealtime())) shares.routed = null
    }
    LaunchedEffect(request, route) {
        val content = request ?: route?.content ?: return@LaunchedEffect
        delay(content.remainingMillis())
        if (shares.pending === content || shares.routed?.content === content) shares.clear()
    }
    val error = shares.error
    if (error != null) {
        AlertDialog(onDismissRequest = { shares.error = null }, title = { Text("Share unavailable") },
            text = { Text(error) }, confirmButton = { TextButton(onClick = { shares.error = null }) { Text("OK") } })
        return
    }
    if (request == null) return
    var opening by remember(request) { mutableStateOf(false) }
    val recipients = state.rooms.filter { state.copy(selectedRoomId = it.id).canSend }
    AlertDialog(onDismissRequest = { shares.pending = null }, title = { Text("Share to Vellivex") },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            if (request.streams.isNotEmpty()) Text("${request.streams.size} attachment(s). Review each before sending.")
            if (request.text.isNotEmpty()) Text(request.text.take(220), maxLines = 4)
            if (recipients.isEmpty()) Text("Open and verify a conversation before sharing.")
            for (room in recipients) TextButton(enabled = !state.busy && !opening, onClick = {
                opening = true
                scope.launch {
                    try {
                        if (shares.pending !== request || !request.stillCurrent(SystemClock.elapsedRealtime())) return@launch
                        val opened = repo.state.value.selectedRoomId == room.id || repo.openRoom(room.id)
                        val current = repo.state.value
                        if (shares.pending === request && opened && current.userId == owner &&
                            current.selectedRoomId == room.id && current.canSend) {
                            shares.pending = null
                            shares.routed = RoutedShare(owner, room.id, request)
                        } else if (shares.pending === request) shares.error = "Reopen the verified conversation and try again."
                    } finally { opening = false }
                }
            }) { Text(if (room.isGroup) "Group · ${room.title} · ${room.members.size} people" else "${room.title} · ${room.peerId.orEmpty()}") }
        } }, confirmButton = { TextButton(onClick = { shares.pending = null }) { Text("Cancel") } })
}

@Composable
internal fun SharedTextReview(shares: MessengerShares, state: MessengerState, hasDraft: Boolean, useDraft: (String, String?) -> Unit) {
    val route = shares.routed ?: return
    if (route.content.streams.isNotEmpty() || !route.matches(state.userId, state.selectedRoomId, SystemClock.elapsedRealtime())) return
    AlertDialog(onDismissRequest = { shares.routed = null }, title = { Text("Review shared text") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("To ${state.selectedRoom?.title.orEmpty()}")
            if (hasDraft) Text("Using this text replaces the draft in this conversation.")
            Text(route.content.text)
        } }, confirmButton = { TextButton(enabled = state.canSend && !state.busy, onClick = {
            if (shares.routed === route && route.matches(state.userId, state.selectedRoomId, SystemClock.elapsedRealtime())) {
                shares.routed = null
                useDraft(route.content.text, route.content.pageTitle)
            }
        }) { Text("Use as draft") } },
        dismissButton = { TextButton(onClick = { shares.routed = null }) { Text("Discard") } })
}
