package com.vellivex.messenger

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val alphaUpdateChannel: Boolean
    get() = allowAlphaUpdates(BuildConfig.APPLICATION_ID, BuildConfig.DEBUG)

internal class UpdateCheck {
    var latest by mutableStateOf<MessengerUpdate?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    var installationMatched by mutableStateOf(false)
        private set

    suspend fun check(context: Context): MessengerUpdate? {
        if (checking || !alphaUpdateChannel) return null
        checking = true
        failed = false
        latest = null
        installationMatched = false
        try {
            val (release, matched) = withContext(Dispatchers.IO) {
                val offer = readMessengerReleases()
                offer to rememberVerifiedRelease(context.noBackupFilesDir, BuildConfig.VERSION_CODE,
                    java.io.File(context.applicationInfo.sourceDir), offer)
            }
            latest = release
            installationMatched = matched
            return latest?.takeIf { it.number > BuildConfig.VERSION_CODE }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
            return null
        } finally { checking = false }
    }
}

@Composable
internal fun rememberUpdateCheck(owner: String?, visible: Boolean, prefs: MessengerAlertPreferences,
    messages: SnackbarHostState, openProfile: () -> Unit): UpdateCheck {
    val context = LocalContext.current.applicationContext
    val check = remember(owner) { UpdateCheck() }
    val revision by prefs.revision.collectAsStateWithLifecycle()
    val auto = remember(revision) { prefs.checkUpdates }
    LaunchedEffect(check, visible, auto) {
        if (!alphaUpdateChannel || !auto || owner == null || !visible || check.checking) return@LaunchedEffect
        val allowed = withContext(Dispatchers.IO) { prefs.reserveUpdateCheck(System.currentTimeMillis()) }
        if (!allowed || !prefs.checkUpdates) return@LaunchedEffect
        val offer = check.check(context) ?: return@LaunchedEffect
        if (prefs.checkUpdates && messages.showSnackbar("Messenger Alpha ${offer.number} is available", "Review",
            duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) openProfile()
    }
    return check
}

private fun Context.browseUpdate(url: String) = try {
    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
    true
} catch (_: Exception) { false }

@Composable
internal fun MessengerUpdateCard(check: UpdateCheck) {
    if (!alphaUpdateChannel) return
    val context = LocalContext.current
    val prefs = (context.applicationContext as MessengerApplication).alertPreferences
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    val revision by prefs.revision.collectAsStateWithLifecycle()
    val auto = remember(revision) { prefs.checkUpdates }
    Surface(color = VxPanel, shape = RoundedCornerShape(22.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("App updates", fontWeight = FontWeight.SemiBold)
            Text("Installed  ·  Alpha ${BuildConfig.VERSION_CODE}", color = VxBlue)
            MessengerAlertSwitch("Check daily when I open Messenger", auto, !check.checking) { on ->
                scope.launch {
                    error = if (withContext(Dispatchers.IO) { prefs.setCheckUpdates(on) }) null
                        else "Couldn’t save your preference."
                }
            }
            Text("Checks contact GitHub, which sees your IP address. No Messenger account or chat details are sent.",
                color = VxMuted, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { scope.launch { error = null; check.check(context) } }, enabled = !check.checking) {
                Text(if (check.checking) "Checking…" else "Check for updates")
            }
            if (check.failed) Text("Couldn’t verify the update or installed file. Only locked GitHub releases qualify. Keep the app installed and check again later.", color = VxCoral)
            if (check.installationMatched) Text("Installed file matches the locked release.", color = VxBlue)
            check.latest?.let { offer ->
                if (offer.number <= BuildConfig.VERSION_CODE) Text("No newer test update found.")
                else {
                    Text("Alpha ${offer.number}  ·  ${offer.bytes / 1_000_000} MB", color = VxBlue,
                        style = MaterialTheme.typography.titleLarge)
                    Text("Keep your backup and key. Open the download and choose Update. Stop if Android asks you to uninstall.")
                    TextButton(onClick = {
                        if (!context.browseUpdate(offer.notes)) error = "No browser could open GitHub."
                    }) { Text("Read release notes") }
                    Button(onClick = {
                        if (!context.browseUpdate(offer.url)) error = "No browser could open the download."
                    }) { Text("Download Alpha ${offer.number}") }
                    SelectionContainer { Text("SHA-256  " + offer.digest.chunked(16).joinToString(" "),
                        color = VxMuted, style = MaterialTheme.typography.bodySmall) }
                }
            }
            error?.let { Text(it, color = VxCoral) }
        }
    }
}
