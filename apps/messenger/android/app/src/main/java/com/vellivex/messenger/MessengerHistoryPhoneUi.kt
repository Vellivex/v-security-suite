package com.vellivex.messenger

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun openPhoneShare(context: Context, file: HistoryPhoneFile) {
    try {
        check(context.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
            context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false)
        val chooser = Intent.createChooser(file.shareIntent(context), "Send encrypted backup")
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
        context.startActivity(chooser)
    } catch (failure: Exception) {
        file.stop()
        throw failure
    }
}

// Only counts enter the review. Keep the temporary file in the transfer coroutine,
// and discard it on cancellation, failed handoff, timeout or loss of access.
internal class HistoryPhoneReview(
    val counts: HistoryCount, val bytes: Long, val restoredAdded: Int?, val restoredExcluded: Int,
) {
    val decision = CompletableDeferred<Boolean>()
}

internal suspend fun offerHistoryFile(current: () -> Boolean, confirm: suspend () -> Boolean,
    share: () -> Unit, discard: () -> Unit): Boolean {
    var offered = false
    try {
        currentCoroutineContext().ensureActive()
        if (!current() || !confirm()) return false
        currentCoroutineContext().ensureActive()
        if (!current()) return false
        share()
        offered = true
        return true
    } finally {
        if (!offered) discard()
    }
}

@Composable
internal fun HistoryPhoneReviewPanel(review: HistoryPhoneReview) {
    androidx.lifecycle.compose.LifecycleResumeEffect(review) {
        onPauseOrDispose { review.decision.complete(false) }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Check your transfer", style = MaterialTheme.typography.titleLarge)
        Text("Messenger verified this encrypted file. Note these totals now and compare them on your new phone before removing anything here.")
        Surface(Modifier.fillMaxWidth(), color = VxRaised, contentColor = VxWhite, shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Messages · ${review.counts.messages}", fontWeight = FontWeight.SemiBold)
                Text("Attachments · ${review.counts.attachments}", fontWeight = FontWeight.SemiBold)
                Text("File size · " + android.text.format.Formatter.formatFileSize(LocalContext.current, review.bytes), color = VxMuted)
                review.restoredAdded?.let { Text("Included from restored history · $it", color = VxBlue) }
            }
        }
        if (review.counts.unavailable > 0)
            Text("Unavailable media messages left out · ${review.counts.unavailable}", color = MaterialTheme.colorScheme.error)
        if (review.restoredExcluded > 0)
            Text("Restored messages left out because of privacy settings or chat access · ${review.restoredExcluded}",
                color = MaterialTheme.colorScheme.error)
        Text("This review closes in two minutes. Your chosen app can keep a copy of the encrypted file. Keep your backup code separate.",
            style = MaterialTheme.typography.bodySmall)
        Button(onClick = { review.decision.complete(true) }, modifier = Modifier.fillMaxWidth()) { Text("Choose transfer app") }
        OutlinedButton(onClick = { review.decision.complete(false) }, modifier = Modifier.fillMaxWidth()) { Text("Cancel transfer") }
    }
}

private enum class BackupSection { Move, Files, Daily }

@Composable
internal fun HistoryBackupSections(
    phone: @Composable (openFiles: () -> Unit) -> Unit,
    files: @Composable () -> Unit,
    daily: @Composable () -> Unit,
) {
    var section by remember { mutableStateOf(BackupSection.Move) }
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (item in BackupSection.entries) {
            val selected = section == item
            val tint = if (selected) VxBlue else VxMuted
            val shape = RoundedCornerShape(18.dp)
            val icon = when (item) {
                BackupSection.Move -> Icons.Outlined.Share
                BackupSection.Files -> Icons.Outlined.Lock
                BackupSection.Daily -> Icons.Outlined.DateRange
            }
            Column(Modifier.weight(1f).clip(shape).background(if (selected) VxRaised else VxInk)
                .border(1.dp, tint.copy(alpha = if (selected) .65f else .10f), shape)
                .selectable(selected, role = Role.Tab) { section = item }
                .padding(vertical = 10.dp, horizontal = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(icon, null, tint = tint, modifier = Modifier.size(21.dp))
                Text(item.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = tint)
            }
        }
    }
    key(section) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            when (section) {
                BackupSection.Move -> phone { section = BackupSection.Files }
                BackupSection.Files -> files()
                BackupSection.Daily -> daily()
            }
        }
    }
}

