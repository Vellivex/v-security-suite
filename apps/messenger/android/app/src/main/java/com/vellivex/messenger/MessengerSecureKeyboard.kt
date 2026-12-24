// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.vellivex.keyboard.SecureKeyLayout
import com.vellivex.keyboard.SecureKeyPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalConversationKeyboard = staticCompositionLocalOf<ChatKeyboard?> { null }

internal class ChatKeyboard(
    val settings: MessengerKeyboardSettings, val owner: String, val room: String
) {
    var automatic by mutableStateOf(owner.isNotBlank() && room.isNotBlank() && settings.active(owner, room))
    var active by mutableStateOf(automatic)
    var available by mutableStateOf(false)
    val keys by lazy { SecureKeyLayout(settings.appearance.read(), secure = true) }
    var panel: SecureKeyPanel? = null
    fun sent() {
        if (!active) return
        panel?.confirmedSend() ?: keys.sent()
    }
}

@Composable
internal fun rememberChatKeyboard(
    owner: String?, room: String?, editor: Any, clearDraft: () -> Unit
): ChatKeyboard {
    val context = LocalContext.current.applicationContext
    val keyboard = remember(context, owner, room, editor) {
        ChatKeyboard(MessengerKeyboardSettings(context), owner.orEmpty(), room.orEmpty())
    }
    LaunchedEffect(keyboard) {
        if (!owner.isNullOrBlank() && !room.isNullOrBlank())
            keyboard.available = withContext(Dispatchers.IO) { keyboard.settings.allowed(owner) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (keyboard.active) { clearDraft(); keyboard.keys.clear() }
    }
    DisposableEffect(keyboard) {
        onDispose {
            if (keyboard.active) { clearDraft(); keyboard.keys.clear() }
            keyboard.panel = null
        }
    }
    return keyboard
}

internal fun removeLastCodePoint(value: String): String =
    if (value.isEmpty()) value else value.substring(0, value.offsetByCodePoints(value.length, -1))

/** An edit or attachment caption inherits the active conversation protection. */
@Composable
internal fun protectedMessageField(
    keyboard: ChatKeyboard?, label: String, initial: String, change: (String) -> Unit,
    maxBytes: Int, enabled: Boolean
): Boolean {
    if (keyboard == null || !keyboard.active) return false
    var editing by remember(keyboard) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { change("") }
    OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = enabled,
        onClick = { keyboard.keys.opened(); editing = true }) {
        Text(initial.ifEmpty { "Secure · $label" }, maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
    if (editing && enabled) ProtectedEntryDialog(label, initial, keyboard.keys, secret = false,
        accepts = { it.encodeToByteArray().size <= maxBytes },
        close = { editing = false }, applyValue = { change(it); editing = false })
    return true
}

/** The protected branch contains neither an Editable nor a connection to Android's IME. */
@Composable
internal fun SecureComposer(
    keyboard: ChatKeyboard, value: String, change: (String) -> Unit, modifier: Modifier,
    enabled: Boolean = true, label: String = "Message", maxBytes: Int = 4096,
    standard: @Composable () -> Unit
) = key(keyboard) {
    val focus = LocalFocusManager.current
    val ime = LocalSoftwareKeyboardController.current
    var editing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    fun open() {
        if (!keyboard.active && !keyboard.settings.allowed(keyboard.owner)) {
            problem = true
            return
        }
        focus.clearFocus(force = true)
        ime?.hide()
        keyboard.active = true
        keyboard.keys.opened()
        editing = true
    }
    if (keyboard.available || keyboard.active) IconButton(onClick = ::open, enabled = enabled) {
        val active = keyboard.active
        Canvas(Modifier.size(24.dp).semantics {
            contentDescription = if (active) "Secure keyboard on" else "Use secure keyboard"
        }) {
            val w = size.width
            val h = size.height
            val shield = Path().apply {
                moveTo(w * .5f, 0f)
                lineTo(w * .9f, h * .17f)
                lineTo(w * .9f, h * .5f)
                quadraticBezierTo(w * .9f, h * .8f, w * .5f, h)
                quadraticBezierTo(w * .1f, h * .8f, w * .1f, h * .5f)
                lineTo(w * .1f, h * .17f)
                close()
            }
            drawPath(shield, if (active) Color(0xFF55C8FF) else Color(0xFFD2DBEC))
            drawCircle(Color(0xFF15304A), w * .12f)
        }
    }
    if (!keyboard.active) standard() else OutlinedButton(onClick = ::open, enabled = enabled, modifier = modifier) {
        Text(value.ifEmpty { "Secure · $label" }, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
    if (problem) AlertDialog(onDismissRequest = { problem = false },
        title = { Text("Secure Keyboard") },
        text = { Text("Check Hardened access and try again.") },
        confirmButton = { TextButton(onClick = { problem = false }) { Text("Close") } })
    if (keyboard.active && editing && enabled) {
        ProtectedEntryDialog(label, value, keyboard.keys, secret = false,
            accepts = { it.encodeToByteArray().size <= maxBytes },
            close = { editing = false },
            applyValue = { change(it); editing = false },
            keyboard = keyboard, switchKeyboard = { confirm = true })
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Switch to Android’s keyboard?") },
        text = { Text("This clears the secure draft. Android’s keyboard will handle new text for this visit. Your saved chat preference stays the same.") },
        confirmButton = {
            TextButton(onClick = {
                change("")
                keyboard.keys.clear()
                keyboard.active = false
                editing = false
                confirm = false
            }) { Text("Clear and switch") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Stay secure") } }
    )
}

/** Returns true when the protected field replaced the platform text field. */
@Composable
internal fun secureSecretField(
    label: String, value: String, onChange: (String) -> Unit, enabled: Boolean,
    maxLength: Int, numeric: Boolean = false, modifier: Modifier = Modifier, visible: Boolean = false,
    branded: Boolean = false
): Boolean {
    val context = LocalContext.current.applicationContext
    val settings = remember(context) { MessengerKeyboardSettings(context) }
    if (!settings.read(if (numeric) SCRAMBLE_PIN else SECURE_PASSWORD)) return false
    val focus = LocalFocusManager.current
    val ime = LocalSoftwareKeyboardController.current
    var show by remember(label) { mutableStateOf(false) }
    OutlinedButton(
        enabled = enabled, modifier = modifier.fillMaxWidth(),
        onClick = { focus.clearFocus(force = true); ime?.hide(); show = true }
    ) {
        val display = when {
            value.isEmpty() -> "Secure entry"
            visible -> value
            else -> "•".repeat(value.length.coerceAtMost(16))
        }
        Text(label + " · " + display)
    }
    if (show && enabled) {
        val keys = remember(label) {
            SecureKeyLayout(settings.appearance.read(), secure = true, pin = numeric, password = true)
        }
        ProtectedEntryDialog(label, value, keys, secret = true, branded = branded,
            accepts = { it.length <= maxLength && (!numeric || it.all { c -> c in '0'..'9' }) },
            close = { show = false },
            applyValue = { onChange(it); show = false })
    }
    return true
}

@Composable
private fun ProtectedEntryDialog(
    label: String, initial: String, keys: SecureKeyLayout, secret: Boolean,
    accepts: (String) -> Boolean, close: () -> Unit, applyValue: (String) -> Unit,
    keyboard: ChatKeyboard? = null, switchKeyboard: (() -> Unit)? = null, branded: Boolean = false
) {
    var input by remember { mutableStateOf(initial) }
    var failed by remember { mutableStateOf(false) }
    val currentAccepts by rememberUpdatedState(accepts)
    val commit by rememberUpdatedState(applyValue)
    fun forget() { input = ""; close() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { forget() }
    DisposableEffect(keys) {
        onDispose {
            input = ""
            keyboard?.panel = null
            if (secret) keys.clear()
        }
    }
    Dialog(onDismissRequest = ::forget, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn
    )) {
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            Surface(Modifier.fillMaxWidth().padding(8.dp), shape = MaterialTheme.shapes.large) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (secret) label + " · " + input.length else label,
                            Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = ::forget) { Text("Cancel") }
                    }
                    Text(
                        if (secret) "•".repeat(input.length.coerceAtMost(32)) else input.takeLast(280),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 38.dp).clearAndSetSemantics {
                            contentDescription = if (secret) "Masked entry" else "Message preview"
                        },
                        maxLines = 4, overflow = TextOverflow.Ellipsis
                    )
                    if (branded) VxPinMark(true, Modifier.padding(vertical = 4.dp)
                        .testTag("app_lock_shuffled_logo"))
                    AndroidView(
                        factory = { viewContext ->
                            SecureKeyPanel(viewContext, keys, secret,
                                insert = { character ->
                                    val next = input + character
                                    if (currentAccepts(next)) { input = next; true } else false
                                },
                                backspace = { input = removeLastCodePoint(input) },
                                actionLabel = "Done", action = { commit(input) },
                                allowNewline = !secret
                            ).also { keyboard?.panel = it }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (keyboard != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = keyboard.automatic,
                                enabled = keyboard.automatic || keyboard.available,
                                onCheckedChange = { next ->
                                    val settings = keyboard.settings
                                    val saved = settings.write(keyboard.owner,
                                        settings.chat(keyboard.owner, keyboard.room), next)
                                    if (saved) keyboard.automatic = next
                                    failed = !saved
                                })
                            Text("Start secure in this chat")
                        }
                        if (failed) Text("Couldn’t save this chat preference.")
                        if (switchKeyboard != null)
                            TextButton(onClick = switchKeyboard) { Text("Use Android keyboard…") }
                    }
                }
            }
        }
    }
}
