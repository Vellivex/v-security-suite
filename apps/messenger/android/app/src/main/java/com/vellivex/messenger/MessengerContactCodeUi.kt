package com.vellivex.messenger

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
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

// A fully aligned QR can confuse the perspective detector. Retry its module
// grid only when detection fails. Contact and link validation remain separate.
internal fun readContactQrImage(image: BinaryBitmap, maxLength: Int): String? {
    require(maxLength in 1..448)
    val result = try {
        QRCodeReader().decode(image)
    } catch (_: com.google.zxing.ReaderException) {
        QRCodeReader().decode(image, mapOf(DecodeHintType.PURE_BARCODE to true))
    }
    return result.text?.takeIf { it.length <= maxLength }
}

internal fun readContactQr(bitmap: Bitmap): String? = readContactQr(bitmap, 128)

internal fun readContactQr(bitmap: Bitmap, maxLength: Int): String? {
    require(maxLength in 1..448)
    val w = bitmap.width
    val h = bitmap.height
    require(w in 1..1920 && h in 1..1920)
    val pixels = IntArray(w * h)
    return try {
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val luminance = RGBLuminanceSource(w, h, pixels)
        try {
            val image = BinaryBitmap(HybridBinarizer(luminance))
            readContactQrImage(image, maxLength)
        } finally { luminance.matrix.fill(0) }
    } catch (_: com.google.zxing.ReaderException) {
        null
    } finally { pixels.fill(0) }
}

@Composable
internal fun ContactCodeDialog(account: String, room: MessengerRoom, repository: MatrixRepository, close: () -> Unit) {
    val peer = room.peerId ?: return
    // Never carry a scan, highlighted line or confirmation across an identity change.
    key(repository, account, room.id, peer, room.contactKeyRevision, room.contactKeyChanged, room.peerVerified, room.firstContact) {
        ContactCodeSession(account, room, peer, repository, close)
    }
}

@Composable
private fun ContactCodeSession(account: String, room: MessengerRoom, peer: String,
    repository: MatrixRepository, close: () -> Unit) {
    var current by remember { mutableStateOf<MessengerContactCode?>(null) }
    var revisited by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(true) }
    var confirming by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<ContactCodeResult?>(null) }
    var afterMismatch by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    // The local account key can change without changing the peer revision. A new
    // warning must invalidate an earlier scan and its confirmation, even if the
    // same code later returns. Retry only when the user asks for a fresh check.
    val checkedState = remember(attempt) { room.contactComparison }
    var invalidated by remember(attempt) { mutableStateOf(false) }
    val newWarning = room.contactComparison.invalidatesContactReview(checkedState)
    LaunchedEffect(newWarning) {
        if (newWarning) {
            invalidated = true
            confirming = false
            scanning = false
        }
    }
    LaunchedEffect(attempt) {
        working = true
        current = null
        status = null
        confirming = false
        val review = repository.reviewContactCode(account, room.id, peer)
        current = review?.code
        revisited = review?.revisited == true
        working = false
    }
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose {
            // A camera permission prompt can pause the activity. In every other
            // case clear partial line reviews as well as scans and confirmations.
            if (!scanning || status != null || working || confirming) close()
        }
    }
    // A permission prompt can pause the activity. After leaving the app, require
    // a fresh comparison and another explicit request before reopening the camera.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { close() }
    // Do not let a stale result linger on an unattended screen.
    LaunchedEffect(current, status) {
        if (current != null) {
            delay(90_000)
            close()
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = MaterialTheme.shapes.large) {
            val code = current?.takeUnless { invalidated || newWarning }
            if (scanning && code != null) {
                fun compare(captured: String?, frame: MessengerMediaDraft?) {
                    if (working || !scanning || current !== code) {
                        frame?.bytes?.fill(0)
                        return
                    }
                    working = true
                    scanning = false
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        val value = if (frame == null) captured else try {
                            withContext(Dispatchers.Default) {
                                try {
                                    val picture = editorBitmap(frame.bytes)
                                    try { readContactQr(picture) } finally { picture.recycle() }
                                } catch (_: RuntimeException) { null }
                                catch (_: java.io.IOException) { null }
                            }
                        } finally { frame.bytes.fill(0) }
                        // Compare locally against a fresh reading of both identities.
                        // Neither a camera frame nor its decoded value is sent to the service.
                        status = code.check(value, repository.contactCode(account, room.id, peer))
                        if (status == ContactCodeResult.Mismatch) afterMismatch = true
                        if (status == ContactCodeResult.Stale) current = null
                        working = false
                    }
                }
                MessengerCamera(
                    onCapture = { compare(null, it) },
                    scanOnly = true,
                    onContactQr = { compare(it, null) },
                    cancel = { scanning = false },
                )
            } else key(working, code, status, confirming) {
                Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Contact security code", style = MaterialTheme.typography.titleLarge)
                    Row(Modifier.fillMaxWidth().vxContours().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        VxAvatar(peer, peer, 36.dp)
                        Text(peer, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    }
                    if (working) {
                        CircularProgressIndicator(Modifier.size(30.dp))
                        Text("Checking both keys…")
                    } else if (code != null) {
                        ContactCodeReview(room, code, status, confirming, revisited = revisited, afterMismatch = afterMismatch,
                            scan = {
                                // A cancelled rescan cannot erase a mismatch or revive an old match.
                                if (status == ContactCodeResult.Match) status = null
                                scanning = true
                            },
                            retry = { attempt++ }, confirm = { confirming = it }, save = {
                                if (!working && !invalidated && !newWarning && current === code && confirming &&
                                    room.canReviewComparison(status)) {
                                    working = true
                                    scope.launch {
                                        if (repository.rememberContactComparison(account, room.id, peer, code,
                                                acceptReturn = revisited)) close()
                                        else {
                                            current = null
                                            status = ContactCodeResult.Stale
                                            confirming = false
                                            working = false
                                        }
                                    }
                                }
                            })
                    } else {
                        Text(when {
                            room.contactComparison == ContactComparison.Disagreement ->
                                "The phone and service reported different keys. Reconnect and check again before comparing in person."
                            invalidated || newWarning || status == ContactCodeResult.Stale ->
                                "The keys changed or could not be checked. Compare both phones again."
                            else -> "Both keys are required. Check the connection and try again."
                        }, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics {
                            liveRegion = LiveRegionMode.Polite
                        })
                        Button(onClick = { attempt++ }) { Text("Check again") }
                    }
                    TextButton(onClick = close) { Text("Close") }
                }
            }
        }
    }
}

