package com.vellivex.messenger

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun renderContactCode(value: String): Bitmap {
    val bits = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 512, 512)
    return Bitmap.createBitmap(IntArray(bits.width * bits.height) { i ->
        if (bits[i % bits.width, i / bits.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }, bits.width, bits.height, Bitmap.Config.ARGB_8888)
}

internal fun readContactQr(bitmap: Bitmap): String? {
    val w = bitmap.width
    val h = bitmap.height
    require(w in 1..1920 && h in 1..1920)
    val pixels = IntArray(w * h)
    return try {
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val luminance = RGBLuminanceSource(w, h, pixels)
        try {
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(luminance))).text?.takeIf { it.length <= 128 }
        } finally { luminance.matrix.fill(0) }
    } catch (_: com.google.zxing.ReaderException) {
        null
    } finally { pixels.fill(0) }
}

@Composable
internal fun ContactCodeDialog(account: String, room: MessengerRoom, repository: MatrixRepository, close: () -> Unit) {
    val peer = room.peerId ?: return
    var current by remember { mutableStateOf<MessengerContactCode?>(null) }
    var working by remember { mutableStateOf(true) }
    var confirming by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<ContactCodeResult?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(attempt) {
        working = true
        status = null
        confirming = false
        current = repository.contactCode(account, room.id, peer)
        working = false
    }
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose {
            // Keep Android's camera permission prompt usable, but never carry a result through a lock.
            if (status != null || working || confirming) close()
        }
    }
    // Do not let a stale result linger on an unattended screen.
    LaunchedEffect(current, status) {
        if (current != null) {
            delay(90_000)
            close()
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = MaterialTheme.shapes.large) {
            val code = current
            if (scanning && code != null) {
                MessengerCamera(onCapture = { frame ->
                    working = true
                    scanning = false
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        val captured = try {
                            withContext(Dispatchers.Default) {
                                try {
                                    val picture = editorBitmap(frame.bytes)
                                    try { readContactQr(picture) } finally { picture.recycle() }
                                } catch (_: IllegalArgumentException) { null }
                                catch (_: java.io.IOException) { null }
                            }
                        } finally { frame.bytes.fill(0) }
                        status = code.check(captured, repository.contactCode(account, room.id, peer))
                        if (status == ContactCodeResult.Stale) current = null
                        working = false
                    }
                }, scanOnly = true, cancel = { scanning = false })
            } else Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Contact security code", style = MaterialTheme.typography.titleLarge)
                Text(peer, style = MaterialTheme.typography.bodySmall)
                if (working) Text("Checking both keys…")
                else if (code != null) {
                    when (room.contactComparison) {
                        ContactComparison.Changed -> Text("This phone detected a code change. Compare again in person, even if the previous code has returned.",
                            color = MaterialTheme.colorScheme.error)
                        ContactComparison.Disagreement -> Text("This phone and the service reported different keys. Compare again in person before saving, even if the previous code has returned.",
                            color = MaterialTheme.colorScheme.error)
                        ContactComparison.Same -> Text("Matches the comparison saved on this phone.")
                        else -> Unit
                    }
                    val bitmap = remember(code) { renderContactCode(code.qr).asImageBitmap() }
                    Image(bitmap, "Show this contact code in person", Modifier.size(216.dp))
                    Text(code.display, fontFamily = FontFamily.Monospace, fontSize = 15.sp, lineHeight = 21.sp)
                    Text(when (status) {
                        ContactCodeResult.Match -> "The displayed codes match. This check uses the keys known to each phone."
                        ContactCodeResult.Own -> "That’s your own code. Scan the other phone."
                        ContactCodeResult.Mismatch -> "The codes differ. Stop and check the contact in person before continuing."
                        ContactCodeResult.Invalid -> "No contact code found. Open this same screen on the other phone and try again."
                        else -> "Scan the code on the other phone in person, or compare all four lines over a trusted channel."
                    }, fontWeight = FontWeight.SemiBold,
                        color = if (status == ContactCodeResult.Mismatch) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface)
                    Text("This compares the two account keys. It never changes who you trust. Use Verify contact to approve a new identity.",
                        style = MaterialTheme.typography.bodySmall)
                    if (!confirming) {
                        Button(onClick = { scanning = true; status = null }) { Text("Scan their code") }
                        if (room.contactComparison != ContactComparison.Same &&
                            (status == null || status == ContactCodeResult.Match)) {
                            TextButton(onClick = { confirming = true }) {
                                Text(if (status == ContactCodeResult.Match) "Save this comparison" else "I compared all four lines")
                            }
                        }
                        TextButton(onClick = { attempt++ }) { Text("Check again") }
                    } else {
                        Text("Save only if the codes match. This phone will keep the comparison until sign-out and ask the server for both public keys when you open this chat online, start a call or answer one. If the check fails, sending and calls pause. A changed key or conflicting result requires a new comparison even if the old code returns.",
                            style = MaterialTheme.typography.bodySmall)
                        Button(onClick = {
                            working = true
                            scope.launch {
                                if (repository.rememberContactComparison(account, room.id, peer, code)) close()
                                else {
                                    current = null
                                    status = ContactCodeResult.Stale
                                    confirming = false
                                    working = false
                                }
                            }
                        }) { Text("Codes match, remember on this phone") }
                        TextButton(onClick = { confirming = false }) { Text("Cancel") }
                    }
                } else {
                    Text(if (status == ContactCodeResult.Stale) "The keys changed or could not be checked. Compare both phones again."
                        else if (room.contactComparison == ContactComparison.Disagreement)
                            "The phone and service reported different keys. Reconnect and check again before comparing in person."
                        else "Both keys are required. Check the connection and try again.")
                    Button(onClick = { attempt++ }) { Text("Check again") }
                }
                TextButton(onClick = close) { Text("Close") }
            }
        }
    }
}
