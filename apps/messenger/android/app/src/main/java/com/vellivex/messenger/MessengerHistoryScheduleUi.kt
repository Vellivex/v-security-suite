package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
internal fun HistoryScheduleSettings(repository: MatrixRepository, owner: String, chooseFolder: () -> Unit) {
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
    Text("Daily copies contain live chats only. Use a manual backup to include restored history.")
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
internal fun HistoryScheduleSetup(repository: MatrixRepository, request: HistorySelection, close: () -> Unit) {
    val code = remember(request) { newHistoryCode() }
    var saved by remember { mutableStateOf(false) }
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
        Text("Daily copies include eligible live chats and media. Restored copies stay on this phone. Signing out or deleting the account stops future backups. Copies outside Messenger remain.")
        if (!saved) {
            Text("Save the entire code separately", style = MaterialTheme.typography.titleMedium)
            Text("This phone protects the code using Android Keystore. Each backup in this schedule uses it. Anyone with a file and this code may read it.")
            Text(code.chunked(8).chunked(2).joinToString("\n") { it.joinToString(" ") }, fontFamily = FontFamily.Monospace)
            Button(onClick = { saved = true }) { Text("I saved the code") }
        } else {
            Text("Enter all 64 characters from your saved code to confirm you can recover a backup.")
            OutlinedTextField(input, { if (it.length <= 96) input = it },
                label = { Text("Confirm backup code") },
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(), enabled = !busy)
            TextButton(enabled = !busy, onClick = { visible = !visible }) { Text(if (visible) "Hide entry" else "Show entry") }
            val matches = confirmedHistoryCode(code, input)
            if (normalizeHistoryCode(input).length >= 64 && !matches)
                Text("The code does not match.", color = MaterialTheme.colorScheme.error)
            if (failed) Text("Setup failed. Choose a writable folder separate from attachment folders, and try again.",
                color = MaterialTheme.colorScheme.error)
            Button(enabled = !busy && matches, onClick = {
                busy = true
                failed = false
                scope.launch {
                    try {
                        check(request.valid() && request.action == HistoryAction.Schedule)
                        repository.setHistorySchedule(request.owner, checkNotNull(request.uri), code, input)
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
