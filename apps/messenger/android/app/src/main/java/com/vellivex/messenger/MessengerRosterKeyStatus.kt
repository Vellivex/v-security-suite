// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

@Composable
internal fun RosterKeyStatus(repository: MatrixRepository, group: PrivateRoster, details: Boolean) {
    if (!group.direct || group.paused || group.status != PrivateRosterStatus.Joined || group.members.size < 3) return
    if (group.keyConflict) {
        Text("Group keys or roles disagree. Posts, uploads and calls are paused on this phone.",
            color = VxCoral, style = MaterialTheme.typography.bodyMedium)
        return
    }
    var check by remember(group.id,group.revision) { mutableStateOf(RosterKeyCheck()) }
    LaunchedEffect(repository,group.id,group.revision,group.messages.lastOrNull()?.id) {
        while (true) {
            check = repository.rosterKeyCheck(group.id,group.revision)
            delay(5_000L)
        }
    }
    if (check.different) {
        Text("Group keys or roles disagree. Review Members before sharing.",
            color = VxCoral, style = MaterialTheme.typography.bodyMedium)
    } else if (details) {
        Text(when {
            !check.available -> "Key comparison pending. Connect to every member to compare keys."
            check.matching == 0 -> "Waiting for another member’s message to compare group keys."
            else -> "Group keys and roles agree with " + check.matching + " of " + (group.members.size - 1) +
                " other members’ recent messages. Compare contact codes separately to check identities."
        }, style = MaterialTheme.typography.bodySmall)
    }
}
