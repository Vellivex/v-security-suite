package com.vellivex.messenger

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PIN_LENGTH = 6

@Composable
internal fun PinField(
    label: String, value: String, onChange: (String) -> Unit, enabled: Boolean,
    modifier: Modifier = Modifier, onDone: (() -> Unit)? = null,
) {
    if (secureSecretField(label, value, onChange, enabled, PIN_LENGTH, numeric = true, modifier = modifier)) return
    OutlinedTextField(
        value = value,
        onValueChange = { input -> if (input.length <= PIN_LENGTH && input.all { it in '0'..'9' }) onChange(input) },
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false,
            imeAction = if (onDone == null) ImeAction.Default else ImeAction.Done,
        ),
        keyboardActions = if (onDone == null) KeyboardActions.Default else KeyboardActions(onDone = { onDone() }),
        modifier = modifier.fillMaxWidth(),
    )
}

@Composable
internal fun retrySeconds(store: MessengerAppLockStore, revision: Int): Long {
    val seconds by produceState(0L, store, revision) {
        val initial = withContext(Dispatchers.IO) { store.retryAfterMillis() }
        val start = SystemClock.elapsedRealtime()
        while (true) {
            val remaining = (initial - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0L)
            value = remaining / 1000 + if (remaining % 1000 == 0L) 0 else 1
            if (remaining == 0L) break
            delay(remaining.coerceAtMost(1000L))
        }
    }
    return seconds
}

@Composable
internal fun PinMessage(message: String) {
    Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun MessengerLockedScreen(
    store: MessengerAppLockStore,
    canUseBiometrics: Boolean,
    onBiometricUnlock: () -> Unit,
    onPinUnlocked: () -> Unit,
    checkPin: suspend (String) -> MessengerUnlockResult,
    onEmergencyTriggered: () -> Unit,
    biometricMessage: String? = null,
    lockNote: String? = null,
) {
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    val seconds = retrySeconds(store, revision)
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { pin = "" }
    // A complete PIN alone never submits. Both explicit actions consume the same
    // attempt, including the lockout and emergency checks in the coordinator.
    val submit: () -> Unit = {
        if (!busy && seconds == 0L && pin.length == PIN_LENGTH) {
            busy = true
            val entry = pin
            pin = ""
            scope.launch {
                try {
                    when (checkPin(entry)) {
                        MessengerUnlockResult.Unlocked -> onPinUnlocked()
                        MessengerUnlockResult.Emergency -> onEmergencyTriggered()
                        MessengerUnlockResult.Denied -> {
                            error = "Incorrect PIN. Try again."
                            revision++
                        }
                    }
                } finally {
                    busy = false
                }
            }
        }
    }
    Surface(Modifier.fillMaxSize()) {
        // Keep the button anchored as the IME animates. The column can scroll on
        // small screens and in landscape. Status changes appear below the target.
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 24.dp, vertical = 16.dp),
            contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 420.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Messenger is locked", style = MaterialTheme.typography.headlineMedium)
                PinField("Messenger PIN", pin, { pin = it; error = null }, !busy && seconds == 0L,
                    Modifier.testTag("app_lock_pin"), onDone = submit)
                Button(onClick = submit, enabled = pin.length == PIN_LENGTH && !busy && seconds == 0L,
                    modifier = Modifier.fillMaxWidth().testTag("app_lock_submit")) { Text("Unlock") }
                val message = if (seconds > 0) "Too many attempts. Try again in ${seconds}s." else error ?: biometricMessage
                if (message != null) PinMessage(message)
                if (lockNote != null) Text(lockNote, style = MaterialTheme.typography.bodySmall)
                if (canUseBiometrics) OutlinedButton(onClick = onBiometricUnlock, enabled = !busy,
                    modifier = Modifier.fillMaxWidth()) { Text("Use biometrics") }
            }
        }
    }
}

private enum class LockAction(val label: String) {
    Enroll("Set up PIN"), Change("Change PIN"), Disable("Turn off App Lock"),
    EnableBiometric("Enable biometric unlock"), DisableBiometric("Turn off biometric unlock"),
    EnableCallAnswer("Allow calls without app PIN?"), DisableCallAnswer("Require App Lock for calls?"),
}

