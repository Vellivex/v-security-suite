package com.vellivex.messenger

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

@Composable
internal fun MessengerHistoryEntry(
    state: MessengerState, repository: MatrixRepository, requested: Boolean, onClose: () -> Unit,
) {
    val picker = (LocalActivity.current as? MainActivity)?.historyPicker ?: return
    val documents = picker.documents
    val returned = documents.result
    val owner = state.userId
    val access = LocalChatArchive.current
    var selection by remember(owner, state.recovery) { mutableStateOf<HistorySelection?>(null) }
    LaunchedEffect(access, access?.requested) {
        if (owner != null && access?.requested == true) {
            access.requested = false
            selection = HistorySelection(owner, HistoryAction.Reopen)
        }
    }
    LaunchedEffect(returned, owner, state.recovery) {
        if (owner == null && !state.hasSavedSession) {
            documents.result = null
            documents.pending = null
        }
        if (returned != null && owner != null && state.recovery == MessengerRecovery.Ready) {
            documents.result = null
            if (returned.owner == owner && returned.valid() && returned.store != null &&
                returned.store == repository.historyStoreId(owner)) selection = returned
        }
    }
    if (owner != null && state.recovery == MessengerRecovery.Ready && (requested || selection != null)) {
        key(owner, selection, access) {
            EncryptedHistoryPanel(owner, state, repository, picker, selection,
                openLocal = { selection = HistorySelection(owner, HistoryAction.Reopen) },
                close = { selection = null; onClose() })
        }
    }
}

