package com.vellivex.messenger

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.AtomicFile
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TREE_GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
private const val WORK_NAME = "messenger-encrypted-history-daily"

/** The schedule, including its code and folder grant, retires with this sign-in's Android Keystore key. */
internal class HistoryPlanStore(context: Context, val storeId: String, private val namespace: String = "default") {
    init {
        require(UUID.fromString(storeId).toString() == storeId && namespace.matches(Regex("[A-Za-z0-9_-]{1,48}")))
    }
    private val file = AtomicFile(File(context.noBackupFilesDir, "messenger/$namespace/$storeId/history-plan.gcm"))
    private val alias = "com.vellivex.messenger.session.$namespace"
    private val aad = "$alias/history-schedule/v1/$storeId".encodeToByteArray()
    private fun sessionKey() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        .getKey(alias, null) as SecretKey

    private fun exists() = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    fun load(): HistoryPlan? {
        if (!exists()) return null
        val blob = file.readFully()
        require(blob.size in 29..(HISTORY_PLAN_BYTES + 28))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, sessionKey(), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        cipher.updateAAD(aad)
        val clear = cipher.doFinal(blob, 12, blob.size - 12)
        return try { HistoryPlan.decode(clear) } finally { clear.fill(0) }
    }

    fun save(plan: HistoryPlan) {
        check(file.baseFile.parentFile?.isDirectory == true)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sessionKey())
        check(cipher.iv.size == 12)
        cipher.updateAAD(aad)
        val clear = plan.encode()
        val blob = try { cipher.iv + cipher.doFinal(clear) } finally { clear.fill(0) }
        val output = file.startWrite()
        try {
            output.write(blob)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        check(file.readFully().contentEquals(blob))
    }

    fun clear() {
        file.delete()
        check(!exists())
    }
}

internal class HistoryScheduleStatus(
    val enabled: Boolean = false, val verifiedAt: Long = 0L, val failed: Boolean = false,
    val needsCleanup: Boolean = false, val provider: String = "", val latestName: String? = null,
    val includesArchive: Boolean = false, val daily: DailyHistoryCopies? = null,
)

internal class HistoryRun(val storage: HistoryPlanStore, val plan: HistoryPlan, val generation: Long)

private fun historyFolder(tree: Uri): Uri {
    require(tree.scheme == ContentResolver.SCHEME_CONTENT && !tree.authority.isNullOrBlank())
    require(DocumentsContract.isTreeUri(tree) && tree.pathSegments.size == 2 &&
        tree.pathSegments.first() == "tree" && tree.fragment == null && tree.query == null)
    val root = DocumentsContract.getTreeDocumentId(tree)
    require(root.isNotBlank())
    return DocumentsContract.buildDocumentUriUsingTree(tree, root)
}

private fun ContentResolver.hasHistoryGrant(tree: Uri) =
    persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }

/**
 * Only the receipts from the active sign-in. Neither backup code is retained here. No directory
 * listing, persistent picker state or access to documents outside the original tree is needed.
 */
internal class DailyHistoryCopies private constructor(
    private val owner: String, private val store: String, private val tree: Uri,
    private val files: Map<Uri, HistoryReceipt>, val revision: Long,
) {
    val count get() = files.size

    fun selection(all: Boolean) = HistorySelection(owner, HistoryAction.Import, store = store,
        copies = files.keys.take(if (all) count else 1), daily = this)

    fun current(request: HistorySelection) =
        request.daily === this && request.owner == owner && request.store == store &&
            request.action == HistoryAction.Import && !request.toPhone && request.uri == null &&
            request.copies.size in 1..count && request.copies.all { it in files } &&
            AutomaticHistory.revision.value == revision

    fun requireAccess(request: HistorySelection, resolver: ContentResolver) {
        check(current(request) && resolver.hasHistoryGrant(tree))
    }

    fun label(uri: Uri) = files.getValue(uri).name
    fun matches(uri: Uri, checked: CheckedHistory) = files[uri]?.let { checked.matches(it.digest) } == true
    override fun toString() = "DailyHistoryCopies(redacted)"

    companion object {
        fun from(plan: HistoryPlan, store: String, revision: Long): DailyHistoryCopies? {
            if (plan.receipts.isEmpty()) return null
            val tree = Uri.parse(plan.folder)
            val root = historyFolder(tree)
            val files = plan.receipts.associate { receipt ->
                val uri = Uri.parse(receipt.document)
                require(uri != root && uri == DocumentsContract.buildDocumentUriUsingTree(
                    tree, DocumentsContract.getDocumentId(uri)))
                uri to HistoryReceipt(receipt.document, receipt.name, receipt.digest.copyOf())
            }
            return DailyHistoryCopies(plan.owner, store, tree, files, revision)
        }
    }
}

