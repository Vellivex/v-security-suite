// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// One attempt per successful foreground App Lock unlock. Closing a prompt,
// changing sessions or going to the background invalidates any pending result.
@Composable
internal fun RestoreRememberedHistory(repository: MatrixRepository, access: ChatArchiveAccess,
    owner: String, store: String) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(access, owner, store) {
        val window = access.window
        val job = currentCoroutineContext().job
        val enrolment = access.historyUnlock
        fun active() = access.window === window && access.requestedChat == null &&
            access.opening == null && access.unlocked == null &&
            lifecycle.currentState == Lifecycle.State.RESUMED && repository.historyStoreId(owner) == store
        try {
            val saved = repository.hasHistoryResume(owner, store)
            if (access.window !== window) return@LaunchedEffect
            access.saved = saved
            if (!saved || enrolment == null || !active()) return@LaunchedEffect
            access.resuming = job
            val revision = MessengerErasure.revision.value
            val plan = repository.historyResume(owner, store, enrolment) ?: return@LaunchedEffect
            // Sync may become ready before the SDK has populated all verified rooms.
            val consent = withTimeoutOrNull(30_000L) {
                withContext(Dispatchers.Default) {
                    repository.state.combine(repository.blockSync) { state, blocks ->
                        plan.scope(state, repository.historyStoreId(owner), repository.safetyPolicy(owner),
                            blocks.current, enrolment)
                    }.filterNotNull().first()
                }
            } ?: return@LaunchedEffect
            if (!active() || !repository.consentCurrent(consent)) return@LaunchedEffect
            val history = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                historyArchiveChanges.withLock {
                    fun checkActive() {
                        context.ensureActive()
                        check(MessengerErasure.revision.value == revision && repository.historyStoreId(owner) == store)
                    }
                    checkActive()
                    check(repository.historyResume(owner, store, enrolment)?.sameGrant(plan) == true)
                    val file = repository.historyFile(owner)
                    val index = plan.read(file, consent, ::checkActive)
                    checkActive()
                    index
                }
            }
            if (!active() || !repository.consentCurrent(consent)) return@LaunchedEffect
            val opened = UnlockedHistory.prepare(repository, consent, history, plan.code) ?: return@LaunchedEffect
            ensureActive()
            if (active() && MessengerErasure.revision.value == revision && repository.consentCurrent(consent)) {
                access.unlocked = opened
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A missing key, changed file or failed check leaves manual code entry available.
        } finally {
            if (access.resuming === job) access.resuming = null
        }
    }
}

private suspend fun saveHistoryResume(repository: MatrixRepository, unlocked: UnlockedHistory,
    enrolment: String, stillAllowed: () -> Boolean) = withContext(Dispatchers.IO) {
    val consent = unlocked.consent
    val owner = consent.owner
    val store = consent.store
    val context = currentCoroutineContext()
    val revision = MessengerErasure.revision.value
    historyArchiveChanges.withLock {
        val policy = checkNotNull(repository.safetyPolicy(owner))
        fun active() {
            context.ensureActive()
            check(repository.historyStoreId(owner) == store && MessengerErasure.revision.value == revision &&
                repository.safetyPolicy(owner) === policy && repository.blockSync.value.current)
        }
        active()
        val file = repository.historyFile(owner)
        val grant = HistoryResumePlan.create(file, unlocked.index, unlocked.code, consent, repository.state.value,
            policy, repository.blockSync.value.current, enrolment, ::active) { line ->
            unlocked.copies.available(line) && repository.historyCopyAllowed(owner, line, store)
        }
        active()
        check(repository.consentCurrent(consent) && repository.state.value.selectedRoomId == null)
        repository.historyResume(owner, store, enrolment, grant) {
            // Recheck after the repository gate and App Lock check, even if either was slow.
            val allowed = withContext(Dispatchers.Main.immediate) { stillAllowed() }
            active()
            allowed && repository.consentCurrent(consent) && repository.state.value.selectedRoomId == null
        }
        Unit
    }
}

@Composable
internal fun HistoryResumeAction(repository: MatrixRepository, access: ChatArchiveAccess,
    owner: String, allowSave: Boolean) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val store = repository.historyStoreId(owner) ?: return
    val unlocked = access.unlocked
    val enrolment = access.historyUnlock
    val forgetting = access.saved
    if (!forgetting && (!allowSave || unlocked == null || unlocked.consent.onlyRoom != null ||
        enrolment == null)) return
    var show by remember(access, forgetting, unlocked) { mutableStateOf(false) }
    var busy by remember(access) { mutableStateOf(false) }
    var failed by remember(access) { mutableStateOf(false) }
    TextButton(onClick = { failed = false; show = true }, enabled = !busy) {
        Text(if (forgetting) "Forget code" else "Remember", color = VxBlue)
    }
    if (!show) return
    AlertDialog(onDismissRequest = { if (!busy) show = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (forgetting) "Forget this backup code?" else "Reopen history after App Lock?") },
        text = {
            Text(when {
                busy -> "Checking your local history…"
                failed && forgetting -> "Couldn’t forget the code. Try again before leaving this phone."
                failed -> "Couldn’t save this choice. Check that your chats are verified, synced and contain additional restored messages."
                forgetting -> "This removes the code for reopening chats and hides these copies. Your backup files and any separate daily backup schedule stay unchanged."
                else -> "Save this backup code in encrypted storage on this phone. Anyone who unlocks Messenger can see eligible copies in these verified chats and search. A changed PIN, new sign-in or replacement backup requires a new choice. Keep your original code separately."
            })
        },
        dismissButton = { TextButton(onClick = { show = false }, enabled = !busy) { Text("Cancel") } },
        confirmButton = {
            Button(enabled = !busy, onClick = {
                if (busy || lifecycle.currentState != Lifecycle.State.RESUMED || access.saved != forgetting) return@Button
                val window = access.window
                busy = true
                failed = false
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    val job = currentCoroutineContext().job
                    try {
                        access.startResumeAction(job, forgetting)
                        if (forgetting) {
                            // Confirmed deletion must finish even if the screen is disposed.
                            withContext(NonCancellable) {
                                historyArchiveChanges.withLock { repository.forgetHistoryResume(owner, store) }
                            }
                            access.saved = false
                        } else {
                            fun stillAllowed() = job.isActive && access.saving === job && !access.saved &&
                                access.window === window && access.unlocked === unlocked &&
                                lifecycle.currentState == Lifecycle.State.RESUMED
                            check(stillAllowed())
                            saveHistoryResume(repository, checkNotNull(unlocked), checkNotNull(enrolment), ::stillAllowed)
                            ensureActive()
                            access.saved = true
                        }
                        if (window === access.window) {
                            show = false
                            if (forgetting) access.lock()
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed = true }
                    finally {
                        access.finishResumeAction(job)
                        busy = false
                    }
                }
            }) { Text(if (forgetting) "Forget code" else "Remember on this phone") }
        })
}
