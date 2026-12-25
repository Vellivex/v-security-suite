package com.vellivex.messenger

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class HistoryAction { Export, ExportWithRestored, Import, Combine, Reopen, SaveAttachment, Schedule }

// An import, combination and explicit removal must not race to replace the same local archive.
internal val historyArchiveChanges = Mutex()

internal fun MatrixRepository.restoredAccess(owner: String, store: String?): Map<String, RestoredRoomAccess> {
    val current = state.value
    if (store == null || historyStoreId(owner) != store || !blockSync.value.current ||
        current.userId != owner || current.recovery != MessengerRecovery.Ready ||
        current.connection != MessengerConnection.Synced) return emptyMap()
    val policy = safetyPolicy(owner) ?: return emptyMap()
    return current.rooms.mapNotNull { room ->
        RestoredRoomAccess.verified(owner, room, policy, current.verification?.userId)?.let { room.id to it }
    }.toMap()
}

// Apply the open timeline's known edits, removals and timers to the archive
// browser, attachment exports and merges too. A pending or stale guard fails closed.
internal fun MatrixRepository.historyCopyAllowed(owner: String, line: HistoryLine, store: String?): Boolean {
    if (store == null || historyStoreId(owner) != store || !historyAllowed(owner, line)) return false
    if (state.value.selectedRoomId != line.room) return true
    val hidden = restoredGuard.value?.hiddenFor(owner, store, line.room) ?: return false
    return line.id !in hidden
}

private fun MatrixRepository.canOpenHistoryMedia(owner: String, line: HistoryLine, store: String?) =
    !maximumRestricted(owner) && restoredAccess(owner, store)[line.room]?.allows(line) == true &&
        historyCopyAllowed(owner, line, store)

internal class HistorySelection(
    val owner: String, val action: HistoryAction, val uri: Uri? = null,
    val room: String? = null, val event: String? = null, val at: Long = SystemClock.elapsedRealtime(),
    val store: String? = null, val copies: List<Uri> = emptyList(),
    val toPhone: Boolean = false, val daily: DailyHistoryCopies? = null,
) {
    fun valid() = SystemClock.elapsedRealtime() - at in 0L..900_000L && daily?.current(this) != false
}

// Android can return data, ClipData, or both. Never quietly truncate an oversized
// choice or follow a file path supplied by another app.
internal fun historyPickerCopies(data: Intent?): List<Uri> {
    val clip = data?.clipData
    if (clip != null && clip.itemCount > HISTORY_KEEP) return emptyList()
    val result = linkedSetOf<Uri>()
    data?.data?.let(result::add)
    if (clip != null) {
        for (i in 0 until clip.itemCount) result.add(clip.getItemAt(i).uri ?: return emptyList())
    }
    if (result.size !in 1..HISTORY_KEEP || result.any {
            it.scheme != ContentResolver.SCHEME_CONTENT || it.authority.isNullOrBlank() || it.toString().length > 8192
        }) return emptyList()
    return result.toList()
}

// Store only routing information across Android document picker and App Lock. Keys and message
// bodies never enter these routing objects. Only a confirmed schedule takes a persistent grant.
internal class HistoryDocuments : ViewModel() {
    var pending: HistorySelection? = null
    var result by mutableStateOf<HistorySelection?>(null)
}

internal class HistoryPicker(private val activity: ComponentActivity) {
    val documents: HistoryDocuments get() = ViewModelProvider(activity)[HistoryDocuments::class.java]
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { reply ->
        val state = documents
        val request = state.pending ?: return@registerForActivityResult
        state.pending = null
        val uri = reply.data?.data
        if (reply.resultCode != Activity.RESULT_OK || !request.valid()) return@registerForActivityResult
        if (request.action == HistoryAction.Import) {
            val copies = historyPickerCopies(reply.data)
            state.result = HistorySelection(request.owner, request.action, store = request.store, copies = copies,
                toPhone = request.toPhone)
        } else if (uri?.scheme == ContentResolver.SCHEME_CONTENT && uri.authority?.isNotEmpty() == true) {
            state.result = HistorySelection(request.owner, request.action, uri, request.room, request.event, store = request.store)
        }
    }

