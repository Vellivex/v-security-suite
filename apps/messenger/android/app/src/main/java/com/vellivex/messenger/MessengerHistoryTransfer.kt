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
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class HistoryAction { Export, Import, Reopen, SaveAttachment }

internal class HistorySelection(
    val owner: String, val action: HistoryAction, val uri: Uri? = null,
    val room: String? = null, val event: String? = null, val at: Long = SystemClock.elapsedRealtime(),
) {
    fun valid() = SystemClock.elapsedRealtime() - at in 0L..900_000L
}

// Store only routing information across Android document picker and App Lock. Keys and message
// bodies live only inside the unlocked composition. No URI grant is persisted.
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
        try { launcher.launch(intent.addCategory(Intent.CATEGORY_OPENABLE)) }
        catch (error: RuntimeException) { state.pending = null; throw error }
    }
}

internal class HistoryOutcome(val summary: HistoryCount, val history: HistoryIndex? = null)

private fun copyHistory(input: InputStream, output: OutputStream?, active: () -> Unit): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        active()
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        require(n > 0 && total <= HISTORY_FILE_BYTES)
        digest.update(buffer, 0, n)
        output?.write(buffer, 0, n)
    }
    check(total > 0)
    return digest.digest()
}

internal suspend fun MatrixRepository.transferHistory(
    resolver: ContentResolver, request: HistorySelection, code: String, progress: (String) -> Unit,
): HistoryOutcome = withContext(Dispatchers.IO) {
    val owner = request.owner
    val saved = historyFile(owner)
    val context = currentCoroutineContext()
    fun active() {
        context.ensureActive()
        val current = state.value
        check(current.userId == owner && current.recovery == MessengerRecovery.Ready)
    }
    suspend fun checkSession() {
        active()
        check(saved == historyFile(owner))
    }
    check(request.valid())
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

    val uri = checkNotNull(request.uri)
    val stage = File.createTempFile("history-", ".partial", checkNotNull(saved.parentFile))
    try {
        if (request.action == HistoryAction.Export) {
            stage.outputStream().use { output ->
                HistoryWriter(output, owner, code).use { writer -> writeHistory(owner, writer, progress) }
            }
        } else {
            checkNotNull(resolver.openInputStream(uri)).use { input ->
                stage.outputStream().use { copyHistory(input, it, ::active) }
            }
        }
        progress("Checking the encrypted file…")
        val index = readHistoryIndex(stage, owner, code, ::active)
        checkSession()
        if (request.action == HistoryAction.Export) {
            // Never send an unfinished backup to a provider. Read it back before reporting success.
            check(index.rows.all { historyAllowed(owner, it) })
            val sent = stage.inputStream().use { input ->
                checkNotNull(resolver.openOutputStream(uri, "wt")).use { copyHistory(input, it, ::active) }
            }
            val received = checkNotNull(resolver.openInputStream(uri)).use { copyHistory(it, null, ::active) }
            check(MessageDigest.isEqual(sent, received))
            checkSession()
            HistoryOutcome(index.counts)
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
