package com.vellivex.messenger

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    var selection by remember(owner, state.recovery, access) { mutableStateOf<HistorySelection?>(null) }
    val chat = access?.requestedChat
    val active = if (chat == null) selection else remember(chat) {
        HistorySelection(chat.owner, HistoryAction.Reopen, store = chat.store)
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
    if (owner != null && state.recovery == MessengerRecovery.Ready && (requested || active != null) &&
        (chat == null || repository.consentCurrent(chat))) {
        if (maximumChosen()) {
            MaximumUnavailable("History transfers") {
                access?.requestedChat = null
                selection = null
                onClose()
            }
            return
        }
        key(owner, active, access) {
            EncryptedHistoryPanel(owner, state, repository, picker, active, chat,
                openLocal = { selection = HistorySelection(owner, HistoryAction.Reopen) },
                openDaily = { selection = it },
                sendToPhone = { include ->
                    repository.historyStoreId(owner)?.let { store ->
                        val action = if (include) HistoryAction.ExportWithRestored else HistoryAction.Export
                        selection = HistorySelection(owner, action, store = store, toPhone = true)
                    }
                },
                finishedShare = { selection = null },
                close = { access?.requestedChat = null; selection = null; onClose() })
        }
    }
}

@Composable
private fun EncryptedHistoryPanel(
    owner: String, state: MessengerState, repository: MatrixRepository, picker: HistoryPicker,
    selection: HistorySelection?, chat: RestoredChatScope?, openLocal: () -> Unit, openDaily: (HistorySelection) -> Unit,
    sendToPhone: (Boolean) -> Unit,
    finishedShare: () -> Unit, close: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val shared by HistoryPhoneFile.active.collectAsState()
    var local by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var completed by remember { mutableStateOf<HistoryOutcome?>(null) }
    var copies by remember { mutableStateOf<List<HistoryChoice>?>(null) }
    var transferJob by remember { mutableStateOf<Job?>(null) }
    var missingMedia by remember { mutableStateOf<Pair<HistoryCount, CompletableDeferred<Boolean>>?>(null) }
    var phoneReview by remember { mutableStateOf<HistoryPhoneReview?>(null) }
    val toPhone = selection?.toPhone == true
    val includeRestored = selection?.action == HistoryAction.ExportWithRestored
    val exporting = selection?.action == HistoryAction.Export || includeRestored
    val confirmFullCode = includeRestored || (toPhone && exporting)
    val generated = remember { if (exporting) newHistoryCode() else "" }
    val combining = selection?.action == HistoryAction.Combine
    var combinedChoice by remember { mutableStateOf(false) }
    var savedCode by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var localInput by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val key = if (exporting) generated else normalizeHistoryCode(input)
    val archiveKey = if (combining || combinedChoice || includeRestored) normalizeHistoryCode(localInput) else key
    fun complete(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
    val valid = when {
        includeRestored -> savedCode && confirmedHistoryCode(generated, input) && complete(archiveKey) && archiveKey != key
        confirmFullCode -> savedCode && confirmedHistoryCode(generated, input)
        exporting -> normalizeHistoryCode(input) == generated.takeLast(8)
        else -> complete(key) && (!combining || complete(archiveKey))
    }
    val result = completed
    val history = result?.history
    val access = LocalChatArchive.current
    var showAfter by remember { mutableStateOf<RestoredChatScope?>(null) }
    val checkedCopies = copies
    val daily = selection?.daily
    val dailyChanged = daily != null && AutomaticHistory.revision.collectAsState().value != daily.revision
    if (toPhone && exporting) androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
        transferJob?.cancel()
        // Discard the generated code and offer. A sent file has a separate stop control.
        finishedShare()
    }
    val readingHistory = selection?.action == HistoryAction.Import || combining || selection?.action == HistoryAction.Reopen
    if (readingHistory) androidx.lifecycle.compose.LifecycleResumeEffect(selection) {
        // Picker URIs can survive rotation. Verified results and the backup code cannot.
        onPauseOrDispose {
            transferJob?.cancel()
            transferJob = null
            copies = null
            completed = null
            input = ""
            localInput = ""
            combinedChoice = false
            showAfter = null
            visible = false
        }
    } else if (history != null) androidx.lifecycle.compose.LifecycleResumeEffect(history) {
        onPauseOrDispose { completed = null; input = ""; localInput = ""; visible = false }
    }
    fun select(action: HistoryAction, item: HistoryLine? = null, sendFile: Boolean = false) {
        try { picker.launch(owner, action, checkNotNull(repository.historyStoreId(owner)), item, toPhone = sendFile) }
        catch (_: Exception) { error = "Unable to open Android’s file picker." }
    }
    LaunchedEffect(owner) {
        try { local = withContext(Dispatchers.IO) { repository.historyFile(owner).isFile } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "Finish account recovery first." }
    }
    suspend fun confirmOmissions(counts: HistoryCount) = withContext(Dispatchers.Main.immediate) {
        val decision = CompletableDeferred<Boolean>()
        missingMedia = counts to decision
        try { withTimeoutOrNull(120_000L) { decision.await() } == true }
        finally { missingMedia = null }
    }
    fun transfer(request: HistorySelection, chosen: HistoryChoice? = null, combineCode: String? = null,
        checkedSet: List<HistoryChoice>? = null) {
        if (busy || !valid || (chosen != null && copies?.contains(chosen) != true)) return
        if (checkedSet != null && (toPhone || checkedSet !== copies || (combineCode != null) != local)) return
        if (combineCode != null && ((chosen == null && checkedSet == null) || !local || toPhone || !complete(combineCode))) return
        fun allowed() = chat != null && request.action == HistoryAction.Reopen && request.valid() &&
            access?.requestedChat === chat && lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
            (chat.onlyRoom != null || repository.state.value.selectedRoomId == null) && repository.consentCurrent(chat)
        if (chat != null && !allowed()) { close(); return }
        busy = true
        error = null
        progress = "Preparing encrypted history…"
        transferJob = scope.launch {
            try {
                if (request.action == HistoryAction.Import && chosen == null && checkedSet == null) {
                    visible = false
                    copies = repository.checkHistoryCopies(context.contentResolver, request, key) { message ->
                        scope.launch { progress = message }
                    }
                    return@launch
                }
                if ((chosen != null && !request.toPhone) || combining || checkedSet != null) access?.lock()
                val window = access?.window
                val approved = showAfter
                val outcome = repository.transferHistory(context.contentResolver, request, key,
                    localCode = combineCode ?: if (combining || includeRestored) archiveKey else null, choice = chosen,
                    checkedSet = checkedSet,
                    confirmMissingMedia = ::confirmOmissions) { message ->
                    scope.launch { progress = message }
                }
                if (chat != null) {
                    // A direct unlock must never fall through to the archive browser.
                    if (!allowed() || access == null) { close(); return@launch }
                    val unlock = UnlockedHistory.prepare(repository, chat, checkNotNull(outcome.history), key)
                    ensureActive()
                    if (!allowed()) { close(); return@launch }
                    if (unlock == null) {
                        error = if (chat.onlyRoom == null) "No restored messages are available in your verified chats."
                            else "No restored messages are available for this verified chat."
                        return@launch
                    }
                    if (chat.onlyRoom != null && !unlock.hasAdditionalCopies(chat.onlyRoom)) {
                        error = "No additional copies are available here. Current messages and removals take priority."
                        return@launch
                    }
                    access.unlocked = unlock
                    close()
                    return@launch
                }
                if (request.toPhone) {
                    val file = checkNotNull(outcome.phoneFile)
                    var declined = false
                    val offered = offerHistoryFile(current = {
                        lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED && request.valid() &&
                            request.store == repository.historyStoreId(owner) &&
                            (!exporting || (repository.state.value.connection == MessengerConnection.Synced &&
                                repository.blockSync.value.current))
                    }, confirm = {
                        // Saved copies already have a verified totals screen and a confirmation.
                        if (!exporting) true else {
                            input = ""; localInput = ""; visible = false
                            val review = HistoryPhoneReview(outcome.summary, file.size,
                                outcome.restoredAdded.takeIf { includeRestored }, outcome.restoredExcluded)
                            phoneReview = review
                            val answer = try { withTimeoutOrNull(120_000L) { review.decision.await() } }
                                finally { phoneReview = null }
                            declined = answer == false
                            answer == true
                        }
                    }, share = { openPhoneShare(context, file) }, discard = file::stop)
                    if (offered || declined) finishedShare()
                    else error = "The transfer expired or lost access. Nothing was shared. Prepare the backup again."
                    return@launch
                }
                completed = outcome
                copies = null
                if (combineCode != null) { combinedChoice = true; localInput = combineCode }
                if (combining || combineCode != null) { input = ""; visible = false }
                if (includeRestored) { input = ""; localInput = ""; visible = false }
                if (outcome.history != null) {
                    if (combining || request.action == HistoryAction.Import) access?.saved = false
                    access?.available = true
                    if (approved != null && access != null && approved.onlyRoom == null) {
                        // The archive is already valid on disk. A changed roster must not
                        // convert a successful restore into a failed operation or a new grant.
                        fun current() = lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
                            access.window === window && repository.consentCurrent(approved)
                        val unlock = try {
                            if (current()) UnlockedHistory.prepare(repository, approved, outcome.history,
                                combineCode ?: archiveKey) else null
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                        ensureActive()
                        if (unlock != null && current()) {
                            access.unlocked = unlock
                            close()
                        } else error = "History checked. Couldn’t show it in chats. Check sync and verification."
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (stopped: HistoryExportStopped) {
                error = stopped.problem.explanation
            } catch (_: HistoryAlreadyCombined) {
                error = "No new messages to add. Your saved history is unchanged."
            } catch (_: HistoryCopyConflict) {
                error = "The backups disagree about a message or attachment. Your saved history is unchanged. Review each copy separately."
            } catch (_: Exception) {
                if (chosen != null || checkedSet != null) copies = null
                error = if (checkedSet != null) "Recovery stopped. Check the files, codes, available space and access to all chats. Your saved history is unchanged."
                    else if (request.toPhone) "Could not share this file. Check the code, available storage, chat access and sharing apps. No local archive was replaced."
                    else if (combineCode != null) "Could not combine. Check both codes, the selected file, available space and access to every chat. Your local archive is unchanged."
                    else when (request.action) {
                    HistoryAction.Import -> if (chosen == null)
                        "Could not check these backups. Reopen the picker and check the account and available storage."
                    else "Restore stopped. The file may have changed or become unavailable. Check it again before restoring."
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
                    Text(if (chat == null) "Chat backups" else "Restored messages", style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = close) { Text(if (busy) "Cancel" else "Close") }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                when {
                    busy && phoneReview != null -> HistoryPhoneReviewPanel(checkNotNull(phoneReview))
                    busy && missingMedia != null -> {
                        val (counts, answer) = checkNotNull(missingMedia)
                        HistoryMediaConfirmation(counts) { answer.complete(it) }
                    }
                    busy -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(progress)
                        Text("Keep Messenger open. Closing it or locking the app can interrupt the transfer.")
                    }
                    selection == null -> HistoryBackupSections(phone = { openFiles ->
                        shared?.takeIf { it.forAccount(repository, owner) }?.let { HistoryShareStatus(it) }
                        HistoryPhoneGuide(state.connection == MessengerConnection.Synced, local, fresh = sendToPhone,
                            saved = { select(HistoryAction.Import, sendFile = true) }, receive = { select(HistoryAction.Import) })
                        TextButton(onClick = openFiles) { Text("Use a local or cloud file") }
                    }, daily = {
                        HistoryScheduleSettings(repository, owner, openDaily) { select(HistoryAction.Schedule) }
                    }, files = {
                        var remove by remember { mutableStateOf(false) }
                        Text("Save a file or use cloud storage", style = MaterialTheme.typography.titleMedium)
                        Text("In Android’s file picker, choose a folder on this phone or an available cloud provider. Keep the backup code in a separate, private place.")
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
                        Text("Check up to $HISTORY_KEEP files that use the same backup code. Restore one file or combine verified backups to recover missing messages and attachments.")
                        OutlinedButton(onClick = { select(HistoryAction.Import) }) {
                            Text("Check or restore backups")
                        }
                        if (local) {
                            if (access != null && access.saved) {
                                Text("A backup code was saved on this phone. It can reopen eligible copies after App Lock if the file, lock and verified chats still match.")
                                HistoryResumeAction(repository, access, owner, allowSave = false)
                            }
                            if (access?.unlocked != null) TextButton(onClick = { access.lock() }) {
                                Text("Hide restored messages in all chats")
                            }
                            Button(onClick = openLocal) { Text("Read restored history") }
                            if (!remove) TextButton(onClick = { remove = true }) { Text("Remove restored copy") }
                            else {
                                Text("Remove the encrypted copy on this phone? External copies will remain.")
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        try {
                                            access?.lock()
                                            val deleted = withContext(Dispatchers.IO) {
                                                historyArchiveChanges.withLock {
                                                    val file = repository.historyFile(owner)
                                                    repository.forgetHistoryResume(owner, checkNotNull(file.parentFile).name)
                                                    file.delete()
                                                }
                                            }
                                            if (deleted) { local = false; remove = false; access?.available = false; access?.saved = false } else error = "Could not remove the local archive."
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (_: Exception) { error = "Could not remove the local archive." }
                                    }
                                }) { Text("Remove local copy") }
                                TextButton(onClick = { remove = false }) { Text("Keep copy") }
                            }
                        }
                    })
                    dailyChanged && history == null -> Text("The daily backup list changed. Close this screen and open Daily again to check the current copies.")
                    selection.action == HistoryAction.Schedule -> HistoryScheduleSetup(repository, selection, local, close)
                    selection.action == HistoryAction.Import && selection.copies.isEmpty() -> {
                        Text("Choose one to $HISTORY_KEEP readable backup files in Android’s file picker.")
                        OutlinedButton(onClick = { select(HistoryAction.Import, sendFile = toPhone) }) { Text("Choose files again") }
                    }
                    checkedCopies != null -> HistoryRecoveryResults(checkedCopies,
                        retry = { input = ""; error = null; copies = null },
                        chooseFiles = { select(HistoryAction.Import, sendFile = toPhone) }, toPhone = toPhone,
                        combine = if (local && !toPhone && state.connection == MessengerConnection.Synced)
                            { chosen, previousCode -> transfer(selection, chosen, previousCode) } else null,
                        recoverSet = if (!toPhone && state.connection == MessengerConnection.Synced)
                            { previousCode -> transfer(selection, combineCode = previousCode, checkedSet = checkedCopies) } else null,
                        showOption = { ShowAfterRestore(repository, owner, showAfter) { showAfter = it } },
                        restore = { chosen -> transfer(selection, chosen) })
                    history != null -> HistoryBrowser(owner, state, repository, archiveKey, history,
                        save = { select(HistoryAction.SaveAttachment, it) }, close = close) {
                        if (selection.action == HistoryAction.Import && !combinedChoice)
                            Text("Restored on this phone. Live chats stay unchanged. Check your messages and open a few attachments before retiring the old phone.")
                        if (combining || combinedChoice) Text("Histories combined. Use the original code for this phone’s local archive to open it again.")
                    }
                    result != null -> {
                        if (exporting) {
                            Text(if (result.summary.unavailable == 0) "Backup saved and verified"
                                else "Partial backup saved", style = MaterialTheme.typography.titleMedium)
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
                        if (toPhone && exporting) {
                            Text("Send an encrypted backup", style = MaterialTheme.typography.titleMedium)
                            Text("Only the encrypted file goes to the app you choose. It can keep a copy. Access to open it expires after 10 minutes.")
                            Text("Timed, view-once and hidden messages are excluded. Preparing attachments can use mobile data.")
                        }
                        if (exporting && (!confirmFullCode || !savedCode)) {
                            Text("Save this backup code separately", style = MaterialTheme.typography.titleMedium)
                            Text("This code opens only this backup. If you lose it, we cannot restore this file.")
                            Text(generated.chunked(8).chunked(2).joinToString("\n") { it.joinToString(" ") },
                                fontFamily = FontFamily.Monospace)
                            if (confirmFullCode) {
                                Text(if (includeRestored) "You’ll need all 64 characters to confirm the new code and your existing code to unlock the restored copy. This applies only to this export."
                                    else "Write all 64 characters down. You’ll confirm them before choosing a transfer app.")
                                Button(onClick = { savedCode = true }) { Text("I saved the new code") }
                                return@entry
                            }
                        } else if (includeRestored) {
                            Text("Verify the archive on this phone and confirm the new 64-character code. The new file will open with the new code alone.")
                            Text("Only eligible restored messages and files from verified chats are added. If a file no longer downloads, its matching archived copy can be included. Sender details come from your archive. Daily backups stay unchanged.")
                        } else if (toPhone && exporting) {
                            Text("Enter the complete new code you just saved. Keep it separate from the file.")
                        } else {
                            if (combining) {
                                Text("Enter both 64-character codes. The combined copy stays on this phone under the existing local code. For duplicate messages, this phone’s copy wins. Both external files stay unchanged.")
                                Text("All chats must still be verified and accessible. Combining needs space for the incoming file and the combined copy.")
                            } else if (chat != null) RestoredChatNotice(chat.onlyRoom == null)
                            else Text("Enter the 64-character code from the original backup. Keep the file and code separate.")
                            if (selection.action == HistoryAction.Import) {
                                if (toPhone) Text("Send a saved backup", style = MaterialTheme.typography.titleMedium)
                                if (daily != null) Text("Daily backups · newest first. Use this schedule’s code. Each file must match the copy recorded when it was saved.")
                                Text("Files selected · " + selection.copies.size)
                                Text("This checks each file for this account and code. Your chats and restored copy stay unchanged. Allow room for one encrypted file at a time. A cloud provider may use mobile data.")
                            }
                            if (selection.action == HistoryAction.SaveAttachment) Text("Saving this attachment makes an unencrypted copy outside Messenger.")
                        }
                        if (combining || includeRestored) {
                            HistoryCodeField("Current local archive code", localInput, visible, 64) { localInput = it }
                        }
                        val label = when {
                            confirmFullCode -> "Confirm new backup code"
                            exporting -> "Last 8 characters"
                            combining -> "Incoming backup code"
                            else -> "Backup code"
                        }
                        HistoryCodeField(label, input, visible, if (exporting && !confirmFullCode) 8 else 64) { input = it }
                        if (confirmFullCode && normalizeHistoryCode(input).length >= 64 && !confirmedHistoryCode(generated, input))
                            Text("The new code does not match.", color = MaterialTheme.colorScheme.error)
                        if (includeRestored && archiveKey == key)
                            Text("Enter the previous code for the archive on this phone.", color = MaterialTheme.colorScheme.error)
                        if (chat == null && (combining || selection.action == HistoryAction.Reopen))
                            ShowAfterRestore(repository, owner, showAfter) { showAfter = it }
                        TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide code" else "Show code") }
                        Button(onClick = { transfer(selection) }, enabled = valid) {
                            Text(if (toPhone && exporting) "Encrypt and review backup" else when (selection.action) {
                                HistoryAction.Schedule -> "Enable daily backups"
                                HistoryAction.Export -> "Encrypt and save"
                                HistoryAction.ExportWithRestored -> "Verify and save both histories"
                                HistoryAction.Import -> "Check backups"
                                HistoryAction.Combine -> "Verify and combine"
                                HistoryAction.SaveAttachment -> "Save decrypted copy"
                                HistoryAction.Reopen -> when {
                                    chat?.onlyRoom != null -> "Show in this chat only"
                                    chat != null || showAfter != null -> "Show in verified chats"
                                    else -> "Read history"
                                }
                            })
                        }
                        if (confirmFullCode) TextButton(onClick = {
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
internal fun RestoredChatNotice(allChats: Boolean = false) {
    if (allChats) {
        Text("Enter the 64-character backup code to unlock your local history.")
        Text(RESTORED_CHAT_EXPLANATION)
        return
    }
    Text("Enter the 64-character backup code to see local copies in date order alongside this chat.")
    Text("Copies are read only. Sender details come from the backup. Live messages take priority. " +
        "Leaving this chat or switching apps hides the copies.")
}

private const val RESTORED_CHAT_EXPLANATION =
    "Read-only copies appear in currently verified chats and message search until you leave the app. " +
        "Sender details come from the backup. Live messages take priority. " +
        "After unlocking App Lock, choose Remember in the inbox to reopen copies on future unlocks."

@Composable
private fun ShowAfterRestore(repository: MatrixRepository, owner: String, approved: RestoredChatScope?,
    choose: (RestoredChatScope?) -> Unit) {
    val access = LocalChatArchive.current ?: return
    val status by repository.blockSync.collectAsState()
    val state by repository.state.collectAsState()
    val offered = remember(access, state.rooms, state.connection, state.userId, state.verification, state.recovery, status) {
        RestoredChatScope.verifiedChats(state, repository.historyStoreId(owner), repository.safetyPolicy(owner),
            status.current)?.takeIf { it.owner == owner }
    }
    if (offered == null && approved == null) return
    FilterChip(selected = approved != null, onClick = { choose(if (approved == null) offered else null) },
        label = { Text("Show in verified chats and search") })
    if (approved != null) Text(RESTORED_CHAT_EXPLANATION, style = MaterialTheme.typography.bodySmall)
}

// Entry feedback is based only on what the user typed. Existing code checks still govern every action.
internal fun historyCodeHint(input: String, expected: Int): String {
    val typed = normalizeHistoryCode(input)
    return when {
        typed.any { it !in '0'..'9' && it !in 'a'..'f' } -> "Use digits 0–9 and letters A–F. Spaces and hyphens are optional."
        typed.length > expected -> "Too many characters. Enter exactly $expected."
        else -> "${typed.length} of $expected characters"
    }
}

@Composable
private fun HistoryCodeField(label: String, input: String, visible: Boolean, expected: Int, edit: (String) -> Unit) {
    CompositionLocalProvider(androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides null) {
        if (secureSecretField(label, input, edit, true, 96, visible = visible))
            Text(historyCodeHint(input, expected))
        else OutlinedTextField(input, { if (it.length <= 96) edit(it) },
            label = { Text(label) }, supportingText = { Text(historyCodeHint(input, expected)) },
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth())
    }
}

@Composable
internal fun HistoryMediaConfirmation(counts: HistoryCount, answer: (Boolean) -> Unit) {
    androidx.lifecycle.compose.LifecycleResumeEffect(counts) {
        onPauseOrDispose { answer(false) }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Some attachments could not be saved", style = MaterialTheme.typography.titleMedium)
        Text("Missing media messages · ${counts.unavailable}")
        Text("Messages ready · ${counts.messages}   Attachments ready · ${counts.attachments}")
        Text("Stop and try again for a complete copy. If you save now, the missing media messages will be left out. Keep your original chats and earlier backups.")
        Button(onClick = { answer(false) }) { Text("Stop backup") }
        OutlinedButton(onClick = { answer(true) }) { Text("Save partial backup") }
    }
}

@Composable
internal fun HistoryRecoveryResults(
    choices: List<HistoryChoice>, retry: () -> Unit, chooseFiles: () -> Unit, toPhone: Boolean = false,
    combine: ((HistoryChoice, String) -> Unit)? = null,
    recoverSet: ((String?) -> Unit)? = null,
    showOption: @Composable () -> Unit = {},
    restore: (HistoryChoice) -> Unit,
) {
    var selected by remember(choices) { mutableStateOf<HistoryChoice?>(null) }
    var merge by remember(choices, toPhone, combine != null) { mutableStateOf<HistoryChoice?>(null) }
    val valid = choices.count { it.check != null }
    val allowSet = !toPhone && recoverSet != null && valid >= 2
    var reviewingSet by remember(choices, allowSet, combine != null) { mutableStateOf(false) }
    val daily = choices.firstOrNull()?.request?.daily != null
    val dates = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (choices.size == 1) (if (valid == 1) "Backup verified" else "Backup could not be verified")
            else "Verified $valid of ${choices.size} backups", style = MaterialTheme.typography.titleMedium)
        Text(if (toPhone) "Choose one checked file to send. All included chats must still be accessible. This phone’s restored history stays unchanged."
            else "Nothing has been restored. Only eligible messages in verified chats will appear.")
        if (!toPhone && valid > 0) showOption()
        if (daily && choices.size > 1) Text("Newest daily backup first.")
        if (allowSet) {
            Text("Collect messages and attachments from the verified files in one local archive. Matching copies appear once.")
            Button(onClick = { reviewingSet = true }) { Text("Combine $valid verified backups") }
        }
        if (!toPhone && combine != null && valid > 0)
            Text("Combine to keep your local history and add missing messages. Restore replaces your local history.")
        choices.forEachIndexed { index, choice ->
            val counts = choice.check?.counts
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Copy ${index + 1}", style = MaterialTheme.typography.titleSmall)
                    choice.label?.let { label ->
                        Text(label, style = MaterialTheme.typography.bodySmall)
                        backupTimeInName(label)?.let { Text("Date in filename · " + dates.format(Date(it))) }
                    }
                    if (counts == null) {
                        Text(if (daily) "Could not verify this daily copy. Check your code, folder access and free space. A changed file cannot be used here."
                            else "Could not verify. Check the code, account, file and free space.",
                            color = MaterialTheme.colorScheme.error)
                    } else {
                        Text("Messages · ${counts.messages}   Attachments · ${counts.attachments}")
                        if (counts.unavailable > 0) Text("Unavailable when backed up · " + counts.unavailable)
                        if (!toPhone && combine != null) {
                            Button(onClick = { merge = choice }) { Text("Combine copy ${index + 1}") }
                        }
                        Button(onClick = { selected = choice }) { Text(if (toPhone) "Send copy ${index + 1}" else "Restore copy ${index + 1}") }
                    }
                }
            }
        }
        OutlinedButton(onClick = retry) { Text("Check with another code") }
        TextButton(onClick = chooseFiles) { Text("Choose other files") }
    }
    if (reviewingSet && recoverSet != null && allowSet) {
        var previous by remember(choices) { mutableStateOf("") }
        val normalized = normalizeHistoryCode(previous)
        val linked = combine != null
        val numbers = choices.mapIndexedNotNull { i, choice -> if (choice.check != null) i + 1 else null }
        AlertDialog(onDismissRequest = { reviewingSet = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("Recover messages and attachments?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Verified copies to use · " + numbers.joinToString())
                    if (valid < choices.size) Text("Unverified copies will be skipped.")
                    Text("All included chats must still be accessible. Conflicting messages stop recovery. Older backups may include messages deleted later.")
                    Text("Live chats and external files stay unchanged. Allow space for a combined archive and one temporary encrypted copy.")
                    if (linked) {
                        Text("Keep the archive on this phone and add missing items. Its current code will open the combined history. If your daily backups include this archive, set up the schedule again.")
                        HistoryCodeField("Current local archive code", previous, false, 64) { previous = it }
                    } else Text("Open the new local archive with the same code you used to check these files.")
                }
            },
            confirmButton = {
                Button(enabled = !linked || normalized.length == 64 && normalized.all { it in '0'..'9' || it in 'a'..'f' },
                    onClick = { reviewingSet = false; recoverSet(if (linked) normalized else null) }) { Text("Recover together") }
            },
            dismissButton = { TextButton(onClick = { reviewingSet = false }) { Text("Cancel") } })
    }
    if (!toPhone && combine != null) merge?.let { chosen ->
        var code by remember(chosen) { mutableStateOf("") }
        val normalized = normalizeHistoryCode(code)
        AlertDialog(onDismissRequest = { merge = null },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("Combine copy ${choices.indexOf(chosen) + 1}?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Enter the code for the archive already on this phone. The combined history keeps that code and prefers your local copies of duplicate messages.")
                    Text("All chats must still be verified and accessible. Live chats and external files stay unchanged. If daily backups include this archive, set up the schedule again.")
                    HistoryCodeField("Current local archive code", code, false, 64) { code = it }
                }
            },
            confirmButton = {
                Button(enabled = normalized.length == 64 && normalized.all { it in '0'..'9' || it in 'a'..'f' },
                    onClick = { merge = null; combine(chosen, normalized) }) { Text("Combine now") }
            },
            dismissButton = { TextButton(onClick = { merge = null }) { Text("Cancel") } })
    }
    selected?.let { chosen ->
        AlertDialog(onDismissRequest = { selected = null },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(if (toPhone) "Send this encrypted backup?" else "Restore copy ${choices.indexOf(chosen) + 1}?") },
            text = { Text(if (toPhone) "Messenger checks the file again and gives the app you choose up to 10 minutes to open an encrypted copy. That app can keep it. Your backup code stays here."
                else "Messenger will check the same file again and replace any restored archive on this phone. Live chats and external files stay unchanged. If daily backups include the previous archive, set up that schedule again.") },
            confirmButton = { Button(onClick = { selected = null; restore(chosen) }) { Text(if (toPhone) "Choose transfer app" else "Restore now") } },
            dismissButton = { TextButton(onClick = { selected = null }) { Text("Cancel") } })
    }
}

internal data class HistoryAvailability(val messages: Int, val attachments: Int)
internal class HistoryBrowserResult(val available: HistoryAvailability, val matches: List<HistoryLine>)

// Count only eligible rows, before applying the local search. Changing a query should
// never make a successful restore look incomplete or reveal a hidden row's metadata.
internal fun historyBrowserResult(rows: List<HistoryLine>, query: String, filesOnly: Boolean,
    roomId: String? = null, titles: Map<String, String> = emptyMap(),
    allowed: (HistoryLine) -> Boolean): HistoryBrowserResult {
    val needle = query.trim()
    var messages = 0
    var attachments = 0
    val matches = rows.filter { row ->
        if (!allowed(row)) return@filter false
        messages++
        if (row.attachment != null) attachments++
        (roomId == null || row.room == roomId) && (!filesOnly || row.attachment != null) &&
            ((titles[row.room] ?: row.title).contains(needle, true) || row.matchesHistory(needle))
    }.sortedByDescending { it.time }
    return HistoryBrowserResult(HistoryAvailability(messages, attachments), matches)
}

@Composable
internal fun HistoryAvailabilityPanel(counts: HistoryCount, available: HistoryAvailability) {
    Surface(Modifier.fillMaxWidth(), color = VxRaised, contentColor = VxWhite, shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Read-only history", style = MaterialTheme.typography.titleMedium)
            Text("Messages available · ${available.messages} of ${counts.messages}")
            Text("Attachments available · ${available.attachments} of ${counts.attachments}")
            if (counts.unavailable > 0) {
                Text("Media messages left out at backup time · ${counts.unavailable}", color = VxCoral)
                Text("Combined histories count each backup’s omissions. Another copy may have recovered some of these files.",
                    style = MaterialTheme.typography.bodySmall, color = VxMuted)
            }
            if (available.messages < counts.messages)
                Text("Some messages are hidden. Check sync and contact verification. Privacy settings can also limit what appears.",
                    style = MaterialTheme.typography.bodySmall, color = VxMuted)
        }
    }
}

@Composable
private fun ColumnScope.HistoryBrowser(
    owner: String, state: MessengerState, repository: MatrixRepository, code: String,
    history: HistoryIndex, save: (HistoryLine) -> Unit, close: () -> Unit, actions: @Composable () -> Unit,
) {
    val maximum = maximumChosen()
    var query by remember(maximum) { mutableStateOf("") }
    if (maximum) return
    var filesOnly by remember { mutableStateOf(false) }
    var roomId by remember(history) { mutableStateOf(state.selectedRoomId) }
    val list = rememberLazyListState()
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val status by repository.blockSync.collectAsState()
    val store = repository.historyStoreId(owner)
    val policy = repository.safetyPolicy(owner)
    val rooms = remember(state.rooms) { state.rooms.associateBy { it.id } }
    val titles = remember(rooms) { rooms.mapValues { it.value.title } }
    val permissions = remember(history, state.rooms, state.connection, state.verification, status, store, policy) {
        repository.restoredAccess(owner, history.storeId)
    }
    val guard by repository.restoredGuard.collectAsState()
    var selected by remember(history, permissions, guard) { mutableStateOf<HistoryLine?>(null) }
    var available by remember(history, permissions, guard) { mutableStateOf<HistoryAvailability?>(null) }
    var filtered by remember(history, permissions, guard, query, filesOnly, roomId) { mutableStateOf<List<HistoryLine>?>(null) }
    LaunchedEffect(history, permissions, guard, query, filesOnly, roomId) {
        val result = withContext(Dispatchers.Default) {
            historyBrowserResult(history.rows, query, filesOnly, roomId, titles) { row ->
                ensureActive()
                permissions[row.room]?.allows(row) == true && repository.historyCopyAllowed(owner, row, store)
            }
        }
        selected?.let { if (it !in result.matches) selected = null }
        available = result.available
        filtered = result.matches
    }
    val access = LocalChatArchive.current
    val scope = rememberCoroutineScope()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    var opening by remember(history) { mutableStateOf(false) }
    var unavailable by remember(history) { mutableStateOf(false) }
    fun showVerifiedChats() {
        if (opening || access == null || lifecycle.currentState != androidx.lifecycle.Lifecycle.State.RESUMED) return
        val consent = RestoredChatScope.verifiedChats(repository.state.value, repository.historyStoreId(owner),
            repository.safetyPolicy(owner), repository.blockSync.value.current)
        if (consent == null) { unavailable = true; return }
        val window = access.window
        opening = true
        unavailable = false
        scope.launch {
            try {
                val unlock = UnlockedHistory.prepare(repository, consent, history, code)
                ensureActive()
                if (unlock != null && access.window === window &&
                    lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) {
                    access.unlocked = unlock
                    close()
                } else unavailable = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                unavailable = true
            } finally { opening = false }
        }
    }
    fun openChat(message: HistoryLine) {
        if (opening || access == null) return
        val now = repository.state.value
        val target = RestoredChatTarget.from(history, message, now, repository.historyStoreId(owner),
            repository.safetyPolicy(owner), repository.blockSync.value.current)
        if (target == null || now.busy) {
            unavailable = true
            return
        }
        opening = true
        unavailable = false
        scope.launch {
            var opened = false
            fun current() = lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
                repository.restoredTargetCurrent(target) && repository.historyAllowed(owner, message)
            try {
                if (!current()) return@launch
                access.opening = target
                access.unlocked = null
                if (now.selectedRoomId == null && !repository.openRestoredChat(target)) return@launch
                ensureActive()
                if (access.opening !== target || repository.state.value.selectedRoomId != target.room ||
                    !current()) return@launch
                val consent = RestoredChatScope.active(repository.state.value, repository.historyStoreId(owner),
                    repository.safetyPolicy(owner), repository.blockSync.value.current) ?: return@launch
                val unlock = UnlockedHistory.prepare(repository, consent, history, code, message) ?: return@launch
                ensureActive()
                if (access.opening !== target || !current()) return@launch
                access.unlocked = unlock
                opened = true
                close()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Do not expose account or room identifiers in error messages.
            } finally {
                if (access.opening === target) access.opening = null
                unavailable = !opened
                opening = false
            }
        }
    }
    if (opening) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text("Opening verified chat…")
        return
    }
    if (unavailable) Text("Couldn’t open that chat. Check sync and verification, then try again.",
        color = MaterialTheme.colorScheme.error)
    val rows = filtered.orEmpty()
    val row = selected
    if (!maximumChosen() && row != null && row in rows && row.attachment != null && repository.historyCopyAllowed(owner, row, store)) {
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
        LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item("summary") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    available?.let { HistoryAvailabilityPanel(history.counts, it) }
                    actions()
                    if (access != null && history.owner == owner && history.storeId == store) {
                        Text("Open one result to show read-only copies in that chat until you leave it. " +
                            "Sender details come from the backup. Live chats use your usual read receipt settings.")
                        Text(RESTORED_CHAT_EXPLANATION)
                        Button(onClick = ::showVerifiedChats, enabled = status.current &&
                            state.connection == MessengerConnection.Synced && !state.busy) {
                            Text("Show in verified chats")
                        }
                    }
                }
            }
            item("search") {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val selectedRoom = roomId
                    if (selectedRoom != null) {
                        if (selectedRoom in permissions) Text("In " + titles[selectedRoom].orEmpty(),
                            style = MaterialTheme.typography.titleSmall)
                        OutlinedButton(onClick = { roomId = null }) { Text("Search all verified chats") }
                    }
                    CompositionLocalProvider(androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides null) {
                        OutlinedTextField(query, { query = it.take(120) }, label = { Text("Search history") },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                    }
                    if (history.counts.attachments > 0)
                        FilterChip(selected = filesOnly, onClick = { filesOnly = !filesOnly }, label = { Text("Attachments only") })
                    if (filtered == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else if (query.isNotBlank() || filesOnly || selectedRoom != null)
                        Text(if (rows.isEmpty()) "No matching items." else "Matching items · ${rows.size}",
                            style = MaterialTheme.typography.bodySmall)
                }
            }
            items(rows, key = { "${it.room.length}:${it.room}${it.id}" }) { message ->
                val room = rooms[message.room] ?: return@items
                if (permissions[message.room]?.allows(message) == true && repository.historyCopyAllowed(owner, message, store)) {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(room.title, style = MaterialTheme.typography.titleSmall)
                            Text("Sender in backup · " + message.sender + " · " + date.format(Date(message.time)),
                                style = MaterialTheme.typography.labelSmall)
                            if (message.body.isNotEmpty()) StyledChatText(message.body)
                            message.attachment?.let { attachment ->
                                TextButton(onClick = { selected = message }) {
                                    Text(if (LocalHoldToRead.current) "Open attachment" else safeMediaName(attachment.name))
                                }
                            }
                            RestoredChatControls(state, room, message, roomId == null, access != null, limit = {
                                roomId = room.id
                                scope.launch { list.scrollToItem(1) }
                            }, open = { openChat(message) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RestoredChatControls(
    state: MessengerState, room: MessengerRoom, message: HistoryLine, allRooms: Boolean,
    canUnlock: Boolean, limit: () -> Unit, open: () -> Unit,
) {
    val owner = state.userId ?: return
    if (room.id != message.room || state.connection != MessengerConnection.Synced ||
        state.recovery != MessengerRecovery.Ready) return
    if (allRooms) TextButton(onClick = limit) { Text("Search only this chat") }
    if (!canUnlock || !room.inboxReadable(owner, state.verification?.userId) ||
        (state.selectedRoomId != null && state.selectedRoomId != room.id)) return
    if (state.selectedRoomId == room.id && state.messages.any { it.id == message.id }) {
        Text("A live message takes priority here.", style = MaterialTheme.typography.bodySmall)
    } else OutlinedButton(onClick = open, enabled = !state.busy) {
        Text(if (state.selectedRoomId == null) "Open in verified chat" else "Jump to restored copy")
    }
}
