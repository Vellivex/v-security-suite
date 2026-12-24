// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Date
import kotlinx.coroutines.launch

internal data class OldGroupEnrollment(
    val account: String, val room: String, val name: String, val created: Long,
    private val membership: String, private val session: String,
) {
    override fun toString() = "OldGroupEnrollment(redacted)"
}

@Composable
internal fun OldGroupSettings(account: String, repository: MatrixRepository) {
    var open by remember(account,repository) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) { Text("Older group memberships") }
    if (!open) return
    val state by repository.state.collectAsStateWithLifecycle()
    if (account != state.userId || state.recovery != MessengerRecovery.Ready) return
    val online = state.connection == MessengerConnection.Synced
    OldGroupExitDialog(account, online, load = { repository.oldGroupEnrollments(account) },
        leave = { repository.leaveOldGroup(it) }) { open = false }
}

@Composable
internal fun OldGroupExitDialog(account: String, online: Boolean,
    load: suspend () -> List<OldGroupEnrollment>?, leave: suspend (OldGroupEnrollment) -> Boolean,
    close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember(account) { mutableIntStateOf(0) }
    var groups by remember(account,online,refresh) { mutableStateOf<List<OldGroupEnrollment>?>(null) }
    var selected by remember(account,online,refresh) { mutableStateOf<OldGroupEnrollment?>(null) }
    var notice by remember(account,online,refresh) { mutableStateOf("") }
    var leaving by remember(account) { mutableStateOf(false) }
    LaunchedEffect(account,online,refresh) {
        if (online) {
            groups = load()?.filter { it.account == account }
            if (groups == null) notice = "Could not check memberships. Refresh to try again."
        }
    }
    val choice = selected
    val rows = groups
    fun dismiss() {
        if (leaving) return
        if (choice != null) selected = null else close()
    }
    AlertDialog(onDismissRequest = ::dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (choice == null) "Older group memberships" else "Leave this older group?") },
        text = { key(choice) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (choice == null) {
                    Text("Older groups kept a membership list on the server. These groups are hidden from Messages. You can leave them here. New private groups are separate.")
                    if (notice.isNotEmpty()) Text(notice)
                    when {
                        !online -> Text("Reconnect to check memberships.")
                        rows == null && notice.isEmpty() -> Text("Checking memberships…")
                        rows == null -> Unit
                        rows.isEmpty() -> Text("No older group memberships found.")
                        else -> rows.forEach { group ->
                            Text(group.name, fontWeight = FontWeight.Bold)
                            Text("Created " + DateFormat.getDateFormat(context).format(Date(group.created)))
                            Text(group.room)
                            OutlinedButton(onClick = { selected = group }, enabled = !leaving) { Text("Review exit") }
                        }
                    }
                } else {
                    Text(choice.name, fontWeight = FontWeight.Bold)
                    Text(choice.room)
                    Text("Leaving ends your membership for this account. The server and other members can see that you left. Previous membership records and copies of messages may remain. This app cannot rejoin an older group.")
                }
            }
        } },
        confirmButton = {
            if (choice == null) TextButton(enabled = !leaving, onClick = ::dismiss) { Text("Done") }
            else TextButton(enabled = online && !leaving, onClick = {
                if (!leaving) {
                    leaving = true
                    scope.launch {
                        try {
                            if (leave(choice)) {
                                groups = rows?.filterNot { it == choice }
                                notice = "You left the older group."
                            } else {
                                groups = null
                                notice = "Could not confirm the exit. Refresh before trying again."
                            }
                            selected = null
                        } finally { leaving = false }
                    }
                }
            }) { Text(if (leaving) "Leaving…" else "Leave group") }
        },
        dismissButton = {
            if (choice != null) TextButton(enabled = !leaving, onClick = ::dismiss) { Text("Cancel") }
            else if (online) TextButton(enabled = !leaving, onClick = { refresh++ }) { Text("Refresh") }
        })
}
