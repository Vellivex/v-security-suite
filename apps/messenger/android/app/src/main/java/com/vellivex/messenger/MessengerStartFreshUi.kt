package com.vellivex.messenger

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

@Composable
internal fun MessengerStartFresh(owner: String, access: MessengerHardenedAccess, close: () -> Unit) {
    val app = LocalContext.current.applicationContext as MessengerApplication
    val emergency = app.emergency
    val journal = emergency.ticket
    val lock = emergency.lock
    val scope = rememberCoroutineScope()
    val generation = remember(owner) { AtomicInteger() }
    var choice by remember(owner) { mutableStateOf<FreshProfileChoice?>(null) }
    var challenge by remember(owner) { mutableStateOf("") }
    var email by remember(owner) { mutableStateOf("") }
    var pin by remember(owner) { mutableStateOf("") }
    var code by remember(owner) { mutableStateOf("") }
    var reviewed by remember(owner) { mutableStateOf(false) }
    var consent by remember(owner) { mutableStateOf(false) }
    var busy by remember(owner) { mutableStateOf(false) }
    var error by remember(owner) { mutableStateOf<String?>(null) }
    var revision by remember(owner) { mutableIntStateOf(0) }
    val retry = retrySeconds(lock, revision)
    val selected = choice

    fun clearConfirmation() {
        pin = ""
        code = ""
        email = ""
        reviewed = false
        consent = false
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        generation.incrementAndGet()
        clearConfirmation()
    }

    fun perform(work: suspend (checkReady: () -> Unit) -> Unit) {
        if (busy) return
        val request = generation.get()
        busy = true
        error = null
        scope.launch {
            try {
                val job = coroutineContext
                work {
                    requireFreshClosure(selected, owner, app.repository.state.value,
                        app.calls.current != null || app.calls.groupCallActive, access.validUntil(owner) != null,
                        lock.enabled && !lock.emergencyPending, emergency.phase())
                    job.ensureActive()
                    if (generation.get() != request) throw MessengerFailure("Reopen Start fresh to continue.")
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: MessengerFailure) { error = failure.message }
            catch (_: Exception) { error = "Couldn’t confirm the request. Check your connection and try again." }
            finally { clearConfirmation(); busy = false; revision++ }
        }
    }

    LaunchedEffect(selected) {
        if (selected == FreshProfileChoice.NewEmail) perform { checkReady ->
            challenge = withContext(Dispatchers.IO) {
                checkReady()
                val draft = journal.voluntarySetup(owner)
                if (draft != null && draft.action != "close")
                    throw MessengerFailure("Review the existing upload deletion request under Delete Messenger account.")
                draft?.challenge.orEmpty()
            }
        }
    }

    AlertDialog(onDismissRequest = { if (!busy) close() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Start fresh") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(owner)
            if (selected == null) {
                OutlinedButton(onClick = { choice = FreshProfileChoice.KeepEmail }) { Text("Keep email and Hardened") }
                Text("Unavailable on this service. See why before deciding.")
                OutlinedButton(onClick = { choice = FreshProfileChoice.NewEmail }) { Text("Use a new email and identity") }
                Text("This closes the old account permanently and ends Hardened access. Have a different, unused email ready.")
            } else if (selected == FreshProfileChoice.KeepEmail) {
                Text("Keeping your email would let the service link both identities. This service cannot yet replace your profile and keys while preserving your subscription or free access.")
                Text("Your account stays unchanged. Closing it would prevent reuse of this email.")
            } else {
                Text("Closing this account signs out every device, clears Messenger on this phone and ends this account’s subscription or free Hardened access. You cannot undo this or reuse this email.")
                Text("Save anything you need first. Other devices, recipients, server uploads and backups may keep copies.")
                Text("When closure is confirmed, verify a new, unused email and set up fresh keys. A new account is subject to availability. Using an existing account’s email signs you into that account.")
                if (challenge.isEmpty()) {
                    OutlinedTextField(email, { email = it.take(254) }, enabled = !busy,
                        label = { Text("Current account email") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), singleLine = true)
                } else {
                    Text("Enter the deletion code sent to your current address. You can return here after checking your email.")
                    if (!secureSecretField("Deletion code", code, { code = it }, !busy, 8, numeric = true)) {
                        OutlinedTextField(code, { if (it.length <= 8 && it.all { c -> c in '0'..'9' }) code = it },
                            label = { Text("Deletion code") }, enabled = !busy, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false),
                            visualTransformation = PasswordVisualTransformation())
                    }
                    PinField("Regular App Lock PIN", pin, { pin = it }, !busy && retry == 0L)
                    if (retry > 0L) PinMessage("Try your PIN again in $retry seconds.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(reviewed, onCheckedChange = { reviewed = it }, enabled = !busy)
                        Text("I saved what I need and have a different, unused email.")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(consent, onCheckedChange = { consent = it }, enabled = !busy)
                        Text("I agree to permanently close this account and lose Hardened access.")
                    }
                    TextButton(onClick = { challenge = ""; clearConfirmation(); error = null }, enabled = !busy) {
                        Text("Request another code")
                    }
                }
            }
            if (busy) Text("Checking your account…")
            error?.let { PinMessage(it) }
        } },
        confirmButton = {
            if (selected == FreshProfileChoice.NewEmail) {
                if (challenge.isEmpty()) TextButton(enabled = !busy && isValidMessengerEmail(email.trim()), onClick = {
                    val address = email.trim()
                    perform { checkReady ->
                        challenge = withContext(Dispatchers.IO) {
                            checkReady()
                            val saved = journal.voluntarySetup(owner)
                            if (saved != null && saved.action != "close")
                                throw MessengerFailure("Review the existing request under Delete Messenger account.")
                            if (saved?.submitted == true && journal.reconcileVoluntaryClosure()) {
                                emergency.resumePending()
                                ""
                            } else {
                                checkReady()
                                journal.requestVoluntaryClosure(owner, address)
                            }
                        }
                    }
                }) { Text("Email deletion code") }
                else TextButton(enabled = !busy && reviewed && consent && code.length == 8 && pin.length == 6 &&
                    retry == 0L, onClick = {
                    val currentChallenge = challenge
                    val suppliedPin = pin
                    val suppliedCode = code
                    val saved = reviewed
                    val agreed = consent
                    clearConfirmation()
                    perform { checkReady ->
                        withContext(Dispatchers.IO) {
                            confirmFreshClosure(selected, owner, currentChallenge, suppliedCode, suppliedPin, saved, agreed,
                                checkReady, { journal.voluntarySetup(owner) }, lock::verify,
                                journal::reconcileVoluntaryClosure, journal::confirmVoluntaryClosure)
                            emergency.resumePending()
                        }
                    }
                }) { Text("Permanently close and start fresh") }
            }
        }, dismissButton = { TextButton(enabled = !busy, onClick = {
            if (selected == null) close() else {
                clearConfirmation()
                error = null
                challenge = ""
                choice = null
            }
        }) { Text("Back") } })
}
