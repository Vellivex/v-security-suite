package com.vellivex.messenger

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

internal fun nearbyPermissions(sdk: Int): Array<String> =
    if (sdk >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
    else arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)

@Composable
internal fun MessengerNearbyScreen(onClose: () -> Unit, setupLock: () -> Unit, relayRevision: Int) {
    val app = LocalContext.current.applicationContext
    val controller = remember(app) { MessengerNearbyDirect(app) }
    var draft by remember { mutableStateOf("") }
    var permissionDenied by remember { mutableStateOf(false) }
    val required = remember { nearbyPermissions(Build.VERSION.SDK_INT) }
    fun hasRadioPermission() = required.all {
        ContextCompat.checkSelfPermission(app, it) == PackageManager.PERMISSION_GRANTED
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionDenied = !hasRadioPermission()
        if (!permissionDenied) controller.start()
    }
    val leave = { draft = ""; controller.stop(); onClose() }
    BackHandler { leave() }
    DisposableEffect(controller) { onDispose { controller.dispose() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { draft = ""; controller.stop() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = leave) { Text("Close nearby text") }
        Text("Nearby text", style = MaterialTheme.typography.headlineMedium)
        Text("Keep Nearby open on both phones to exchange text over Wi-Fi Direct. Leaving this screen, switching apps or locking the phone ends the session and clears its queued texts.")
        Text("Nearby messages stay in this session. They do not appear in your account’s chats.")
        Text(controller.status)
        if (!controller.started) {
            if (permissionDenied) Text("Allow nearby access in Android settings or try again. On Android 12 and earlier, choose precise location for Wi-Fi Direct discovery.")
            Button(onClick = {
                if (hasRadioPermission()) controller.start()
                else permission.launch(required)
            }) { Text("Start nearby text") }
        } else {
            if (controller.mine.isNotEmpty()) {
                Text("This phone’s fingerprint")
                NearbyFingerprint(controller.mine)
                if (controller.peer == null) {
                    OutlinedButton(onClick = controller::scan) { Text("Search for phones") }
                    for (device in controller.devices) {
                        OutlinedButton(onClick = { controller.connect(device) }) { Text("Connect to " + device.name.ifBlank { "nearby phone" }) }
                    }
                    if (controller.devices.isNotEmpty()) Text("Android device names are unverified. Choose your companion’s phone, then compare fingerprints.")
                }
            }
            controller.peer?.let { peer ->
                Text("Connected phone’s fingerprint")
                NearbyFingerprint(peer)
                if (!controller.verified) {
                    Text("Compare all eight groups with ‘This phone’s fingerprint’ on the other screen. Ask the other person to check yours. If either differs, leave this session.")
                    Button(onClick = { controller.approve(peer) }) { Text("I checked the full fingerprint") }
                }
            }
        }
        MessengerRelayPanel(controller, setupLock, relayRevision)
        if (controller.started) {
            if (controller.verified) {
                if (controller.peer == null) Text("Only the same open session can receive queued messages. If the other person closes Nearby text, start a new session together.")
                for (message in controller.messages) {
                    val speaker = when {
                        !message.outgoing -> "Other phone"
                        message.received -> "You · Received on other phone"
                        else -> "You · Queued, receipt pending"
                    }
                    Text(speaker, style = MaterialTheme.typography.labelMedium)
                    HeldMessage(message.text) { Text(message.text) }
                }
                OutlinedTextField(value = draft, onValueChange = { if (it.length <= nearbyTextLimit) draft = it },
                    modifier = Modifier.fillMaxWidth(), label = { Text("Nearby message") }, maxLines = 4)
                Button(enabled = draft.isNotBlank() && draft.toByteArray(Charsets.UTF_8).size <= nearbyTextLimit,
                    onClick = { if (controller.send(draft)) draft = "" }) { Text(if (controller.connected) "Send nearby" else "Queue nearby") }
            }
            TextButton(onClick = { draft = ""; controller.stop() }) { Text("End nearby session") }
        }
    }
}

@Composable
private fun NearbyFingerprint(value: String) {
    PrivateClipboardProvider {
        SelectionContainer { Text(value.chunked(8).joinToString("  "), fontFamily = FontFamily.Monospace) }
    }
}
