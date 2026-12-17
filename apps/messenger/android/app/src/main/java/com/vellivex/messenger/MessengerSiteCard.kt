package com.vellivex.messenger

import android.content.Intent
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
internal fun MessengerSiteCard(text: String) {
    val uri = remember(text) { localSiteUri(text) } ?: return
    val context = LocalContext.current
    var confirm by remember(uri) { mutableStateOf(false) }
    var unavailable by remember(uri) { mutableStateOf(false) }
    OutlinedCard(modifier = Modifier.fillMaxWidth(), onClick = { confirm = true }) {
        Column(Modifier.padding(10.dp)) {
            Text(uri.host, style = MaterialTheme.typography.titleSmall)
            Text(if (unavailable) "No app could open this link." else "HTTPS · Previewed offline", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Open ${uri.host}?") },
        text = { Text("The link will leave Messenger. The receiving app sees the full URL and the site can see your network address.") },
        confirmButton = { TextButton(onClick = {
            confirm = false
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri.toASCIIString())).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: RuntimeException) { unavailable = true }
        }) { Text("Open link") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
}
