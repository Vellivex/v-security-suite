package com.vellivex.messenger

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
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
import java.io.InputStream

internal fun readVaultTransfer(stream: InputStream): String {
    val packet = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = stream.read(buf)
        if (n < 0) break
        require(n > 0 && packet.size() + n <= MessengerVVault.MAX_INPUT)
        packet.write(buf, 0, n)
    }
    return packet.toByteArray().decodeToString(throwOnInvalidSequence = true).also(MessengerVVault::validate)
}

@Composable
internal fun MessengerVaultRelayPanel(userId: String, relay: Boolean, onBack: () -> Unit, onUsePackage: (String) -> Unit,
    initialPackage: String? = null, canUse: () -> Boolean, fileNotice: String = "", clearFileNotice: () -> Unit = {}) {
    val context = LocalContext.current
    val files = (LocalActivity.current as? MainActivity)?.toolFilePickers
    val tool = if (relay) HardenedTool.Relay else HardenedTool.Vault
    val scope = rememberCoroutineScope()
    var decrypt by remember { mutableStateOf(!relay && initialPackage != null) }
    var input by remember { mutableStateOf(initialPackage.orEmpty()) }
    var passphrase by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var generation by remember { mutableLongStateOf(0L) }
    fun reset() { generation++; input = ""; passphrase = ""; output = ""; status = ""; busy = false }
    fun invalidate() { generation++; output = ""; status = ""; clearFileNotice() }

    LifecycleStartEffect(Unit) { onStopOrDispose { reset() } }
    LaunchedEffect(generation) {
        if (input.isNotEmpty() || output.isNotEmpty() || passphrase.isNotEmpty()) {
            delay(120_000)
            reset()
            status = "Cleared after two minutes of inactivity."
        }
    }
    val returned = files?.state?.result
    LaunchedEffect(returned) {
        val item = returned ?: return@LaunchedEffect
        if (item.request.owner != userId || item.request.tool != tool || item.request.export != null ||
            !canUse() || files?.state?.take(item) != true) return@LaunchedEffect
        val uri = item.uri ?: return@LaunchedEffect
        reset()
        decrypt = !relay
        val id = generation
        busy = true
        // Consuming the result above removes it from composition. Keep the import scoped to this panel.
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    require(isExternalToolDocument(context, uri))
                    checkNotNull(context.contentResolver.openInputStream(uri)).use(::readVaultTransfer)
                }
                if (generation == id && canUse()) { input = text; busy = false; generation++ }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (generation == id) status = "Choose a valid VVault file." }
            finally { if (generation == id) busy = false }
        }
    }
    fun process() {
        if (!canUse() || busy) return
        clearFileNotice()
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
                if (generation == id && canUse()) {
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
            if (fileNotice.isNotEmpty()) Text(fileNotice)
            if (relay || decrypt) TextButton(onClick = {
                if (canUse()) try {
                    clearFileNotice()
                    checkNotNull(files).pick(userId, tool, arrayOf("*/*"))
                } catch (_: RuntimeException) { status = "Couldn’t open the file picker." }
            }, enabled = !busy) { Text("Open encrypted file") }
            CompositionLocalProvider(LocalSaveableStateRegistry provides null, *privateClipboardValues()) {
                OutlinedTextField(input, { value ->
                    if (value.length <= (if (relay || decrypt) MessengerVVault.MAX_INPUT else MessengerVVault.MAX_PLAINTEXT)) {
                        input = value; invalidate()
                    }
                }, label = { Text(if (relay || decrypt) "Encrypted package" else "Message") },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    enabled = !busy, maxLines = 4, modifier = Modifier.fillMaxWidth())
                if (!relay && !secureSecretField("Passphrase", passphrase, { passphrase = it; invalidate() }, !busy, 1024))
                OutlinedTextField(passphrase, { if (it.length <= 1024) { passphrase = it; invalidate() } },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    label = { Text("Passphrase") }, supportingText = if (!decrypt) { { Text("Use at least 14 characters. Share the passphrase separately.") } } else null,
                    enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
            Button(onClick = ::process, enabled = !busy && input.isNotEmpty() && (relay || decrypt || passphrase.length >= 14)) {
                Text(when { busy -> "Working…"; relay -> "Check package"; decrypt -> "Decrypt message"; else -> "Encrypt message" })
            }
            if (output.isNotEmpty()) {
                if (decrypt && !relay) {
                    Text("Decrypted message")
                    PrivateClipboardProvider { SelectionContainer { Text(output) } }
                } else {
                    Text(if (relay) "VVault package format checked." else "Message encrypted.")
                    if (MessengerVVault.isChatPackage(output)) Button(onClick = { if (canUse()) onUsePackage(output) }) { Text("Use in chat") }
                    else Text("This package is too large for a chat message. Save it and send it as an attachment.")
                    OutlinedButton(onClick = {
                        if (canUse()) try {
                            clearFileNotice()
                            checkNotNull(files).exportVault(userId, tool, output)
                        } catch (_: Exception) { status = "Couldn’t save the encrypted file." }
                    }) { Text("Save encrypted file") }
                }
            }
            if (status.isNotEmpty()) Text(status)
            TextButton(onClick = { reset(); clearFileNotice() }) { Text("Clear") }
        } }, confirmButton = { TextButton(onClick = onBack) { Text("Back") } })
}