    fun launch(owner: String, action: HistoryAction, store: String, line: HistoryLine? = null, toPhone: Boolean = false) {
        require(!toPhone || action == HistoryAction.Import)
        val intent = when (action) {
            HistoryAction.Schedule -> Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            HistoryAction.Export, HistoryAction.ExportWithRestored -> Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, "Vellivex-" + System.currentTimeMillis() + ".vxh")
            HistoryAction.Import -> Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            HistoryAction.Combine -> Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
            HistoryAction.SaveAttachment -> {
                val metadata = requireNotNull(line?.attachment)
                Intent(Intent.ACTION_CREATE_DOCUMENT).setType(safeMediaMime(metadata.mimeType))
                    .putExtra(Intent.EXTRA_TITLE, safeMediaName(metadata.name))
            }
            HistoryAction.Reopen -> error("No picker for a local history")
        }
        val state = documents
        check(state.pending == null)
        state.pending = HistorySelection(owner, action, room = line?.room, event = line?.id, store = store, toPhone = toPhone)
        state.result = null
        if (action != HistoryAction.Schedule) intent.addCategory(Intent.CATEGORY_OPENABLE)
        try { launcher.launch(intent) }
        catch (error: RuntimeException) { state.pending = null; throw error }
    }
}

internal class HistoryOutcome(
    val summary: HistoryCount, val history: HistoryIndex? = null, val written: ByteArray? = null, val readBack: ByteArray? = null,
    val restoredAdded: Int = 0, val restoredExcluded: Int = 0,
    val phoneFile: HistoryPhoneFile? = null,
)

internal class HistoryOutput(val checkActive: () -> Unit, val create: () -> Uri,
    val archive: ScheduledArchive? = null)

/** Never store this result, the entered code or a verified index in the picker ViewModel. */
internal class HistoryChoice(val request: HistorySelection, val source: Uri, val label: String?, val check: CheckedHistory?) {
    override fun toString() = "HistoryChoice(redacted)"
}