/** A matching worker ID and store must both be present before a cold start can connect to Matrix. */
internal object AutomaticHistory {
    private val writes = Any()
    private val runs = Mutex()
    private val updates = MutableStateFlow(0L)
    val revision = updates.asStateFlow()
    @Volatile private var generation = 0L

    fun status(context: Context, store: HistoryPlanStore, owner: String): HistoryScheduleStatus {
        val (saved, revision) = synchronized(writes) { (store.load() ?: return HistoryScheduleStatus()) to updates.value }
        check(saved.owner == owner)
        val tree = Uri.parse(saved.folder)
        // A process death between saving the encrypted plan and scheduling work must be visible.
        val scheduled = WorkManager.getInstance(context).getWorkInfoById(saved.job)
            .get(5, TimeUnit.SECONDS)?.state?.isFinished == false
        val granted = context.contentResolver.hasHistoryGrant(tree)
        return HistoryScheduleStatus(true, saved.verifiedAt, saved.failed || !scheduled || !granted,
            saved.needsCleanup, tree.authority.orEmpty(), saved.receipts.firstOrNull()?.name, saved.archive != null,
            if (granted) DailyHistoryCopies.from(saved, store.storeId, revision) else null)
    }

    fun requireWritable(context: Context, tree: Uri) {
        val root = historyFolder(tree)
        val doc = DocumentsContract.Document.COLUMN_FLAGS
        val flags = context.contentResolver.query(root, arrayOf(doc), null, null, null)?.use {
            if (it.moveToFirst()) it.getInt(0) else 0
        } ?: 0
        check(flags and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE != 0)
    }

    fun enable(context: Context, store: HistoryPlanStore, owner: String, tree: Uri, key: String, confirmation: String,
        archive: ScheduledArchive? = null) {
        require(confirmedHistoryCode(key, confirmation))
        val resolver = context.contentResolver
        val request = PeriodicWorkRequestBuilder<MessengerHistoryWorker>(24, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()
        val plan = HistoryPlan(request.id, owner, tree.toString(), key, archive = archive)
        synchronized(writes) {
            check(store.load() == null)
            // Never adopt or revoke a grant that an attachment picker already owns.
            check(resolver.persistedUriPermissions.none { it.uri == tree })
            generation++
            try {
                store.save(plan)
                resolver.takePersistableUriPermission(tree, TREE_GRANTS)
                check(resolver.hasHistoryGrant(tree))
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    WORK_NAME, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, request,
                ).result.get(15, TimeUnit.SECONDS)
                updates.value++
            } catch (error: Exception) {
                runCatching { store.clear() }
                runCatching { resolver.releasePersistableUriPermission(tree, TREE_GRANTS) }
                runCatching { WorkManager.getInstance(context).cancelWorkById(request.id) }
                throw error
            }
        }
    }

    /** The generation check interrupts a running copy even before WorkManager acknowledges cancellation. */
    fun stop(context: Context, store: HistoryPlanStore?, signingOut: Boolean = false) {
        synchronized(writes) {
            generation++
            val resolver = context.contentResolver
            val folder = runCatching { store?.load()?.folder }.getOrNull()
            runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME) }
            val revoked = runCatching {
                // Only this feature takes persistent write permission on a tree.
                resolver.persistedUriPermissions.filter {
                    it.isWritePermission && DocumentsContract.isTreeUri(it.uri) &&
                        (folder == null || signingOut || it.uri.toString() == folder)
                }.forEach { grant ->
                    resolver.releasePersistableUriPermission(grant.uri, if (grant.isReadPermission) TREE_GRANTS
                        else Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
            }.isSuccess
            if (!signingOut) {
                checkNotNull(store).clear()
                updates.value++
                check(revoked)
            } else updates.value++ // The calling sign-out or erasure routine retires the entire sign-in directory.
        }
    }

    fun match(context: Context, storeId: String, id: UUID, owner: String): HistoryRun? = synchronized(writes) {
        val storage = HistoryPlanStore(context, storeId)
        val plan = storage.load()?.takeIf { it.matches(id, owner) } ?: return@synchronized null
        HistoryRun(storage, plan, generation)
    }

