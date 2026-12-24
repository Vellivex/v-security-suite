// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun SealedDeliveryDialog(repository: MatrixRepository, owner: String, room: MessengerRoom, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var state by remember(owner,room.id) { mutableStateOf<SealedDeliveryState?>(null) }
    var working by remember { mutableStateOf(false) }
    var discard by remember(state?.pending) { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    LaunchedEffect(owner,room.id,working) {
        while (!working) {
            state = repository.sealedState(owner,room)
            delay(1_500L)
        }
    }
    val current = state
    fun resolve(retry: Boolean) {
        val id = current?.pending ?: return
        if (working) return
        working = true
        scope.launch {
            try {
                val success = repository.resolveSealed(owner,room,id,retry)
                notice = when {
                    !success -> "Couldn’t confirm that change. Check your connection and recipients."
                    current.managedByGroup -> "The private group will check its recipients and retry."
                    retry -> "Mailbox accepted the copy. This doesn’t confirm that it was read."
                    else -> "Pending copy removed on this phone."
                }
                discard = false
            } finally { working = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!working) close() }, title = { Text("Sealed delivery") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(when (current?.ready) {
                true -> "Automatic delivery is set up."
                false -> "Waiting for setup. Both phones need to open the updated app and connect."
                null -> "Connect to check delivery."
            },style=MaterialTheme.typography.titleMedium)
            Text("Messages go to a private mailbox without your account token. Private groups send a copy to each recipient. If setup or delivery fails, Messenger will hold or stop the send.")
            Text("The service can still see connection addresses, timing, mailbox activity, encrypted uploads and call setup. This doesn’t make you anonymous.")
            if (current?.pending != null) {
                HorizontalDivider()
                val time = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(current.at))
                Text("Unconfirmed send · $time")
                if (current.managedByGroup) Text("Your group handles this copy. Check the group’s pending messages.")
                else Text("Retry uses the same encrypted copy. Discard only removes the local queue entry. The recipient may already have a copy.")
                TextButton(enabled = !working,onClick = { resolve(true) }) { Text("Retry") }
                if (!current.managedByGroup) TextButton(enabled = !working,onClick = {
                    if (discard) resolve(false) else discard = true
                }) { Text(if (discard) "Confirm discard on this phone" else "Discard pending copy") }
            }
            if (working) LinearProgressIndicator()
            if (notice.isNotBlank()) Text(notice)
        } },confirmButton = { TextButton(enabled=!working,onClick=close) { Text("Close") } })
}
