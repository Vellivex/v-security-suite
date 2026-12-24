package com.vellivex.messenger

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp

@Composable
internal fun StyledChatText(raw: String, formatted: Boolean = true) {
    val size = LocalInbox.current?.value?.messageTextSize ?: MessageTextSize.SystemDefault
    var reveal by remember(raw) { mutableStateOf(false) }
    val display = remember(raw, reveal, formatted) {
        if (formatted) parseChatDisplay(raw, reveal) else ChatDisplay(raw, emptyList())
    }
    if (display.spans.isEmpty()) {
        HeldMessage(raw) { Text(display.text, fontSize = size.fontSp.sp, lineHeight = size.lineSp.sp) }
        return
    }
    val accent = MaterialTheme.colorScheme.primary
    HeldMessage(raw) {
        Text(buildAnnotatedString {
            append(display.text)
            for (span in display.spans) {
                val style = when (span.style) {
                    ChatStyle.Bold -> SpanStyle(fontWeight = FontWeight.Bold)
                    ChatStyle.Italic -> SpanStyle(fontStyle = FontStyle.Italic)
                    ChatStyle.Mono -> SpanStyle(fontFamily = FontFamily.Monospace)
                    ChatStyle.Strike -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                    ChatStyle.Spoiler -> SpanStyle(color = accent, fontWeight = FontWeight.Medium)
                }
                addStyle(style, span.start, span.end)
            }
        }, fontSize = size.fontSp.sp, lineHeight = size.lineSp.sp)
    }
    if (display.spans.any { it.style == ChatStyle.Spoiler })
        TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "Hide spoilers" else "Reveal spoilers") }
}

@Composable
internal fun ChatFormattingDialog(draft: String, close: () -> Unit, save: (String) -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(draft, TextRange(0, draft.length))) }
    AlertDialog(onDismissRequest = close, title = { Text("Format text") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Select text, then choose a style. Earlier apps display the text and formatting marks, including spoilers.")
            PrivateClipboardProvider {
                OutlinedTextField(value, { if (it.text.encodeToByteArray().size <= 4096) value = it },
                    label = { Text("Message text") }, maxLines = 5, modifier = Modifier.fillMaxWidth())
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                for (style in ChatStyle.entries) {
                    val lo = value.selection.min
                    val hi = value.selection.max
                    val part = value.text.substring(lo, hi)
                    val wrapped = style.marker + part + style.marker
                    val new = value.text.replaceRange(lo, hi, wrapped)
                    TextButton(onClick = { value = TextFieldValue(new, TextRange(lo + wrapped.length)) },
                        enabled = part.isNotBlank() && part == part.trim() && !part.contains(style.marker) &&
                            new.encodeToByteArray().size <= 4096) { Text(style.title) }
                }
            }
            Text("Preview", style = MaterialTheme.typography.labelSmall)
            StyledChatText(value.text)
        }
    }, confirmButton = { TextButton(onClick = { save(value.text) }) { Text("Apply") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
internal fun CustomChatTimer(saving: Boolean, select: (ChatTimerChoice) -> Unit, maximum: ChatExpiry? = null) {
    var quantity by remember { mutableStateOf("") }
    var unit by remember { mutableStateOf("minutes" to 60_000L) }
    val choice = quantity.toLongOrNull()?.let { ChatExpiry.fromMillis(it * unit.second) }
    OutlinedTextField(quantity, { if (it.length <= 7 && it.all { c -> c in '0'..'9' }) quantity = it },
        singleLine = true, label = { Text("Custom timer") }, enabled = !saving,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        for (option in listOf("seconds" to 1_000L, "minutes" to 60_000L, "hours" to 3_600_000L, "days" to 86_400_000L))
            TextButton(onClick = { unit = option }, enabled = !saving) {
                Text((if (unit == option) "✓ " else "") + option.first)
            }
    }
    if (maximum != null && (choice == null || choice.millis > maximum.millis)) Text("Choose up to ${maximum.label}.")
    else if (choice == null) Text("Choose between one second and four weeks.")
    else TextButton(onClick = { select(ChatTimerChoice(choice)) }, enabled = !saving) { Text("Set to ${choice.label}") }
}

@Composable
internal fun PinnedChatMessages(messages: List<MessengerMessage>, scroll: (Int) -> Unit) {
    val pins = remember(messages) { messages.withIndex().filter { it.value.messagePinned }.sortedBy { it.value.pinOrder } }
    if (pins.isEmpty()) return
    var index by remember(pins) { mutableStateOf(0) }
    val current = pins[index]
    Row(Modifier.fillMaxWidth()) {
        TextButton(modifier = Modifier.weight(1f), onClick = { scroll(current.index) }) {
            Text(if (LocalHoldToRead.current) "Pinned message" else "Pinned · " + replySummary(current.value), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (pins.size > 1) TextButton(onClick = { index = (index + 1) % pins.size }) {
            Text("${index + 1} of ${pins.size} ›")
        }
    }
}

@Composable
internal fun PinHistoryDialog(state: MessengerState, actions: MessengerChatActions, close: () -> Unit, scroll: (Int) -> Unit) {
    var more by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(false) }
    val pins = state.messages.withIndex().filter { it.value.messagePinned }.sortedBy { it.value.pinOrder }
    AlertDialog(onDismissRequest = close, title = { Text("Pinned messages") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (pins.isEmpty()) Text("No pins in the loaded history.")
            for ((index, message) in pins) {
                TextButton(onClick = { scroll(index) }) {
                    Text(if (LocalHoldToRead.current) "Pinned message" else replySummary(message), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (more) TextButton(enabled = !loading && !state.busy, onClick = {
                loading = true
                actions.earlier { available -> more = available; loading = false }
            }) { Text(if (loading) "Loading…" else "Look for pins in earlier messages") }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Close") } })
}
