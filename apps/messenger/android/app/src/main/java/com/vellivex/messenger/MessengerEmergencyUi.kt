package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Callbacks perform account-bound operations and publish a refreshed phase after each attempt. */
internal class MessengerEmergencySettingsActions(
    val phase: ErasurePhase,
    val challenge: String?,
    val disabling: Boolean,
    val canEnroll: Boolean,
    val requestCode: suspend (email: String, currentPin: String, disable: Boolean) -> String,
    val arm: suspend (challenge: String, code: String, currentPin: String, emergencyPin: String, confirmation: String) -> Unit,
    val disarm: suspend (challenge: String, code: String, currentPin: String) -> Unit,
    val refresh: suspend () -> Unit,
    val cancelSetup: suspend (currentPin: String) -> Unit,
)

private enum class EmergencyStep { Summary, RequestEnable, RequestDisable, ConfirmEnable, ConfirmDisable, CancelSetup }

@Composable
internal fun MessengerEmergencySettingsDialog(actions: MessengerEmergencySettingsActions, store: MessengerAppLockStore,
    close: () -> Unit, changed: () -> Unit) {
    val scope = rememberCoroutineScope()
    var step by remember(actions.canEnroll) { mutableStateOf(EmergencyStep.Summary) }
    var emailedChallenge by remember { mutableStateOf<String?>(null) }
    var email by remember { mutableStateOf("") }
    var regularPin by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var emergencyPin by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var consent by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val seconds = retrySeconds(store, revision)
    val disabling = step == EmergencyStep.RequestDisable || step == EmergencyStep.ConfirmDisable
    val requesting = step == EmergencyStep.RequestEnable || step == EmergencyStep.RequestDisable
    val confirming = step == EmergencyStep.ConfirmEnable || step == EmergencyStep.ConfirmDisable
    val challenge = emailedChallenge ?: actions.challenge?.takeIf { actions.disabling == disabling }
    fun clearSecrets() {
        regularPin = ""
        code = ""
        emergencyPin = ""
        confirmation = ""
        consent = false
    }
    fun move(next: EmergencyStep) {
        clearSecrets()
        error = null
        step = next
    }
    fun begin(disable: Boolean) {
        emailedChallenge = actions.challenge?.takeIf { actions.disabling == disable }
        move(if (disable) {
            if (emailedChallenge == null) EmergencyStep.RequestDisable else EmergencyStep.ConfirmDisable
        } else {
            if (emailedChallenge == null) EmergencyStep.RequestEnable else EmergencyStep.ConfirmEnable
        })
    }
    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: MessengerFailure) {
                error = ex.message ?: "The request could not be completed."
            } catch (_: Exception) {
                error = "Messenger could not confirm the request. Check your connection and try again."
            } finally {
                busy = false
                revision++
                clearSecrets()
            }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { clearSecrets(); email = "" }
    val newPinMatches = emergencyPin.length == 6 && emergencyPin == confirmation && emergencyPin != regularPin
    val showForm = step != EmergencyStep.Summary
    AlertDialog(onDismissRequest = { if (!busy) close() },
        title = { Text(when (step) {
            EmergencyStep.Summary -> "Emergency deletion"
            EmergencyStep.CancelSetup -> "Cancel emergency setup?"
            EmergencyStep.RequestDisable, EmergencyStep.ConfirmDisable -> "Turn off emergency deletion"
            EmergencyStep.RequestEnable, EmergencyStep.ConfirmEnable -> "Set up emergency deletion"
        }) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!showForm) {
                    Text(if (!actions.canEnroll && actions.phase in setOf(ErasurePhase.Armed, ErasurePhase.Preparing))
                        "The emergency PIN is inactive. Check your Hardened access or remove the existing setup."
                    else when (actions.phase) {
                        ErasurePhase.Off -> "Emergency deletion is off."
                        ErasurePhase.Preparing -> "Emergency deletion setup is incomplete."
                        ErasurePhase.Armed -> "Emergency deletion is on."
                        else -> "Messenger needs to check the deletion status."
                    }, style = MaterialTheme.typography.titleMedium)
                    EmergencyConsequences()
                    when (actions.phase) {
                        ErasurePhase.Armed -> OutlinedButton(onClick = { begin(true) }, enabled = !busy) { Text("Turn off emergency deletion") }
                        ErasurePhase.Off -> if (actions.canEnroll) OutlinedButton(onClick = { begin(false) }, enabled = !busy) { Text("Set up emergency PIN") }
                        ErasurePhase.Preparing -> {
                            if (actions.canEnroll) OutlinedButton(onClick = { begin(false) }, enabled = !busy) { Text("Continue setup") }
                            TextButton(onClick = { move(EmergencyStep.CancelSetup) }, enabled = !busy) { Text("Cancel setup") }
                            TextButton(onClick = { begin(true) }, enabled = !busy) { Text("Turn off with email verification") }
                        }
                        else -> Unit
                    }
                    if (actions.phase == ErasurePhase.Preparing || actions.phase == ErasurePhase.Unavailable) {
                        TextButton(onClick = { perform { actions.refresh() } }, enabled = !busy) { Text("Check setup status") }
                    }
                } else {
                    if (requesting) {
                        Text("Enter your account’s email address and ordinary Messenger PIN to request a fresh code.")
                        OutlinedTextField(email, { email = it.take(254) }, label = { Text("Account email") }, enabled = !busy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("emergency_email"))
                    }
                    if (confirming) {
                        Text("Enter the eight-digit code from your email. If you leave Messenger to read it, reopen App Lock → Emergency deletion to continue.")
                        if (!secureSecretField("Email code", code, { code = it }, !busy, 8, numeric = true,
                                modifier = Modifier.testTag("emergency_email_code"))) {
                            OutlinedTextField(code, { if (it.length <= 8 && it.all { c -> c in '0'..'9' }) code = it },
                                label = { Text("Email code") }, singleLine = true, enabled = !busy,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().testTag("emergency_email_code"))
                        }
                    }
                    if (step == EmergencyStep.CancelSetup) Text("Enter your ordinary Messenger PIN. If the server has already registered deletion, turn it off using email verification.")
                    PinField("Ordinary Messenger PIN", regularPin, { regularPin = it }, !busy && seconds == 0L, Modifier.testTag("emergency_ordinary_pin"))
                    if (step == EmergencyStep.ConfirmEnable) {
                        PinField("New emergency PIN", emergencyPin, { emergencyPin = it }, !busy, Modifier.testTag("emergency_new_pin"))
                        PinField("Confirm emergency PIN", confirmation, { confirmation = it }, !busy, Modifier.testTag("emergency_confirm_pin"))
                        if (emergencyPin.length == 6 && emergencyPin == regularPin) PinMessage("Choose a different PIN from your ordinary Messenger PIN.")
                        if (confirmation.length == 6 && confirmation != emergencyPin) PinMessage("The emergency PINs do not match.")
                        EmergencyConsequences()
                        Row(Modifier.fillMaxWidth().testTag("emergency_consent").toggleable(value = consent, role = Role.Checkbox,
                            enabled = !busy, onValueChange = { consent = it }).padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Checkbox(checked = consent, onCheckedChange = null)
                            Text("I understand that using this emergency PIN starts permanent deletion immediately.")
                        }
                    }
                    if (step == EmergencyStep.ConfirmDisable) Text("Your ordinary Messenger PIN will continue to unlock the app.")
                    if (confirming) TextButton(onClick = { move(if (disabling) EmergencyStep.RequestDisable else EmergencyStep.RequestEnable) },
                        enabled = !busy) { Text("Request a new code") }
                }
                if (showForm && seconds > 0L) PinMessage("Too many attempts. Try again in ${seconds}s.")
                error?.let { PinMessage(it) }
            }
        },
        confirmButton = {
            if (!showForm) TextButton(onClick = close, enabled = !busy) { Text("Done") }
            else {
                val valid = regularPin.length == 6 && seconds == 0L && when {
                    requesting -> isValidMessengerEmail(email.trim())
                    confirming -> challenge != null && code.length == 8 && (disabling || (consent && newPinMatches))
                    else -> true
                }
                TextButton(onClick = {
                    val current = regularPin
                    val address = email.trim()
                    val enteredCode = code
                    val emergency = emergencyPin
                    val repeated = confirmation
                    perform {
                        when {
                            requesting -> {
                                emailedChallenge = actions.requestCode(address, current, disabling)
                                email = ""
                                move(if (disabling) EmergencyStep.ConfirmDisable else EmergencyStep.ConfirmEnable)
                            }
                            confirming && challenge != null -> {
                                if (disabling) actions.disarm(challenge, enteredCode, current)
                                else actions.arm(challenge, enteredCode, current, emergency, repeated)
                                changed()
                            }
                            step == EmergencyStep.CancelSetup -> { actions.cancelSetup(current); changed() }
                        }
                    }
                }, enabled = valid && !busy) {
                    Text(when {
                        busy -> "Working…"
                        requesting -> "Send email code"
                        step == EmergencyStep.ConfirmDisable -> "Turn off emergency deletion"
                        step == EmergencyStep.ConfirmEnable -> "Enable emergency deletion"
                        else -> "Cancel setup"
                    })
                }
            }
        },
        dismissButton = { if (showForm) TextButton(onClick = { move(EmergencyStep.Summary) }, enabled = !busy) { Text("Back") } })
}