/** One temporary file at a time. A corrupt or inaccessible copy must not hide the other choices. */
internal suspend fun MatrixRepository.checkHistoryCopies(
    resolver: ContentResolver, request: HistorySelection, code: String, progress: (String) -> Unit,
): List<HistoryChoice> = withContext(Dispatchers.IO) {
    require(request.action == HistoryAction.Import && request.store != null && request.valid())
    require(request.copies.size in 1..HISTORY_KEEP && request.copies.distinct().size == request.copies.size)
    val operation = currentCoroutineContext()
    val revision = MessengerErasure.revision.value
    fun active() {
        operation.ensureActive()
        check(request.valid() && MessengerErasure.revision.value == revision)
        check(historyStoreId(request.owner) == request.store)
    }
    active()
    val local = historyFile(request.owner)
    val directory = checkNotNull(local.parentFile)
    check(directory.name == request.store)
    request.copies.mapIndexed { index, uri ->
        active()
        request.daily?.requireAccess(request, resolver)
        progress("Checking backup " + (index + 1) + " of " + request.copies.size + "…")
        val label = request.daily?.label(uri) ?: try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.take(256)?.let(::safeMediaName) else null
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        active()
        val checked = try {
            CheckedHistory.inspect(directory, request.owner, code,
                { checkNotNull(resolver.openInputStream(uri)) }, ::active)
                .takeIf { request.daily?.matches(uri, it) != false }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        // Session loss and erasure invalidate every result, including earlier successes.
        active()
        check(local == historyFile(request.owner))
        request.daily?.requireAccess(request, resolver)
        active()
        HistoryChoice(request, uri, label, checked)
    }
}

internal suspend fun MatrixRepository.transferHistory(
    resolver: ContentResolver, request: HistorySelection, code: String, background: HistoryOutput? = null,
    localCode: String? = null, choice: HistoryChoice? = null,
    checkedSet: List<HistoryChoice>? = null,
    confirmMissingMedia: suspend (HistoryCount) -> Boolean = { false }, progress: (String) -> Unit,
): HistoryOutcome {
    if (request.toPhone) {
        require(background == null && request.uri == null && request.store != null &&
            request.action in setOf(HistoryAction.Export, HistoryAction.ExportWithRestored, HistoryAction.Import))
    }
    // A multi-file action is bound to one explicit, complete check on this sign-in.
    // Unverified choices are reported to the user and never opened again here.
    val batch = checkedSet?.let { results ->
        require(request.action == HistoryAction.Import && !request.toPhone && request.store != null &&
            choice == null && background == null && request.valid())
        require(request.copies.size in 2..HISTORY_KEEP && request.copies.distinct().size == request.copies.size)
        require(results.map { it.source } == request.copies && results.all { it.request === request })
        results.filter { it.check != null }.also { checked ->
            require(checked.size >= 2 && checked.all {
                request.daily?.matches(it.source, checkNotNull(it.check)) != false
            })
        }
    }
    if (request.action == HistoryAction.Import && batch == null) {
        require(choice != null && choice.check != null && choice.request === request)
        require(request.store != null && choice.source in request.copies && background == null)
        require(!request.toPhone || localCode == null)
        require(request.daily?.matches(choice.source, choice.check) != false)
    } else require(choice == null)
    if (request.action == HistoryAction.ExportWithRestored) {
        // A manual export cannot grant a future worker access. Only an explicitly
        // bound schedule may include the same, unchanged archive on this account.
        require(request.store != null && localCode != null)
        if (background != null) require(background.archive?.code == localCode)
        return historyArchiveChanges.withLock {
            transferCheckedHistory(resolver, request, code, background, localCode, null, null, confirmMissingMedia, progress)
        }
    }
    return transferCheckedHistory(resolver, request, code, background, localCode, choice, batch, confirmMissingMedia, progress)
}

private suspend fun MatrixRepository.transferCheckedHistory(
    resolver: ContentResolver, request: HistorySelection, code: String, background: HistoryOutput?,
    localCode: String?, choice: HistoryChoice?, batch: List<HistoryChoice>?, confirmMissingMedia: suspend (HistoryCount) -> Boolean,
    progress: (String) -> Unit,
): HistoryOutcome = withContext(Dispatchers.IO) {
    val owner = request.owner
    val saved = historyFile(owner)
    val store = checkNotNull(saved.parentFile).name
    check(request.store == null || request.store == store)
    val context = currentCoroutineContext()
    // Pin this consent and safety snapshot until the provider's final readback completes.
    val erasureRevision = MessengerErasure.revision.value
    val phonePolicy = if (request.toPhone) checkNotNull(safetyPolicy(owner)) else null
    // The checked-copy route uses the same two-code merge and the user's exact verified document.
    val combining = batch != null || request.action == HistoryAction.Combine ||
        (request.action == HistoryAction.Import && localCode != null)
    val includeRestored = request.action == HistoryAction.ExportWithRestored
    val exporting = request.action == HistoryAction.Export || includeRestored
    val export = if (exporting || combining)
        HistoryExportGuard(checkNotNull(safetyPolicy(owner)), erasureRevision) else null
    fun active() {
        context.ensureActive()
        background?.checkActive?.invoke()
        val current = state.value
        check(current.userId == owner && current.recovery == MessengerRecovery.Ready && historyStoreId(owner) == store)
        check(MessengerErasure.revision.value == erasureRevision)
        if (choice != null || batch != null) check(request.valid())
        if (phonePolicy != null) check(request.valid() && safetyPolicy(owner) === phonePolicy)
        export?.checkActive(safetyPolicy(owner), blockSync.value.current, current.connection)
    }
    suspend fun checkSession() {
        active()
        check(saved == historyFile(owner))
        request.daily?.requireAccess(request, resolver)
        active()
    }
    check(request.valid() && request.action != HistoryAction.Schedule)
    check(background == null || (exporting && (background.archive != null) == includeRestored))
    active()
    if (request.action == HistoryAction.Reopen || request.action == HistoryAction.SaveAttachment) {
        val index = readHistoryIndex(saved, owner, code, ::active)
        checkSession()
        if (request.action == HistoryAction.Reopen) return@withContext HistoryOutcome(index.counts, index)
        val row = index.rows.single { it.id == request.event && it.room == request.room }
        check(canOpenHistoryMedia(owner, row, store))
        val data = readHistoryAttachment(saved, owner, code, row)
        try {
            checkSession()
            check(canOpenHistoryMedia(owner, row, store))
            checkNotNull(resolver.openOutputStream(checkNotNull(request.uri), "wt")).use {
                active()
                check(canOpenHistoryMedia(owner, row, store))
                it.write(data)
            }
            return@withContext HistoryOutcome(index.counts)
        } finally { data.fill(0) }
    }

    var restoredAdded = 0
    var restoredExcluded = 0
    // Phone transfers, like picker checks, leave no resumable work after process death.
    val stage = File.createTempFile(if (request.toPhone || batch != null) "history-check-" else "history-",
        ".partial", checkNotNull(saved.parentFile))
    try {
        fun readSource(selected: HistoryChoice?) {
            active()
            val source = selected?.source ?: checkNotNull(request.uri)
            request.daily?.requireAccess(request, resolver)
            val digest = checkNotNull(resolver.openInputStream(source)).use { input ->
                stage.outputStream().use { copyHistory(input, it, ::active) }
            }
            // A provider can return another valid backup under the same URI and code.
            if (selected != null) check(checkNotNull(selected.check).matches(digest))
            active()
        }
        if (exporting) {
            val restored = if (includeRestored) {
                progress("Verifying the archive on this phone…")
                background?.archive?.let { source ->
                    check(saved.inputStream().use { source.matches(copyHistory(it, null, ::active)) })
                }
                RestoredHistoryExport(saved, owner, checkNotNull(localCode), code, ::active)
            } else null
            stage.outputStream().use { output ->
                HistoryWriter(output, owner, code).use { writer ->
                    writeHistory(owner, writer, restored = restored, progress = progress)
                }
            }
            restoredAdded = restored?.included ?: 0
            restoredExcluded = restored?.excluded ?: 0
        } else if (batch == null) readSource(choice)
        progress("Checking the encrypted file…")
        if (combining) return@withContext combineCheckedHistories(
            owner, store, saved, stage, code, localCode, batch, progress, ::readSource, ::active, ::checkSession,
        )
        val index = readHistoryIndex(stage, owner, code, ::active)
        checkSession()
        if (exporting) {
            // Resolve omissions before the final privacy checks, so the decision cannot bypass a change.
            index.counts.checkMediaConsent(background != null, confirmMissingMedia)
            checkSession()
            // Re-read both account block lists before handing any bytes to a document provider.
            confirmHistoryBlocks(owner, checkNotNull(export))
            active()
            var verifiedRooms = state.value.rooms
            fun verifyRows() {
                val latest = if (includeRestored) restoredAccess(owner, store) else null
                check(index.rows.all { row ->
                    active()
                    historyAllowed(owner, row) && (latest == null || latest[row.room]?.allows(row) == true)
                })
            }
            verifyRows()
            fun publishing() {
                active()
                val current = state.value.rooms
                if (includeRestored && current !== verifiedRooms) {
                    verifiedRooms = current
                    verifyRows()
                    active()
                }
            }
            active()
            if (request.toPhone) {
                // A manual transfer keeps the verified ciphertext private until
                // Android receives an explicit read-only share request.
                return@withContext HistoryOutcome(index.counts, restoredAdded = restoredAdded,
                    restoredExcluded = restoredExcluded,
                    phoneFile = HistoryPhoneFile.verified(this@transferCheckedHistory, stage, index, ::publishing))
            }
            val uri = background?.create?.invoke() ?: checkNotNull(request.uri)
            active()
            // A provider may hand back an old document even after a new-file request.
            // Protect it on every path, including retries and incomplete manual exports.
            checkNotNull(resolver.openInputStream(uri)).use { check(it.read() == -1) }
            active()
            val (sent, received) = publishHistory(stage,
                openOutput = { checkNotNull(resolver.openOutputStream(uri, "wt")) },
                openInput = { checkNotNull(resolver.openInputStream(uri)) }, active = ::publishing)
            checkSession()
            HistoryOutcome(index.counts, written = sent, readBack = received,
                restoredAdded = restoredAdded, restoredExcluded = restoredExcluded)
        } else if (request.toPhone) {
            // Re-share only the exact checked copy. Never restore or overwrite local history.
            check(request.action == HistoryAction.Import && choice != null)
            HistoryOutcome(index.counts, phoneFile = HistoryPhoneFile.verified(this@transferCheckedHistory, stage, index, ::active))
        } else {
            replaceCheckedHistory(saved, stage, request, choice, store, ::checkSession)
            HistoryOutcome(index.counts, index)
        }
    } finally { stage.delete() }
}

// Keep import finalisation in its own coroutine, as for a merge. Hold the
// archive lock throughout revocation, revalidation and atomic replacement.
private suspend fun MatrixRepository.replaceCheckedHistory(
    saved: File, stage: File, request: HistorySelection, choice: HistoryChoice?, store: String,
    checkSession: suspend () -> Unit,
) {
    historyArchiveChanges.withLock {
        checkSession()
        check(request.action == HistoryAction.Import && choice != null && request.valid())
        forgetHistoryResume(request.owner, store)
        checkSession()
        check(request.valid())
        Files.move(stage.toPath(), saved.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}

// Keep the merge and its lock in one coroutine. The caller owns the input staging file.
// Revalidate the same request, session and consent before the atomic replacement.
private suspend fun MatrixRepository.combineCheckedHistories(
    owner: String, store: String, saved: File, stage: File, code: String, localCode: String?,
    batch: List<HistoryChoice>?, progress: (String) -> Unit, readSource: (HistoryChoice?) -> Unit,
    active: () -> Unit, checkSession: suspend () -> Unit,
): HistoryOutcome = historyArchiveChanges.withLock {
    checkSession()
    val combined = File.createTempFile("history-check-", ".partial", checkNotNull(saved.parentFile))
    try {
        progress("Combining and verifying encrypted histories…")
        val existing = if (batch == null || localCode != null) saved else null
        check(saved.exists() == (existing != null))
        val permissions = restoredAccess(owner, store)
        val scope = checkNotNull(RestoredChatScope.verifiedChats(state.value, store, safetyPolicy(owner),
            blockSync.value.current))
        val verified = stageHistorySet(existing, combined, owner, localCode ?: code, code, batch?.size ?: 1,
            checkedFile = { position ->
                if (batch != null) {
                    progress("Recovering verified backup ${position + 1} of ${batch.size}…")
                    readSource(batch[position])
                }
                stage
            },
            allowed = { row -> scope.includes(row.room) && permissions[row.room]?.allows(row) == true &&
                historyCopyAllowed(owner, row, store) },
            active = active)
        // Recheck membership after reading every file. Never change the account or the source documents.
        checkSession()
        val latest = restoredAccess(owner, store)
        check(verified.rows.all { row ->
            active()
            latest[row.room]?.allows(row) == true && historyCopyAllowed(owner, row, store)
        })
        checkSession()
        check(saved.exists() == (existing != null) && consentCurrent(scope))
        forgetHistoryResume(owner, store)
        checkSession()
        check(consentCurrent(scope))
        Files.move(combined.toPath(), saved.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        HistoryOutcome(verified.counts, verified)
    } finally { combined.delete() }
}

internal suspend fun MatrixRepository.historyPreview(
    owner: String, code: String, line: HistoryLine,
): ByteArray = withContext(Dispatchers.IO) {
    val local = historyFile(owner)
    check(canOpenHistoryMedia(owner, line, local.parentFile?.name))
    val data = readHistoryAttachment(local, owner, code, line)
    try {
        check(local == historyFile(owner) && canOpenHistoryMedia(owner, line, local.parentFile?.name))
        data
    } catch (e: Exception) {
        data.fill(0)
        throw e
    }
}
