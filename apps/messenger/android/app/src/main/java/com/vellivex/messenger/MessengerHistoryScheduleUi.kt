package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun HistoryScheduleSettings(
    repository: MatrixRepository, owner: String, openDaily: (HistorySelection) -> Unit, chooseFolder: () -> Unit,
) {
    val revision by AutomaticHistory.revision.collectAsState()
    var setting by remember(owner) { mutableStateOf<HistoryScheduleStatus?>(null) }
    var problem by remember(owner) { mutableStateOf(false) }
    var saving by remember(owner) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(owner, revision) {
        try {
            setting = repository.historySchedule(owner)
            problem = false
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { problem = true }
    }
    Text("Daily encrypted backups", style = MaterialTheme.typography.titleMedium)
    Text(if (setting?.includesArchive == true) "Includes eligible live chats and the restored archive you chose. If the archive changes, set up the schedule again."
        else if (setting?.enabled == true) "Live chats only. Set up a new schedule to include a restored archive."
        else "You can include a restored archive when setting up daily copies.")
    val status = setting
    if (problem) Text("Unable to check this phone’s schedule. Stop it before setting up a new folder.",
        color = MaterialTheme.colorScheme.error)
    if (status?.enabled == true) {
        Text("Enabled on this phone. Android will run a backup on an unmetered network when power and space allow.")
        Text("Folder provider · " + status.provider)
        if (status.verifiedAt > 0) Text("Last verified copy · " +
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(status.verifiedAt)))
        else Text("Waiting for the first verified copy.")
        status.latestName?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        status.daily?.takeIf { !problem && it.revision == revision }?.let { daily ->
            HistoryDailyRecovery(daily, !saving, openDaily)
        }
        if (status.failed) Text("The last attempt failed or scheduling was interrupted. Check your connection, media and storage. If the folder moved or backups stopped, turn them off and set them up again.",
            color = MaterialTheme.colorScheme.error)
        if (status.needsCleanup) Text("An older copy could not be removed safely. Check your folder for extra files.")
        Text("Stopping releases access. Copies already saved to your folder stay there.")
    }
    if (status?.enabled == true || problem) {
        OutlinedButton(enabled = !saving, onClick = {
            saving = true
            scope.launch {
                try {
                    repository.stopHistorySchedule(owner)
                    setting = HistoryScheduleStatus()
                    problem = false
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { problem = true }
                finally { saving = false }
            }
        }) { Text("Stop daily backups") }
    } else if (status != null) {
        Text("Off. Choose a dedicated folder on this phone or from a cloud provider that supports Android folder access.")
        OutlinedButton(onClick = chooseFolder) { Text("Choose a backup folder") }
    }
}

@Composable
internal fun HistoryDailyRecovery(daily: DailyHistoryCopies, enabled: Boolean, open: (HistorySelection) -> Unit) {
    Text("Use your saved code to check a daily backup before restoring. Messenger checks only the files it recorded in this folder.")
    OutlinedButton(enabled = enabled, onClick = { open(daily.selection(all = false)) }) { Text("Check latest backup") }
    if (daily.count > 1) {
        TextButton(enabled = enabled, onClick = { open(daily.selection(all = true)) }) {
            Text("Check all ${daily.count} daily backups")
        }
    }
}

@Composable
internal fun HistoryScheduleSetup(repository: MatrixRepository, request: HistorySelection, hasArchive: Boolean, close: () -> Unit) {
    val code = remember(request) { newHistoryCode() }
    var saved by remember { mutableStateOf(false) }
    var includeArchive by remember(request, hasArchive) { mutableStateOf(false) }
    var archiveCode by remember(request, hasArchive) { mutableStateOf("") }
    val source = normalizeHistoryCode(archiveCode)
    val sourceValid = source.length == 64 && source.all { it in '0'..'9' || it in 'a'..'f' } &&
        !confirmedHistoryCode(code, source)
    var completed by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Daily encrypted backups", style = MaterialTheme.typography.titleMedium)
        if (completed) {
            Text("Daily backups enabled. The first backup will run when Android has an unmetered connection, enough storage and sufficient battery.")
            Text("Check Chat backups for the last verified copy. Restore from file with your saved code on the same account.")
            Button(onClick = close) { Text("Done") }
            return@Column
        }
        Text("Provider · " + request.uri?.authority.orEmpty())
        Text("Messenger will keep read and write access to the selected folder and work in the background, including while App Lock is on.")
        Text("The three newest verified copies from this schedule are kept. Messenger removes only older matching copies it created after it has verified a new file.")
        Text("Daily copies include eligible live chats and media. Signing out or deleting the account stops future backups. Copies outside Messenger remain.")
        if (hasArchive) {
            Row(Modifier.fillMaxWidth().toggleable(includeArchive, enabled = !busy, role = Role.Switch,
                onValueChange = { includeArchive = it; archiveCode = ""; failed = false }),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Include this phone’s restored archive", Modifier.weight(1f))
                Switch(checked = includeArchive, enabled = !busy, onCheckedChange = null)
            }
            if (includeArchive) {
                Text("Messenger will protect the existing archive code with Android Keystore and use it in the background. Only eligible chats are included. Replacing or removing the archive stops new copies until you set up a new schedule.")
                if (!secureSecretField("Existing archive code", archiveCode, { archiveCode = it }, !busy, 96)) {
                    OutlinedTextField(archiveCode, { if (it.length <= 96) archiveCode = it },
                        label = { Text("Existing archive code") }, enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        modifier = Modifier.fillMaxWidth())
                }
                if (source.length >= 64 && !sourceValid)
                    Text("Use the 64-character code from the existing archive. The new backup code must be different.",
                        color = MaterialTheme.colorScheme.error)
            }
        }
        if (!saved) {
            Text("Save the entire code separately", style = MaterialTheme.typography.titleMedium)
            Text("This phone protects the code using Android Keystore. Each backup in this schedule uses it. Anyone with a file and this code may read it.")
            Text(code.chunked(8).chunked(2).joinToString("\n") { it.joinToString(" ") }, fontFamily = FontFamily.Monospace)
            Button(onClick = { saved = true }) { Text("I saved the code") }
        } else {
            Text("Enter all 64 characters from your saved code to confirm you can recover a backup.")
            if (!secureSecretField("Confirm backup code", input, { input = it }, !busy, 96, visible = visible)) {
                OutlinedTextField(input, { if (it.length <= 96) input = it },
                    label = { Text("Confirm backup code") },
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(), enabled = !busy)
            }
            TextButton(enabled = !busy, onClick = { visible = !visible }) { Text(if (visible) "Hide entry" else "Show entry") }
            val matches = confirmedHistoryCode(code, input) && (!includeArchive || sourceValid)
            if (normalizeHistoryCode(input).length >= 64 && !confirmedHistoryCode(code, input))
                Text("The code does not match.", color = MaterialTheme.colorScheme.error)
            if (failed) Text("Setup failed. Check the existing archive code if included and choose a writable folder separate from attachment folders.",
                color = MaterialTheme.colorScheme.error)
            Button(enabled = !busy && matches, onClick = {
                busy = true
                failed = false
                scope.launch {
                    try {
                        check(request.valid() && request.action == HistoryAction.Schedule)
                        repository.setHistorySchedule(request.owner, checkNotNull(request.uri), code, input,
                            archiveCode.takeIf { includeArchive }, request.store)
                        archiveCode = ""
                        input = ""
                        completed = true
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed = true }
                    finally { busy = false }
                }
            }) { Text(if (busy) "Enabling…" else "Enable daily backups") }
            TextButton(enabled = !busy, onClick = { input = ""; visible = false; saved = false }) { Text("Back to code") }
        }
    }
}