private data class LockSummary(val enabled: Boolean, val biometric: Boolean, val emergency: Boolean, val calls: Boolean)

@Composable
internal fun MessengerAppLockSettings(
    store: MessengerAppLockStore,
    biometric: MessengerBiometricUnlock,
    canUseBiometrics: Boolean,
    onSettingsChanged: () -> Unit,
    onClose: () -> Unit,
    emergency: MessengerEmergencySettingsActions? = null,
) {
    val scope = rememberCoroutineScope()
    var action by remember { mutableStateOf<LockAction?>(null) }
    var current by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var summary by remember(store) { mutableStateOf<LockSummary?>(null) }
    var showEmergency by remember { mutableStateOf(false) }
    val seconds = retrySeconds(store, revision)
    LaunchedEffect(store, revision) {
        summary = withContext(Dispatchers.IO) {
            LockSummary(store.enabled, store.biometricEnabled, store.emergencyEnabled, store.allowCallAnswer)
        }
    }
    fun select(next: LockAction?) {
        current = ""
        newPin = ""
        confirmation = ""
        error = null
        action = next
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { select(null) }
    if (showEmergency && emergency != null) {
        MessengerEmergencySettingsDialog(emergency, store, close = {
            showEmergency = false
            revision++
        }, changed = {
            showEmergency = false
            revision++
            onSettingsChanged()
        })
        return
    }
    val selected = action
    val needsNewPin = selected == LockAction.Enroll || selected == LockAction.Change
    val needsCurrent = selected != LockAction.Enroll
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(selected?.label ?: "App Lock") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (selected == null) {
                    val settings = summary
                    when {
                        settings == null -> Text("Checking App Lock…")
                        !settings.enabled -> {
                            Text("App Lock is off")
                            Text("Set a separate six-digit PIN to open Messenger on this phone.")
                            OutlinedButton(onClick = { select(LockAction.Enroll) }) { Text(LockAction.Enroll.label) }
                        }
                        else -> {
                            val usesBiometric = settings.biometric
                            Text("App Lock is on")
                            Text("Messenger locks when you leave the app or lock this phone. Background alerts can still arrive.")
                            OutlinedButton(onClick = { select(LockAction.Change) }) { Text(LockAction.Change.label) }
                            if (canUseBiometrics || usesBiometric) {
                                Row(Modifier.fillMaxWidth().toggleable(value = usesBiometric, role = Role.Switch,
                                    onValueChange = { select(if (it) LockAction.EnableBiometric else LockAction.DisableBiometric) }),
                                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Biometric unlock", Modifier.weight(1f))
                                    Switch(checked = usesBiometric, onCheckedChange = null)
                                }
                            }
                            Row(Modifier.fillMaxWidth().toggleable(value = settings.calls, role = Role.Switch,
                                onValueChange = { select(if (it) LockAction.EnableCallAnswer else LockAction.DisableCallAnswer) }),
                                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Answer calls without app PIN", Modifier.weight(1f))
                                Switch(checked = settings.calls, onCheckedChange = null)
                            }
                            Text("Only verified incoming one-to-one voice and video calls. Android must be unlocked. Chats stay locked.",
                                style = MaterialTheme.typography.bodySmall)
                            if (emergency != null) {
                                if (emergency.canEnroll || emergency.phase in setOf(ErasurePhase.Armed, ErasurePhase.Preparing)) {
                                    OutlinedButton(onClick = { showEmergency = true }) { Text("Emergency deletion") }
                                } else if (emergency.phase == ErasurePhase.Off) {
                                    Text("Emergency deletion is available with Hardened. Open Hardened tools to check your access.",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            val canDisable = !settings.emergency && (emergency == null || emergency.phase == ErasurePhase.Off)
                            if (canDisable) TextButton(onClick = { select(LockAction.Disable) }) { Text(LockAction.Disable.label) }
                            else Text("Finish or turn off emergency deletion before turning off App Lock.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                } else {
                    when (selected) {
                        LockAction.Enroll -> Text("Choose six digits you can remember. Your email code and recovery key cannot reset this PIN.")
                        LockAction.Change -> Text("Enter your current Messenger PIN and choose a new six-digit PIN.")
                        LockAction.Disable -> Text("Turning off App Lock clears this phone’s stored relay packages. Enter your current PIN to confirm.")
                        LockAction.EnableBiometric -> Text("Allow an enrolled fingerprint or another strong biometric on this phone to unlock Messenger. Enter your PIN to confirm.")
                        LockAction.DisableBiometric -> Text("Enter your PIN to switch to PIN-only access.")
                        LockAction.EnableCallAnswer -> Text("Anyone holding this phone while Android is unlocked can answer verified incoming one-to-one voice and video calls. They can hear or see the call. Chats stay locked. Enter your current PIN to allow this.")
                        LockAction.DisableCallAnswer -> Text("Enter your current PIN to require unlocking Messenger before answering calls again.")
                    }
                    if (needsCurrent) PinField("Current PIN", current, { current = it; error = null }, !busy && seconds == 0L)
                    if (needsNewPin) {
                        PinField("New PIN", newPin, { newPin = it; error = null }, !busy)
                        PinField("Confirm new PIN", confirmation, { confirmation = it; error = null }, !busy)
                    }
                    val message = if (needsCurrent && seconds > 0) "Too many attempts. Try again in ${seconds}s." else error
                    if (message != null) PinMessage(message)
                }
            }
        },
        confirmButton = {
            if (selected == null) TextButton(onClick = onClose, enabled = !busy) { Text("Done") }
            else TextButton(enabled = !busy && (!needsCurrent || (current.length == PIN_LENGTH && seconds == 0L)) &&
                (!needsNewPin || (newPin.length == PIN_LENGTH && confirmation.length == PIN_LENGTH)), onClick = {
                if (!busy) {
                    if (needsNewPin && newPin != confirmation) {
                        confirmation = ""
                        error = "The PINs didn’t match. Confirm your new PIN again."
                    } else {
                        busy = true
                        val old = current
                        val replacement = newPin
                        scope.launch {
                            val failure = withContext(Dispatchers.IO) {
                                applyLockChange(selected, store, biometric, old, replacement)
                            }
                            busy = false
                            revision++
                            if (failure == null) {
                                summary = null
                                select(null)
                                onSettingsChanged()
                            } else {
                                current = ""
                                error = failure
                            }
                        }
                    }
                }
            }) { Text(if (needsNewPin) "Save PIN" else "Confirm") }
        },
        dismissButton = {
            if (selected != null) TextButton(onClick = { select(null) }, enabled = !busy) { Text("Cancel") }
        },
    )
}

private fun applyLockChange(action: LockAction, store: MessengerAppLockStore, biometric: MessengerBiometricUnlock,
    current: String, replacement: String): String? {
    val success = when (action) {
        LockAction.Enroll -> store.enroll(replacement)
        LockAction.Change -> store.changePin(current, replacement)
        LockAction.Disable -> store.disable(current).also { if (it) biometric.clear() }
        LockAction.EnableBiometric -> {
            if (!store.verify(current)) return "Couldn’t confirm the current PIN. Try again."
            if (!biometric.prepareAfterPinVerification()) return "Biometric setup is unavailable. Try again or keep using your PIN."
            store.setBiometricEnabled(current, true).also { if (!it) biometric.clear() }
        }
        LockAction.DisableBiometric -> store.setBiometricEnabled(current, false).also { if (it) biometric.clear() }
        LockAction.EnableCallAnswer -> store.setAllowCallAnswer(current, true)
        LockAction.DisableCallAnswer -> store.setAllowCallAnswer(current, false)
    }
    return when {
        success -> null
        action == LockAction.Enroll -> "Couldn’t save App Lock. Try again."
        else -> "Couldn’t confirm the PIN or save this change. Try again."
    }
}
