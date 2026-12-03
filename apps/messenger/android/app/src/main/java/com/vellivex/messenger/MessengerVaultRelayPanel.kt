package com.vellivex.messenger

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

@Composable
internal fun MessengerVaultRelayPanel(relay: Boolean, onBack: () -> Unit, onUsePackage: (String) -> Unit,
    initialPackage: String? = null) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var decrypt by remember { mutableStateOf(!relay && initialPackage != null) }
    var input by remember { mutableStateOf(initialPackage.orEmpty()) }
    var passphrase by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var generation by remember { mutableLongStateOf(0L) }
    // Only ciphertext may cross the document picker. All secrets stay in unsaved UI state.
    var export by remember { mutableStateOf<String?>(null) }
    fun reset() { generation++; input = ""; passphrase = ""; output = ""; status = ""; busy = false }
    fun invalidate() { generation++; output = ""; status = "" }

    LifecycleStartEffect(Unit) { onStopOrDispose { reset() } }
    LaunchedEffect(generation) {
        if (input.isNotEmpty() || output.isNotEmpty() || passphrase.isNotEmpty()) {
            delay(120_000)
            reset()
            status = "Cleared after two minutes of inactivity."
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val ciphertext = export
        export = null
        if (uri?.scheme == "content" && ciphertext != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(resolver.openOutputStream(uri, "wt")).bufferedWriter(Charsets.UTF_8).use { it.write(ciphertext) }
                }
                status = "Encrypted file saved."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status = "Couldn’t save the encrypted file." }
        }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri?.scheme == "content") {
            reset()
            val id = generation
            busy = true
            scope.launch {
                try {
                    val text = withContext(Dispatchers.IO) {
                        checkNotNull(resolver.openInputStream(uri)).use { stream ->
                            val packet = ByteArrayOutputStream()
                            val buf = ByteArray(8192)
                            while (true) {
                                val n = stream.read(buf)
                                if (n < 0) break
                                require(packet.size() + n <= MessengerVVault.MAX_INPUT)
                                packet.write(buf, 0, n)
                            }
                            packet.toByteArray().decodeToString(throwOnInvalidSequence = true).also(MessengerVVault::validate)
                        }
                    }
                    if (generation == id) { input = text; generation++ }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (generation == id) status = "Choose a valid VVault file." }
                finally { if (generation == id || generation == id + 1) busy = false }
            }
        }
    }
    fun process() {
        val source = input
        val secret = passphrase
        val id = ++generation
        val unlocking = decrypt
        output = ""
        status = ""
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    when {
                        relay -> source.also(MessengerVVault::validate)
                        unlocking -> MessengerVVault.decrypt(source, secret)
                        else -> MessengerVVault.encrypt(source, secret)
                    }
                }
                if (generation == id) {
                    output = result
                    passphrase = ""
                    input = ""
                    busy = false
                    generation++
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (generation == id) status = when {
                    relay -> "Invalid VVault package."
                    unlocking -> "Couldn’t decrypt. Check the passphrase and encrypted package."
                    else -> "Couldn’t encrypt. Use up to 128 KiB of text and a passphrase of 14–1,024 characters."
                }
            } finally { if (generation == id) busy = false }
        }
    }
    AlertDialog(onDismissRequest = onBack, title = { Text(if (relay) "VRelay" else "VVault") },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!relay) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !decrypt, enabled = !busy, onClick = { if (decrypt) { reset(); decrypt = false } },
                    label = { Text("Encrypt") })
                FilterChip(selected = decrypt, enabled = !busy, onClick = { if (!decrypt) { reset(); decrypt = true } },
                    label = { Text("Decrypt") })
            }
            if (relay || decrypt) TextButton(onClick = { load.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Open encrypted file") }
            OutlinedTextField(input, { value ->
                if (value.length <= (if (relay || decrypt) MessengerVVault.MAX_INPUT else MessengerVVault.MAX_PLAINTEXT)) {
                    input = value; invalidate()
                }
            }, label = { Text(if (relay || decrypt) "Encrypted package" else "Message") },
                enabled = !busy, maxLines = 4, modifier = Modifier.fillMaxWidth())
            if (!relay) OutlinedTextField(passphrase, { if (it.length <= 1024) { passphrase = it; invalidate() } },
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                label = { Text("Passphrase") }, supportingText = if (!decrypt) { { Text("Use at least 14 characters. Share the passphrase separately.") } } else null,
                enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = ::process, enabled = !busy && input.isNotEmpty() && (relay || decrypt || passphrase.length >= 14)) {
                Text(when { busy -> "Working…"; relay -> "Check package"; decrypt -> "Decrypt message"; else -> "Encrypt message" })
            }
            if (output.isNotEmpty()) {
                if (decrypt && !relay) {
                    Text("Decrypted message")
                    SelectionContainer { Text(output) }
                } else {
                    Text(if (relay) "VVault package format checked." else "Message encrypted.")
                    if (MessengerVVault.isChatPackage(output)) Button(onClick = { onUsePackage(output) }) { Text("Use in chat") }
                    else Text("This package is too large for a chat message. Save it and send it as an attachment.")
                    OutlinedButton(onClick = { export = output; save.launch("message.vvault") }) { Text("Save encrypted file") }
                }
            }
            if (status.isNotEmpty()) Text(status)
            TextButton(onClick = { reset(); export = null }) { Text("Clear") }
        } }, confirmButton = { TextButton(onClick = onBack) { Text("Back") } })
}