@Composable
private fun EncryptedHistoryPanel(
    owner: String, state: MessengerState, repository: MatrixRepository, picker: HistoryPicker,
    selection: HistorySelection?, openLocal: () -> Unit, close: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var local by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var completed by remember { mutableStateOf<HistoryOutcome?>(null) }
    var remove by remember { mutableStateOf(false) }
    val includeRestored = selection?.action == HistoryAction.ExportWithRestored
    val exporting = selection?.action == HistoryAction.Export || includeRestored
    val generated = remember { if (exporting) newHistoryCode() else "" }
    val combining = selection?.action == HistoryAction.Combine
    var savedCode by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var localInput by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val key = if (exporting) generated else normalizeHistoryCode(input)
    val archiveKey = if (combining || includeRestored) normalizeHistoryCode(localInput) else key
    fun complete(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
    val valid = when {
        includeRestored -> savedCode && confirmedHistoryCode(generated, input) && complete(archiveKey) && archiveKey != key
        exporting -> normalizeHistoryCode(input) == generated.takeLast(8)
        else -> complete(key) && (!combining || complete(archiveKey))
    }
    val result = completed
    val history = result?.history
    val access = LocalChatArchive.current
    if (history != null) androidx.lifecycle.compose.LifecycleResumeEffect(history) {
        onPauseOrDispose { completed = null; input = ""; localInput = ""; visible = false }
    }
    fun select(action: HistoryAction, item: HistoryLine? = null) {
        try { picker.launch(owner, action, checkNotNull(repository.historyStoreId(owner)), item) }
        catch (_: Exception) { error = "Unable to open Android’s file picker." }
    }
    LaunchedEffect(owner) {
        try { local = withContext(Dispatchers.IO) { repository.historyFile(owner).isFile } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "Finish account recovery first." }
    }
    fun transfer(request: HistorySelection) {
        if (busy || !valid) return
        busy = true
        error = null
        progress = "Preparing encrypted history…"
        scope.launch {
            try {
                if (request.action == HistoryAction.Import || combining) access?.unlocked = null
                completed = repository.transferHistory(context.contentResolver, request, key,
                    localCode = if (combining || includeRestored) archiveKey else null) { message ->
                    scope.launch { progress = message }
                }
                if (combining) { input = ""; visible = false }
                if (includeRestored) { input = ""; localInput = ""; visible = false }
                if (completed?.history != null) access?.available = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: HistoryAlreadyCombined) {
                error = "This file adds no new messages. Your saved history is unchanged."
            } catch (_: Exception) {
                error = when (request.action) {
                    HistoryAction.Combine -> "Could not combine. Check both codes, available space and access to every chat. Keep both original files."
                    HistoryAction.Export -> "No verified backup was saved. Check your connection, verified chats and free space. Choose a new file to retry."
                    HistoryAction.ExportWithRestored -> "Could not verify the new backup. Check your existing code, connection, chat access and free space. Keep your originals and choose an empty file to retry."
                    HistoryAction.SaveAttachment -> "Could not save the file. Check the backup code, chat permissions and free space."
                    else -> "Could not open this history. Use the original account, complete file and 64-character backup code."
                }
            } finally { busy = false }
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Chat backups", style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = close) { Text(if (busy) "Cancel" else "Close") }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                when {
                    busy -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(progress)
                        Text("Keep Messenger open. Closing it or locking the app can interrupt the transfer.")
                    }
                    selection == null -> Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        HistoryScheduleSettings(repository, owner) { select(HistoryAction.Schedule) }
                        HorizontalDivider()
                        Text("Move your chat history", style = MaterialTheme.typography.titleMedium)
                        Text("Create an encrypted file on this phone. Move the file and its separate code securely. On the new phone, recover the same account before restoring.")
                        Text("Includes readable texts and available attachments from verified chats. Timed and view-once items, calls, tool packages and hidden messages are excluded.")
                        Text("Media may use mobile data. Allow space for a temporary encrypted copy. A backup holds up to 50,000 entries, 16 MB of text and metadata, and 2 GB in total.")
                        Text("Anyone with the backup and code may read its contents. Later deletions cannot change a file you already saved.")
                        Button(onClick = { select(HistoryAction.Export) }, enabled = state.connection == MessengerConnection.Synced) {
                            Text(if (local) "Back up live chats only" else "Create encrypted backup")
                        }
                        if (state.connection != MessengerConnection.Synced) Text("Connect to create a backup.")
                        if (local) {
                            Text("Save one new file with live chats and eligible restored messages and attachments. Current messages take priority. Keep your originals and their codes.")
                            Button(onClick = { select(HistoryAction.ExportWithRestored) },
                                enabled = state.connection == MessengerConnection.Synced) { Text("Back up live and restored chats") }
                            Text("You can also combine a second backup with the restored history on this phone. This only changes the local copy.")
                            OutlinedButton(onClick = { select(HistoryAction.Combine) },
                                enabled = state.connection == MessengerConnection.Synced) { Text("Combine with another backup") }
                            Text("Restoring instead replaces your local archive after verification. Current conversations stay unchanged.")
                        }
                        OutlinedButton(onClick = { select(HistoryAction.Import) }) {
                            Text(if (local) "Replace restored history" else "Restore from file")
                        }
                        if (local) {
                            if (access?.unlocked != null) TextButton(onClick = { access.unlocked = null }) {
                                Text("Hide restored messages in all chats")
                            }
                            Button(onClick = openLocal) { Text("Read restored history") }
                            if (!remove) TextButton(onClick = { remove = true }) { Text("Remove restored copy") }
                            else {
                                Text("Remove the encrypted copy on this phone? External copies will remain.")
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        try {
                                            access?.unlocked = null
                                            val deleted = withContext(Dispatchers.IO) {
                                                historyArchiveChanges.withLock { repository.historyFile(owner).delete() }
                                            }
                                            if (deleted) { local = false; remove = false; access?.available = false } else error = "Could not remove the local archive."
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (_: Exception) { error = "Could not remove the local archive." }
                                    }
                                }) { Text("Remove local copy") }
                                TextButton(onClick = { remove = false }) { Text("Keep copy") }
                            }
                        }
                    }
                    selection.action == HistoryAction.Schedule -> HistoryScheduleSetup(repository, selection, local, close)
                    history != null -> {
                        if (combining) Text("Histories combined. Use the original code for this phone’s local archive to open it again.")
                        if (access != null && history.owner == owner && history.storeId == repository.historyStoreId(owner)) {
                            Text("Show local copies alongside live messages until you leave the app. Sender details come from the backup. Nothing is sent to other people.")
                            Button(onClick = {
                                access.unlocked = UnlockedHistory(history, archiveKey)
                                close()
                            }) { Text("Show in verified chats") }
                        }
                        HistoryBrowser(owner, state, repository, archiveKey, history,
                            save = { select(HistoryAction.SaveAttachment, it) })
                    }
                    result != null -> {
                        if (exporting) {
                            Text("Backup saved and verified", style = MaterialTheme.typography.titleMedium)
                            Text("Saved " + result.summary.messages + " messages including " + result.summary.attachments + " attachments.")
                            if (includeRestored) {
                                Text("Messages from restored history · " + result.restoredAdded)
                                Text("The original copy on this phone still uses its old code.")
                                if (result.restoredExcluded > 0) Text("Skipped " + result.restoredExcluded + " restored messages because of privacy settings or chat access.")
                            }
                            if (result.summary.unavailable > 0) Text("Unavailable media messages skipped · " + result.summary.unavailable)
                            Text("Keep your backup code separate from the file. You will need it to read or restore this history.")
                        } else Text("Attachment saved to the selected location.")
                    }
                    else -> Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) entry@{
                        if (exporting && (!includeRestored || !savedCode)) {
                            Text("Save this backup code separately", style = MaterialTheme.typography.titleMedium)
                            Text("This code opens only this backup. If you lose it, we cannot restore this file.")
                            Text(generated.chunked(8).chunked(2).joinToString("\n") { it.joinToString(" ") },
                                fontFamily = FontFamily.Monospace)
                            if (includeRestored) {
                                Text("You’ll need all 64 characters to confirm the new code and your existing code to unlock the restored copy. This applies only to this export.")
                                Button(onClick = { savedCode = true }) { Text("I saved the new code") }
                                return@entry
                            }
                        } else if (includeRestored) {
                            Text("Verify the archive on this phone and confirm the new 64-character code. The new file will open with the new code alone.")
                            Text("Only eligible restored messages and files from verified chats are added. If a file no longer downloads, its matching archived copy can be included. Sender details come from your archive. Daily backups stay unchanged.")
                        } else {
                            if (combining) {
                                Text("Enter both 64-character codes. The combined copy stays on this phone under the existing local code. For duplicate messages, this phone’s copy wins. Both external files stay unchanged.")
                                Text("All chats must still be verified and accessible. Combining needs space for the incoming file and the combined copy.")
                            } else Text("Enter the 64-character code from the original backup. Keep the file and code separate.")
                            if (selection.action == HistoryAction.Import) Text("This replaces any restored archive on this phone after verification. Only verified chats you can still access are shown.")
                            if (selection.action == HistoryAction.SaveAttachment) Text("Saving this attachment makes an unencrypted copy outside Messenger.")
                        }
                        if (combining || includeRestored) {
                            OutlinedTextField(localInput, { if (it.length <= 96) localInput = it },
                                label = { Text("Current local archive code") },
                                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                                modifier = Modifier.fillMaxWidth())
                        }
                        OutlinedTextField(input, { if (it.length <= 96) input = it },
                            label = { Text(when {
                                includeRestored -> "Confirm new backup code"
                                exporting -> "Last 8 characters"
                                combining -> "Incoming backup code"
                                else -> "Backup code"
                            }) },
                            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            modifier = Modifier.fillMaxWidth())
                        if (includeRestored && normalizeHistoryCode(input).length >= 64 && !confirmedHistoryCode(generated, input))
                            Text("The new code does not match.", color = MaterialTheme.colorScheme.error)
                        if (includeRestored && archiveKey == key)
                            Text("Enter the previous code for the archive on this phone.", color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide code" else "Show code") }
                        Button(onClick = { transfer(selection) }, enabled = valid) {
                            Text(when (selection.action) {
                                HistoryAction.Schedule -> "Enable daily backups"
                                HistoryAction.Export -> "Encrypt and save"
                                HistoryAction.ExportWithRestored -> "Verify and save both histories"
                                HistoryAction.Import -> "Verify and restore"
                                HistoryAction.Combine -> "Verify and combine"
                                HistoryAction.SaveAttachment -> "Save decrypted copy"
                                HistoryAction.Reopen -> "Read history"
                            })
                        }
                        if (includeRestored) TextButton(onClick = {
                            savedCode = false
                            input = ""
                            localInput = ""
                            visible = false
                        }) { Text("Back to new code") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.HistoryBrowser(
    owner: String, state: MessengerState, repository: MatrixRepository, code: String,
    history: HistoryIndex, save: (HistoryLine) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<HistoryLine?>(null) }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val status by repository.blockSync.collectAsState()
    val store = repository.historyStoreId(owner)
    val policy = repository.safetyPolicy(owner)
    val permissions = remember(history, state.rooms, state.connection, status, store, policy) {
        repository.restoredAccess(owner, history.storeId)
    }
    var filtered by remember(history, permissions, query) { mutableStateOf<List<HistoryLine>?>(null) }
    LaunchedEffect(history, permissions, query) {
        val needle = query.trim()
        filtered = withContext(Dispatchers.Default) {
            history.rows.filter { row ->
                ensureActive()
                permissions[row.room]?.allows(row) == true && repository.historyAllowed(owner, row) &&
                    (row.title.contains(needle, true) || row.matchesHistory(needle))
            }.sortedByDescending { it.time }
        }
    }
    val rows = filtered.orEmpty()
    if (filtered == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else Text("Read-only history · " + rows.size + " of " + history.rows.size + " messages")
    if (history.counts.unavailable > 0) Text("Media messages unavailable at backup time: " + history.counts.unavailable)
    if (filtered != null && rows.isEmpty() && query.isEmpty()) Text("Sync your chats and verify your contacts to see eligible messages.")
    val row = selected
    if (row != null && row in rows && row.attachment != null && repository.historyAllowed(owner, row)) {
        val attachment = row.attachment
        var preview by remember(row) { mutableStateOf<ByteArray?>(null) }
        var failed by remember(row) { mutableStateOf(false) }
        DisposableEffect(row) { onDispose { preview?.fill(0) } }
        LaunchedEffect(row) {
            try { preview = repository.historyPreview(owner, code, row) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
        }
        OutlinedButton(onClick = { selected = null }) { Text("Back to history") }
        Text(safeMediaName(attachment.name))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            val bytes = preview
            if (bytes != null) MessengerMediaPreview(attachment, bytes)
            else if (failed) Text("Attachment could not be opened.")
            else LinearProgressIndicator()
        }
        OutlinedButton(enabled = preview != null, onClick = { save(row) }) { Text("Save a copy…") }
    } else {
        OutlinedTextField(query, { query = it.take(120) }, label = { Text("Search history") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(rows, key = { "${it.room.length}:${it.room}${it.id}" }) { message ->
                if (repository.historyAllowed(owner, message)) {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(message.title, style = MaterialTheme.typography.titleSmall)
                            Text((if (message.sender == owner) "You" else message.sender) + " · " + date.format(Date(message.time)),
                                style = MaterialTheme.typography.labelSmall)
                            if (message.body.isNotEmpty()) StyledChatText(message.body)
                            message.attachment?.let { attachment ->
                                TextButton(onClick = { selected = message }) { Text(safeMediaName(attachment.name)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