@Composable
internal fun HistoryPhoneGuide(
    connected: Boolean, local: Boolean, fresh: (Boolean) -> Unit, saved: () -> Unit, receive: () -> Unit,
) {
    var oldPhone by remember { mutableStateOf(true) }
    val shape = RoundedCornerShape(25.dp)
    Column(Modifier.fillMaxWidth().clip(shape)
        .background(Brush.linearGradient(listOf(VxRaised, VxPanel))).border(1.dp, VxBlue.copy(alpha = .24f), shape)
        .vxContours().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Icon(Icons.Outlined.Share, null, tint = VxBlue)
            Text("Move to another phone", fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold, color = VxWhite)
        }
        Row(Modifier.fillMaxWidth().selectableGroup().clip(CircleShape).background(VxInk).padding(3.dp)) {
            for (old in listOf(true, false)) {
                val selected = oldPhone == old
                Box(Modifier.weight(1f).clip(CircleShape).background(if (selected) VxBlue else VxInk)
                    .selectable(selected, role = Role.Tab) { oldPhone = old }
                    .heightIn(min = 46.dp).padding(vertical = 5.dp, horizontal = 8.dp), Alignment.Center) {
                    Text(if (old) "Old phone" else "New phone", color = if (selected) VxInk else VxMuted,
                        fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        if (oldPhone) {
            PhoneStep(1, "Create a fresh backup while connected, or choose an encrypted backup already on this phone.")
            PhoneStep(2, "Keep the 64-character backup code separate. Choose Quick Share if available, or another trusted transfer app, and confirm your new phone.")
            PhoneStep(3, "Compare the message and attachment totals on both phones. Keep this phone signed in until you check your chats and files.")
            Button(onClick = { fresh(false) }, enabled = connected, modifier = Modifier.fillMaxWidth()) {
                Text(if (local) "Send live chats" else "Create and send backup")
            }
            if (local) OutlinedButton(onClick = { fresh(true) }, enabled = connected, modifier = Modifier.fillMaxWidth()) {
                Text("Send live and restored chats")
            }
            OutlinedButton(onClick = saved, modifier = Modifier.fillMaxWidth()) { Text("Send a saved backup") }
            Text("For an offline transfer, choose a local file and an app that works offline. Eligibility checks use this phone’s saved privacy settings.",
                color = VxMuted, fontSize = 13.sp, lineHeight = 18.sp)
        } else {
            PhoneStep(1, "Accept the .vxh file from your old phone and save it in Downloads, or open the folder where you saved it online.")
            PhoneStep(2, "Sign in to the same Vellivex account and complete recovery. This step needs a connection and your account recovery key.")
            PhoneStep(3, "Choose the file below, enter its separate backup code and compare the totals with your old phone before restoring.")
            Button(onClick = receive, modifier = Modifier.fillMaxWidth()) { Text("Check received backup") }
            Text("Choose Show in verified chats to see copies alongside new messages. Restoring replaces this phone’s archive. To reopen them automatically, enable App Lock, unlock Messenger and choose Remember in the inbox after showing your copies. Keep the backup code.",
                color = VxMuted, fontSize = 13.sp, lineHeight = 18.sp)
        }
    }
}

@Composable
private fun PhoneStep(number: Int, instruction: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(26.dp).background(VxBlue.copy(alpha = .14f), CircleShape), Alignment.Center) {
            Text(number.toString(), color = VxBlue, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
        Text(instruction, Modifier.weight(1f), fontSize = 14.sp, lineHeight = 20.sp, color = VxWhite)
    }
}

@Composable
internal fun HistoryShareStatus(transfer: HistoryPhoneFile) {
    Column(Modifier.fillMaxWidth().background(VxRaised, RoundedCornerShape(20.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Icon(Icons.Outlined.Lock, null, tint = VxBlue)
        Text("Temporary backup access", color = VxWhite, fontWeight = FontWeight.SemiBold)
        Text("The selected app can open the encrypted file for up to 10 minutes. Vellivex can’t confirm delivery or recall a copy already opened.",
            color = VxMuted, fontSize = 14.sp, lineHeight = 19.sp)
        OutlinedButton(onClick = transfer::stop) { Text("Stop file access") }
    }
}
