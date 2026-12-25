package com.vellivex.messenger

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MessengerVoluntaryClosureDialog(userId: String, close: () -> Unit) {
    if (maximumChosen()) {
        MaximumUnavailable("Regular account deletion", close)
        return
    }
    val application = LocalContext.current.applicationContext as MessengerApplication
    val journal = application.emergency.ticket
    val scope = rememberCoroutineScope()
    var email by remember(userId) { mutableStateOf("") }
    var code by remember(userId) { mutableStateOf("") }
    var challenge by remember(userId) { mutableStateOf("") }
    var consent by remember(userId) { mutableStateOf(false) }
    var submitted by remember(userId) { mutableStateOf(false) }
    var uploadPreview by remember(userId) { mutableStateOf(false) }
    var removeUploads by remember(userId) { mutableStateOf(false) }
    var busy by remember(userId) { mutableStateOf(true) }
    var error by remember(userId) { mutableStateOf<String?>(null) }

    LaunchedEffect(userId) {
        try {
            val draft = withContext(Dispatchers.IO) { journal.voluntarySetup(userId) }
            if (draft?.action == PROFILE_REPLACEMENT) {
                error = "A Start fresh request is saved. Only a separate deletion code can close this account."
                return@LaunchedEffect
            }
            challenge = draft?.challenge.orEmpty()
            submitted = draft?.submitted == true
            removeUploads = draft?.action == "close_with_uploads"
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error = "Could not load the saved deletion request." }
        finally { busy = false }
    }
    LaunchedEffect(userId, journal) {
        try { uploadPreview = withContext(Dispatchers.IO) { journal.uploadErasurePreview(userId) } }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { uploadPreview = false }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { code = ""; consent = false }
    fun perform(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try { work() }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: MessengerFailure) { error = failure.message }
            catch (_: Exception) { error = "Could not confirm the deletion request. Check your connection and try again." }
            finally { busy = false; code = ""; consent = false }
        }
    }

    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Delete Messenger account") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(userId)
            Text("Closing your account signs out its devices and clears Messenger data on this phone. Other phones may still hold local copies. Chat history, server uploads and backups can remain after closure.")
            if ((uploadPreview || removeUploads) && challenge.isEmpty()) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(removeUploads, onCheckedChange = { removeUploads = it }, enabled = !busy)
                    Text("Also remove files I uploaded from the test server")
                }
            }
            if (removeUploads) Text("Files you uploaded, including files you shared, will stop downloading from this server. Other people keep their own uploads and saved copies. Backups can retain earlier data.")
            if (challenge.isEmpty()) {
                OutlinedTextField(email, { email = it.take(254) }, enabled = !busy, label = { Text("Account email") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), singleLine = true)
            } else {
                Text("Enter the fresh deletion code from your email. You can return to this screen after reading it.")
                if (!secureSecretField("Deletion code", code, { code = it }, !busy, 8, numeric = true)) {
                    OutlinedTextField(code, { if (it.length <= 8 && it.all { digit -> digit in '0'..'9' }) code = it },
                        label = { Text("Deletion code") }, enabled = !busy, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        visualTransformation = PasswordVisualTransformation())
                }
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(consent, onCheckedChange = { consent = it }, enabled = !busy)
                    Text(if (removeUploads) "I agree to close my account and remove my uploads from the test server."
                        else "I agree to close my Messenger account permanently.")
                }
                if (submitted) TextButton(enabled = !busy, onClick = {
                    perform {
                        val accepted = withContext(Dispatchers.IO) { journal.reconcileVoluntaryClosure() }
                        if (accepted) application.emergency.resumePending()
                        else error = "The service has no confirmed request for this code. You can submit it or request a fresh code."
                    }
                }) { Text("Check submitted deletion") }
                TextButton(onClick = { challenge = ""; code = ""; consent = false }, enabled = !busy) { Text("Request a fresh code") }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = {
            if (challenge.isEmpty()) TextButton(enabled = !busy && isValidMessengerEmail(email.trim()), onClick = {
                val address = email.trim()
                perform {
                    val (id, sent) = withContext(Dispatchers.IO) {
                        journal.requestVoluntaryClosure(userId, address, removeUploads) to (journal.voluntarySetup(userId)?.submitted == true)
                    }
                    challenge = id
                    submitted = sent
                    email = ""
                }
            }) { Text("Email deletion code") }
            else TextButton(enabled = !busy && consent && code.length == 8, onClick = {
                val providedCode = code
                val currentChallenge = challenge
                submitted = true
                perform {
                    withContext(Dispatchers.IO) { journal.confirmVoluntaryClosure(userId, currentChallenge, providedCode) }
                    application.emergency.resumePending()
                }
            }) { Text("Permanently delete account") }
        }, dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("Back") } })
}
