package com.vellivex.messenger

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class HistoryAction { Export, Import, Reopen, SaveAttachment, Schedule }

internal class HistorySelection(
    val owner: String, val action: HistoryAction, val uri: Uri? = null,
    val room: String? = null, val event: String? = null, val at: Long = SystemClock.elapsedRealtime(),
) {
    fun valid() = SystemClock.elapsedRealtime() - at in 0L..900_000L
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
        if (reply.resultCode == Activity.RESULT_OK && request.valid() && uri?.scheme == ContentResolver.SCHEME_CONTENT &&
            uri.authority?.isNotEmpty() == true) {
            state.result = HistorySelection(request.owner, request.action, uri, request.room, request.event)
        }
    }

    fun launch(owner: String, action: HistoryAction, line: HistoryLine? = null) {
        val intent = when (action) {
            HistoryAction.Schedule -> Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            HistoryAction.Export -> Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, "Vellivex-" + System.currentTimeMillis() + ".vxh")
            HistoryAction.Import -> Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
            HistoryAction.SaveAttachment -> {
                val metadata = requireNotNull(line?.attachment)
                Intent(Intent.ACTION_CREATE_DOCUMENT).setType(safeMediaMime(metadata.mimeType))
                    .putExtra(Intent.EXTRA_TITLE, safeMediaName(metadata.name))
            }
            HistoryAction.Reopen -> error("No picker for a local history")
        }
        val state = documents
        check(state.pending == null)
        state.pending = HistorySelection(owner, action, room = line?.room, event = line?.id)
        state.result = null
        if (action != HistoryAction.Schedule) intent.addCategory(Intent.CATEGORY_OPENABLE)
        try { launcher.launch(intent) }
        catch (error: RuntimeException) { state.pending = null; throw error }
    }
}

internal class HistoryOutcome(
    val summary: HistoryCount, val history: HistoryIndex? = null, val written: ByteArray? = null, val readBack: ByteArray? = null,
)

internal class HistoryOutput(val checkActive: () -> Unit, val create: () -> Uri)

internal suspend fun MatrixRepository.transferHistory(
    resolver: ContentResolver, request: HistorySelection, code: String, background: HistoryOutput? = null,
    progress: (String) -> Unit,
): HistoryOutcome = withContext(Dispatchers.IO) {
    val owner = request.owner
    val saved = historyFile(owner)
    val context = currentCoroutineContext()
    // Pin this consent and safety snapshot until the provider's final readback completes.
    val erasureRevision = MessengerErasure.revision.value
    val export = if (request.action == HistoryAction.Export)
        HistoryExportGuard(checkNotNull(safetyPolicy(owner)), erasureRevision) else null
    fun active() {
        context.ensureActive()
        background?.checkActive?.invoke()
        val current = state.value
        check(current.userId == owner && current.recovery == MessengerRecovery.Ready)
        check(MessengerErasure.revision.value == erasureRevision)
        export?.checkActive(safetyPolicy(owner), blockSync.value.current, current.connection)
    }
    suspend fun checkSession() {
        active()
        check(saved == historyFile(owner))
    }
    check(request.valid() && request.action != HistoryAction.Schedule)
    check(background == null || request.action == HistoryAction.Export)
    active()
    if (request.action == HistoryAction.Reopen || request.action == HistoryAction.SaveAttachment) {
        val index = readHistoryIndex(saved, owner, code, ::active)
        checkSession()
        if (request.action == HistoryAction.Reopen) return@withContext HistoryOutcome(index.counts, index)
        val row = index.rows.single { it.id == request.event && it.room == request.room }
        check(historyAllowed(owner, row))
        val data = readHistoryAttachment(saved, owner, code, row)
        try {
            checkSession()
            check(historyAllowed(owner, row))
            checkNotNull(resolver.openOutputStream(checkNotNull(request.uri), "wt")).use {
                active()
                it.write(data)
            }
            return@withContext HistoryOutcome(index.counts)
        } finally { data.fill(0) }
    }

    val stage = File.createTempFile("history-", ".partial", checkNotNull(saved.parentFile))
    try {
        if (request.action == HistoryAction.Export) {
            stage.outputStream().use { output ->
                HistoryWriter(output, owner, code).use { writer ->
                    writeHistory(owner, writer, automatic = background != null, progress = progress)
                }
            }
        } else {
            checkNotNull(resolver.openInputStream(checkNotNull(request.uri))).use { input ->
                stage.outputStream().use { copyHistory(input, it, ::active) }
            }
        }
        progress("Checking the encrypted file…")
        val index = readHistoryIndex(stage, owner, code, ::active)
        checkSession()
        if (request.action == HistoryAction.Export) {
            // Re-read both account block lists before handing any bytes to a document provider.
            confirmHistoryBlocks(owner, checkNotNull(export))
            active()
            check(index.rows.all { historyAllowed(owner, it) })
            // Automatic runs never rotate a known good backup after an attachment failed to download.
            if (background != null) check(index.counts.unavailable == 0)
            active()
            val uri = background?.create?.invoke() ?: checkNotNull(request.uri)
            active()
            val (sent, received) = publishHistory(stage,
                openOutput = { checkNotNull(resolver.openOutputStream(uri, "wt")) },
                openInput = { checkNotNull(resolver.openInputStream(uri)) }, active = ::active)
            checkSession()
            HistoryOutcome(index.counts, written = sent, readBack = received)
        } else {
            // Same directory and filesystem. Keep the previous local copy if authentication fails.
            Files.move(stage.toPath(), saved.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            checkSession()
            HistoryOutcome(index.counts, index)
        }
    } finally { stage.delete() }
}

internal suspend fun MatrixRepository.historyPreview(
    owner: String, code: String, line: HistoryLine,
): ByteArray = withContext(Dispatchers.IO) {
    val local = historyFile(owner)
    check(historyAllowed(owner, line))
    val data = readHistoryAttachment(local, owner, code, line)
    try {
        check(local == historyFile(owner) && historyAllowed(owner, line))
        data
    } catch (e: Exception) {
        data.fill(0)
        throw e
    }
}