@Composable
private fun EmergencyConsequences() {
    Text("The emergency PIN works offline while this account has a valid Hardened receipt. Open Hardened tools while online to check or renew access.")
    Text("Both PINs stay on this phone. Entering the emergency PIN on the Messenger lock screen immediately starts removing this app’s local messages, session and encryption keys, even offline.")
    Text("Messenger then requests permanent account deactivation, signs out your devices and leaves your rooms. Keep the app installed until the server confirms completion. Uninstalling or clearing app storage first can lose the pending request.")
    Text("Server uploads, chat history and backups may remain after account closure. Other devices can retain local data, including saved copies. Android asks for confirmation before uninstalling Messenger from this phone.")
}

@Composable
internal fun MessengerEmergencyStatusScreen(phase: ErasurePhase, onRetry: () -> Unit, onUninstall: () -> Unit, message: String? = null,
    onFinish: (() -> Unit)? = null) {
    val app = LocalContext.current.applicationContext as? MessengerApplication
    val replacing = remember(phase) { runCatching { app?.emergency?.ticket?.isProfileReplacement() == true }.getOrDefault(false) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(when (phase) {
                ErasurePhase.LocalPurgeRequired -> "Removing local Messenger data"
                ErasurePhase.PendingServer -> if (replacing) "New profile pending" else "Account deletion pending"
                ErasurePhase.NeedsAttention -> if (replacing) "Check your profile request" else "Account deletion needs attention"
                ErasurePhase.Completed -> if (replacing) "New profile ready" else "Account closure confirmed"
                else -> "Checking deletion status"
            }, style = MaterialTheme.typography.headlineMedium)
            Text(when (phase) {
                ErasurePhase.LocalPurgeRequired -> "Messenger is clearing this phone’s conversation data, session and encryption keys. Keep the app installed."
                ErasurePhase.PendingServer -> "Local Messenger data has been cleared. Messenger will retry the account request when this phone is online. Keep the app installed and its storage intact until confirmation."
                ErasurePhase.NeedsAttention -> "The server has not confirmed your request. Keep Messenger installed and retry."
                ErasurePhase.Completed -> if (replacing) "Your old profile is retired. This phone’s Messenger data has been cleared. Your email and billing stay linked to your new profile."
                    else if (onFinish != null) "Your Messenger account is closed and this phone’s Messenger data has been cleared."
                    else "The server has confirmed account deactivation. Other participants may retain their copies of messages. Android will ask you to confirm uninstalling this app."
                else -> "Messenger could not confirm the saved deletion status. Keep the app installed and retry."
            })
            message?.let { PinMessage(it) }
            if (phase == ErasurePhase.Completed && onFinish != null) {
                Text(if (replacing) "Choose Done and verify the same email again. Allow at least one minute between codes. If you reached the hourly limit, try again later. Set up fresh recovery keys and verify your contacts."
                    else "Choose Done to return to sign-in. Verify a different, unused email for a new account with fresh keys.")
                Button(onClick = onFinish) { Text("Done") }
            }
            else if (phase == ErasurePhase.Completed) Button(onClick = onUninstall) { Text("Uninstall Messenger") }
            else OutlinedButton(onClick = onRetry) { Text("Retry") }
        }
    }
}
