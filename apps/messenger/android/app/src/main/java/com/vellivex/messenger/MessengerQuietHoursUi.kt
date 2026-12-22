package com.vellivex.messenger

import android.app.TimePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun QuietHoursControl(prefs: MessengerAlertPreferences) {
    val revision by prefs.alertRevision.collectAsStateWithLifecycle(initialValue = prefs.revision.value)
    val saved = remember(revision) { prefs.quietHours() }
    val bad = remember(revision) { prefs.scheduleUnreadable }
    var edit by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val active = !prefs.messagesAllowedNow()
    Surface(onClick = { edit = true }, shape = RoundedCornerShape(19.dp), color = VxRaised) {
        Row(Modifier.fillMaxWidth().padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Quiet hours", fontWeight = FontWeight.SemiBold)
                Text(when {
                    bad -> "Check your schedule. Alerts are paused."
                    saved == null -> "Set a weekly schedule"
                    else -> saved.dayLabel + "  ·  " + QuietHours.time(saved.start) + " – " + QuietHours.time(saved.end)
                }, style = MaterialTheme.typography.bodySmall, color = VxMuted)
            }
            Text(if (active) "Quiet now" else if (saved == null) "Off" else "Edit", color = VxBlue)
        }
    }
    if (edit) Dialog(onDismissRequest = { if (!saving) edit = false },
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(8.dp),
            color = VxInk, shape = RoundedCornerShape(28.dp)) {
            QuietHoursEditor(saved, bad, saving, error, close = { edit = false }) { choice ->
                if (!saving) {
                    saving = true
                    scope.launch {
                        try {
                            error = !withContext(Dispatchers.IO) { prefs.setQuietHours(choice) }
                            if (!error) edit = false
                        } finally { saving = false }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuietHoursEditor(initial: QuietHours?, invalid: Boolean = false, saving: Boolean = false,
    error: Boolean = false, close: () -> Unit, save: (QuietHours?) -> Unit) {
    var draft by remember { mutableStateOf(initial ?: QuietHours()) }
    var timeField by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    timeField?.let { field ->
        DisposableEffect(field, context) {
            val start = field == "From"
            val minute = if (start) draft.start else draft.end
            val picker = TimePickerDialog(context, { _, h, m ->
                val time = h * 60 + m
                draft = if (start) draft.copy(start = time) else draft.copy(end = time)
            }, minute / 60, minute % 60, true)
            picker.setOnDismissListener { timeField = null }
            picker.show()
            onDispose { picker.setOnDismissListener(null); picker.dismiss() }
        }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(17.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.fillMaxWidth().vxContours().background(VxRaised.copy(alpha = .67f)).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("Quiet hours", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            Text(if (draft.start == draft.end) "Choose different times" else draft.dayLabel +
                if (draft.end < draft.start) "  ·  Overnight" else "  ·  Same day",
                style = MaterialTheme.typography.labelLarge, color = VxBlue)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, minute) in listOf("From" to draft.start, "Until" to draft.end)) {
                    Surface(onClick = { timeField = label }, enabled = !saving, color = VxInk,
                        shape = RoundedCornerShape(14.dp), modifier = Modifier.weight(1f)) {
                        Column(Modifier.padding(12.dp)) {
                            Text(label, style = MaterialTheme.typography.labelMedium, color = VxMuted)
                            Text(QuietHours.time(minute), fontSize = 23.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(VxPanel).padding(14.dp)) {
            Text("Start on", fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((days, title) in listOf(127 to "Daily", 31 to "Weekdays", 96 to "Weekends")) {
                    FilterChip(draft.days == days, { draft = draft.copy(days = days) }, { Text(title) }, enabled = !saving)
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                QuietHours.dayNames.forEachIndexed { i, name ->
                    val mask = 1 shl i
                    val selected = draft.days and mask != 0
                    FilterChip(selected, { draft = draft.copy(days = draft.days xor mask) }, { Text(name) },
                        enabled = !saving && draft.days != mask)
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 5.dp)) {
            MessengerAlertSwitch("Let calls ring", draft.allowCalls, !saving) { draft = draft.copy(allowCalls = it) }
            Text("Pauses new message alerts on this phone. Uses local time. Muted chats and Android settings still apply.",
                style = MaterialTheme.typography.bodySmall, color = VxMuted)
            if (error || invalid) Text("Couldn’t read or save quiet hours. Save again or turn them off.", color = VxCoral)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = close, enabled = !saving, modifier = Modifier.weight(1f)) { Text("Cancel") }
            Button(onClick = { save(draft) }, enabled = !saving && draft.start != draft.end,
                modifier = Modifier.weight(1f)) { Text("Save") }
        }
        if (initial != null || invalid || error) TextButton(onClick = { save(null) }, enabled = !saving,
            modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Turn off quiet hours") }
    }
}