    private fun commit(run: HistoryRun, next: HistoryPlan, active: () -> Unit) {
        synchronized(writes) {
            active()
            check(run.storage.load()?.matches(next.job, next.owner) == true)
            run.storage.save(next)
            updates.value++
        }
    }

    suspend fun execute(context: Context, id: UUID): Boolean = runs.withLock {
        if (VGuardMaximum.selected(context)) return@withLock true
        val repo = (context.applicationContext as MessengerApplication).repository
        val run = repo.startAutomaticHistory(id) ?: return@withLock true
        val plan = run.plan
        val tree = Uri.parse(plan.folder)
        val resolver = context.contentResolver
        val erasure = MessengerErasure(context)
        val revision = MessengerErasure.revision.value
        val operation = currentCoroutineContext()
        fun active() {
            operation.ensureActive()
            check(generation == run.generation && MessengerErasure.revision.value == revision)
            check(repo.state.value.userId == plan.owner && !VGuardMaximum.selected(context))
        }
        fun permitted() {
            active()
            check(erasure.permitsSessionAccess() && resolver.hasHistoryGrant(tree))
        }
        var recorded = false
        try {
            permitted()
            checkNotNull(withTimeoutOrNull(60_000L) {
                repo.state.combine(repo.blockSync) { state, blocks ->
                    state.userId == plan.owner && state.recovery == MessengerRecovery.Ready &&
                        state.connection == MessengerConnection.Synced && blocks.current &&
                        state.rooms.any { it.canArchiveHistory() }
                }.first { ready -> ready }
            })
            val filename = "Vellivex-auto-" + System.currentTimeMillis() + "-" + UUID.randomUUID() + ".vxh"
            var created: Uri? = null
            val destination = HistoryOutput(checkActive = ::active, archive = plan.archive, create = {
                permitted()
                val root = historyFolder(tree)
                val uri = checkNotNull(DocumentsContract.createDocument(resolver, root, "application/octet-stream", filename))
                check(uri != root && uri == DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(uri)))
                check(plan.receipts.none { it.document == uri.toString() })
                check(resolver.ownedDocument(uri, filename, empty = true))
                permitted()
                created = uri
                uri
            })
            val action = if (plan.archive == null) HistoryAction.Export else HistoryAction.ExportWithRestored
            val outcome = repo.transferHistory(resolver, HistorySelection(plan.owner, action, store = run.storage.storeId),
                plan.code, destination, localCode = plan.archive?.code) { }
            permitted()
            val uri = checkNotNull(created)
            val receipt = HistoryReceipt(uri.toString(), filename, checkNotNull(outcome.readBack))
            val (newPlan, expired) = plan.verified(receipt, checkNotNull(outcome.written), System.currentTimeMillis())
            commit(run, newPlan, ::active)
            recorded = true
            if (expired != null) {
                // Failure to prune is safe. The old copy stays in the user's folder and the new copy is durable.
                val pruned = try {
                    val old = Uri.parse(expired.document)
                    permitted()
                    check(old != historyFolder(tree) && old == DocumentsContract.buildDocumentUriUsingTree(
                        tree, DocumentsContract.getDocumentId(old)))
                    check(resolver.ownedDocument(old, expired.name, empty = false))
                    val actual = checkNotNull(resolver.openInputStream(old)).use { copyHistory(it, null, ::active) }
                    check(expired.canPrune(expired.name, actual))
                    permitted()
                    DocumentsContract.deleteDocument(resolver, old)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { false }
                if (!pruned) commit(run, newPlan.markCleanup(), ::active)
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!recorded) runCatching { commit(run, plan.markFailed(), ::active) }
            generation != run.generation || recorded
        }
    }

    private fun ContentResolver.ownedDocument(uri: Uri, name: String, empty: Boolean): Boolean {
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
        return query(uri, columns, null, null, null)?.use {
            it.moveToFirst() && it.getString(0) == name &&
                it.getString(1) != DocumentsContract.Document.MIME_TYPE_DIR &&
                (!empty || it.isNull(2) || it.getLong(2) == 0L)
        } == true
    }
}

/** WorkManager receives only its own random ID and network constraints. No code, account or folder URI. */
class MessengerHistoryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            if (AutomaticHistory.execute(applicationContext, id) || runAttemptCount >= 3) Result.success() else Result.retry()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { if (runAttemptCount >= 3) Result.success() else Result.retry() }
    }
}