@Composable
internal fun ContactCodeReview(room: MessengerRoom, code: MessengerContactCode, status: ContactCodeResult?,
    confirming: Boolean, scan: () -> Unit, retry: () -> Unit, confirm: (Boolean) -> Unit, save: () -> Unit,
    revisited: Boolean = false, afterMismatch: Boolean = false) {
    var lines by remember(code, status) { mutableStateOf(false) }
    val canSave = room.canReviewComparison(status)
    val prompt = room.comparisonPrompt(revisited, afterMismatch)
    val warning = when (room.contactComparison) {
        ContactComparison.Changed -> "This phone detected a code change. Compare again in person, even if the previous code has returned."
        ContactComparison.Disagreement -> "This phone and the service reported different keys. Compare again in person before saving, even if the previous code has returned."
        ContactComparison.Unavailable -> "The previous key check is unavailable. Sending and calls stay paused until the check succeeds."
        else -> when {
            room.contactKeyChanged -> "This contact’s key changed. Ask them about it in person before comparing the new code."
            afterMismatch && status != ContactCodeResult.Mismatch ->
                "The codes differed earlier. Check the account on both phones and compare again in person."
            else -> null
        }
    }
    if (revisited) Text("An older security code has returned. Either account may have reverted to an earlier key. Confirm the change in person before saving.",
        color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
    else if (warning != null) Text(warning, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    if (room.contactKeyChanged && !room.contactComparison.requiresCheck)
        Text("Use Verify contact in this chat to confirm the new key after comparing both phones.",
            style = MaterialTheme.typography.bodyMedium)
    if (warning == null && !revisited && (status == null || status == ContactCodeResult.Match)) {
        if (room.contactComparison == ContactComparison.Same)
            Text("Matches the comparison saved on this phone.", color = VxBlue, style = MaterialTheme.typography.titleSmall)
        else if (room.firstContact && room.peerVerified && !room.contactKeyChanged)
            Text("Encryption started automatically. Compare this code in person or through a trusted channel to confirm who you’re talking to.",
                color = VxBlue, style = MaterialTheme.typography.bodyMedium)
        else if (room.automaticContactCheck && room.peerVerified && !room.contactKeyChanged)
            Text("This phone checks verified keys locally. You haven’t saved a comparison.", color = VxBlue,
                style = MaterialTheme.typography.bodyMedium)
        if (room.firstContact && room.peerVerified)
            Text("To confirm this person’s identity, choose Verify contact in the chat menu.",
                style = MaterialTheme.typography.bodyMedium)
        if (!room.peerVerified)
            Text("Use Verify contact, or compare and save this exact pair of codes through a trusted channel. A saved match can satisfy Require verified contacts. Device and key warnings still pause sending.",
                color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
    }
    val message = when (status) {
        ContactCodeResult.Match -> if (room.contactComparison == ContactComparison.Unavailable) null
            else "The displayed codes match. This check uses the keys known to each phone."
        ContactCodeResult.Own -> "That’s your own code. Scan the other phone."
        ContactCodeResult.Mismatch -> "The codes differ. Stop and check that both phones have the right conversation open before trying again."
        ContactCodeResult.Invalid -> "No contact code found. Open this same screen on the other phone and try again."
        ContactCodeResult.Stale -> "The keys changed or could not be checked. Compare both phones again."
        null -> null
    }
    if (message != null) {
        val match = status == ContactCodeResult.Match
        Surface(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            color = if (match) VxBlue.copy(alpha = .14f) else VxCoral.copy(alpha = .12f),
            shape = RoundedCornerShape(16.dp)) {
            Text(message, modifier = Modifier.padding(12.dp), fontWeight = FontWeight.SemiBold,
                color = if (match) VxBlue else MaterialTheme.colorScheme.error)
        }
    }
    if (confirming && canSave) {
        var acknowledged by remember(code, room.id, room.peerId, room.contactKeyRevision, room.contactComparison,
            room.contactKeyChanged, room.firstContact, room.peerVerified, status, prompt, afterMismatch) {
            mutableStateOf(false)
        }
        if (prompt != null) FilterChip(selected = acknowledged, onClick = { acknowledged = !acknowledged },
            label = { Text(prompt.label) })
        Text("Save only if the codes match. This phone will keep the comparison until sign-out and ask the server for both public keys when you open this chat online, start a call or answer one. If the check fails, sending and calls pause. A changed key or conflicting result requires a new comparison even if the old code returns.",
            style = MaterialTheme.typography.bodyMedium)
        Text("Up to eight earlier code fingerprints stay encrypted on this phone until sign-out.",
            style = MaterialTheme.typography.bodySmall)
        Button(onClick = { if (prompt == null || acknowledged) save() },
            enabled = prompt == null || acknowledged, modifier = Modifier.fillMaxWidth()) {
            Text("Codes match, remember on this phone")
        }
        TextButton(onClick = { confirm(false) }) { Text("Cancel") }
        return
    }
    if (status == ContactCodeResult.Match && canSave)
        Button(onClick = { confirm(true) }, modifier = Modifier.fillMaxWidth()) { Text("Save this comparison") }
    if (status == null) Text("Open this conversation on both phones. Show or scan the QR code in person, or compare all four lines" +
        if (warning == null && !revisited) " over a trusted channel." else " in person.", style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = !lines, onClick = { lines = false }, label = { Text("QR code") })
        FilterChip(selected = lines, onClick = { lines = true }, label = { Text("Compare lines") })
    }
    if (lines) {
        var inspected by remember(code, room.id, room.peerId, room.contactKeyRevision, room.contactComparison,
            room.contactKeyChanged, room.firstContact, room.peerVerified, status, prompt) { mutableStateOf(emptySet<Int>()) }
        ContactCodeLines(code, inspected) { inspected = inspected + it }
        if (canSave && status == null) {
            Text("Opened ${inspected.size} of 4 lines", style = MaterialTheme.typography.labelMedium)
            Button(onClick = { if (inspected.inspectedEveryContactLine()) confirm(true) },
                enabled = inspected.inspectedEveryContactLine(), modifier = Modifier.fillMaxWidth()) {
                Text("I compared all four lines")
            }
        }
    } else {
        val bitmap = remember(code) { renderContactCode(code.qr).asImageBitmap() }
        Image(bitmap, "Show this contact code in person", Modifier.size(216.dp))
        Button(onClick = scan, modifier = Modifier.fillMaxWidth()) { Text("Scan their code") }
    }
    Text("Only save a match you checked outside this chat. It can allow sending but does not mark the account as verified by the Matrix SDK.",
        style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = retry) { Text("Check again") }
}

@Composable
private fun ContactCodeLines(code: MessengerContactCode, inspected: Set<Int>, inspect: (Int) -> Unit) {
    var focus by remember(code) { mutableIntStateOf(-1) }
    Text("Tap each line to enlarge it. Compare every group of four characters.", style = MaterialTheme.typography.bodySmall)
    for ((index, line) in code.display.lines().withIndex()) {
        val enlarged = index == focus
        Surface(onClick = {
            inspect(index)
            focus = if (enlarged) -1 else index
        }, modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp), color = if (enlarged) VxBlue else VxRaised,
            contentColor = if (enlarged) VxInk else VxWhite) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Line ${index + 1}", style = MaterialTheme.typography.labelSmall,
                        color = if (enlarged) VxInk else VxSky)
                    if (index in inspected) Text("Opened", style = MaterialTheme.typography.labelSmall)
                }
                // Keep each four-character block together at narrow widths and larger accessibility scales.
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (block in line.split(' ')) Text(block, fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold, fontSize = if (enlarged) 24.sp else 16.sp,
                        lineHeight = if (enlarged) 32.sp else 22.sp)
                }
            }
        }
    }
}
