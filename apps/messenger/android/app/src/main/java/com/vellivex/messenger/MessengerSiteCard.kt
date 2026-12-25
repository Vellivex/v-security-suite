package com.vellivex.messenger

import android.content.Intent
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.net.URI
import java.util.Locale

// A remote thumbnail or title request can disclose message contents, IP addresses
// and read times. The card shows the actual destination from the encrypted text.
internal fun localSiteUri(text: String): URI? {
    if (text.length > 4096 || text.contains("||") || text.any { Character.getType(it) == Character.FORMAT.toInt() }) return null
    if (!text.contains("https://", ignoreCase = true)) return null
    val url = text.split(Regex("\\s+")).firstOrNull { it.startsWith("https://", ignoreCase = true) } ?: return null
    if (url.length > 2048 || url.any { it.code !in 33..126 || it == '\\' }) return null
    val uri = try { URI(url) } catch (_: Exception) { return null }
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    if (uri.userInfo != null || uri.rawAuthority?.lowercase(Locale.ROOT) != host || uri.port != -1 || host.length > 253) return null
    val labels = host.split('.')
    if (labels.size < 2 || labels.any { it.startsWith("xn--") || it.length !in 1..63 } ||
        !labels.last().matches(Regex("[a-z]{2,63}")) || labels.last() in setOf("local", "localhost", "internal")) return null
    return uri
}

@Composable
internal fun MessengerSiteCard(text: String, card: SitePreview? = null) {
    if (maximumChosen()) return
    val uri = remember(text) { localSiteUri(text) } ?: return
    val context = LocalContext.current
    var confirm by remember(uri) { mutableStateOf(false) }
    var unavailable by remember(uri) { mutableStateOf(false) }
    OutlinedCard(modifier = Modifier.fillMaxWidth(), onClick = { confirm = true }) {
        Column(Modifier.padding(10.dp)) {
            Text(uri.host, style = MaterialTheme.typography.titleSmall)
            if (card?.validFor(text) == true) {
                Text("Sender’s preview", style = MaterialTheme.typography.labelSmall)
                Text(card.title, maxLines = 2)
                if (card.description.isNotEmpty()) Text(card.description, maxLines = 4, style = MaterialTheme.typography.bodySmall)
            }
            Text(if (unavailable) "No app could open this link." else "HTTPS · Previewed offline", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Open ${uri.host}?") },
        text = { Text("${uri.toASCIIString()}\n\nThe link will leave Messenger. The receiving app sees the full URL and the site can see your network address.", Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = {
            confirm = false
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri.toASCIIString())).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: RuntimeException) { unavailable = true }
        }) { Text("Open link") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
}

internal const val SITE_PREVIEW_FIELD = "com.vellivex.site_preview.v1"

// Bind descriptive text to the literal first destination. A sender cannot replace
// the opener, URL or prominent domain with a title or an image.
@ConsistentCopyVisibility
data class SitePreview internal constructor(val url: String, val title: String, val description: String) {
    override fun toString() = "SitePreview()"
    internal fun validFor(text: String): Boolean = url == localSiteUri(text)?.toASCIIString() &&
        validPreviewLine(title, 112) && (description.isEmpty() || validPreviewLine(description, 240))

    internal fun encode(text: String): org.json.JSONObject {
        require(validFor(text))
        return org.json.JSONObject().put("url", url).put("title", title).put("description", description)
    }
}

internal fun validPreviewLine(line: String, limit: Int): Boolean =
    line.length in 1..limit && line == line.trim() && !line.contains("||") &&
        line.none { it.isISOControl() || it in "\u2028\u2029" || Character.getType(it) == Character.FORMAT.toInt() } &&
        line.encodeToByteArray().decodeToString() == line

internal fun readSitePreview(content: org.json.JSONObject?, text: String): SitePreview? {
    val item = content?.optJSONObject(SITE_PREVIEW_FIELD) ?: return null
    if (content.opt("msgtype") != "m.text" || content.opt("body") != text || item.length() != 3 ||
        content.keys().asSequence().any { it !in setOf("msgtype","body","m.mentions",SITE_PREVIEW_FIELD) }) return null
    return SitePreview(item.opt("url") as? String ?: return null, item.opt("title") as? String ?: return null,
        item.opt("description") as? String ?: return null).takeIf { it.validFor(text) }
}

internal fun suggestedSiteTitle(uri: URI, browserTitle: String?): String {
    val shared = browserTitle?.trim()?.takeIf { validPreviewLine(it, 112) && !it.contains("://") }
    if (shared != null) return shared
    val slug = uri.rawPath.orEmpty().trimEnd('/').substringAfterLast('/').substringBeforeLast('.')
    val words = slug.replace(Regex("[-_]+"), " ").trim()
    // Never copy opaque tokens, the query or the fragment into a generated caption.
    return if (words.length in 3..80 && ' ' in words && words.all { it.isLetter() || it == ' ' })
        words.replaceFirstChar { it.uppercaseChar() } else uri.host
}

@Composable
internal fun PreviewComposer(uri: URI, browserTitle: String?, selection: SitePreview?, choose: (SitePreview?) -> Unit) {
    var editing by remember(uri) { mutableStateOf(false) }
    if (selection == null) {
        TextButton(onClick = { editing = true }) { Text("Add link preview · ${uri.host}", maxLines = 1) }
    } else {
        androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            OutlinedCard(onClick = { editing = true }, modifier = Modifier.weight(1f)) {
                Column(Modifier.padding(8.dp)) {
                    Text(uri.host, maxLines = 1, style = MaterialTheme.typography.labelLarge)
                    Text(selection.title, maxLines = 1)
                }
            }
            TextButton(onClick = { choose(null) }) { Text("Remove preview") }
        }
    }
    if (editing) {
        var title by remember(uri, selection) { mutableStateOf(selection?.title ?: suggestedSiteTitle(uri, browserTitle)) }
        var note by remember(uri, selection) { mutableStateOf(selection?.description.orEmpty()) }
        val card = SitePreview(uri.toASCIIString(), title.trim(), note.trim())
        AlertDialog(onDismissRequest = { editing = false }, title = { Text("Link preview") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(uri.host, style = MaterialTheme.typography.titleMedium)
                Text("Check the title before sharing. The recipient will see it as your description. Messenger never contacts the site to build a preview.")
                OutlinedTextField(title, { if (it.length <= 112) title = it }, label = { Text("Title") }, singleLine = true)
                OutlinedTextField(note, { if (it.length <= 240) note = it }, label = { Text("Description (optional)") }, singleLine = true)
                if (selection == null && browserTitle != null && suggestedSiteTitle(uri, browserTitle) == browserTitle.trim())
                    Text("The title came from the sharing app.", style = MaterialTheme.typography.bodySmall)
            } },
            confirmButton = { TextButton(enabled = card.validFor(uri.toASCIIString()), onClick = {
                choose(card); editing = false
            }) { Text("Use preview") } },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Cancel") } })
    }
}
