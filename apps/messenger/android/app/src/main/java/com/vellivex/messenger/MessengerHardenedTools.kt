package com.vellivex.messenger

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val TOOLS_ORIGIN = "https://www.vellivex.com"
@Composable
internal fun MessengerHardenedTools(userId: String, onClose: () -> Unit,
    onUsePackage: (String) -> Unit, initialPackage: String? = null) {
    val context = LocalContext.current
    val access = remember(context, userId) { MessengerHardenedAccess(context) }
    var until by remember(userId) { mutableStateOf<Long?>(null) }
    var subscription by remember(userId) { mutableStateOf<HardenedSubscriptionStatus?>(null) }
    var returningFromBilling by rememberSaveable(userId) { mutableStateOf(false) }
    var busy by remember(userId) { mutableStateOf(false) }
    var status by remember(userId) { mutableStateOf("") }
    var revision by remember(userId) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    var selected by remember(userId) { mutableStateOf<HardenedTool?>(null) }
    var showGuide by remember(userId) { mutableStateOf(false) }

    fun checkAccess() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val state = withContext(Dispatchers.IO) { access.refresh(userId) }
                subscription = state
                status = when (state.state) {
                    "active" -> ""
                    "available" -> "A Hardened subscription is available for this account."
                    "pending" -> if (state.checkoutOpen) "Checkout is open for this account."
                        else "Payment is pending. Check your subscription in the billing portal."
                    else -> "Hardened subscriptions are currently unavailable."
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                subscription = null
                status = "Couldn’t check access. Try again when connected."
            } finally { busy = false; revision++ }
        }
    }

    fun launchProvider(manage: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val url = withContext(Dispatchers.IO) {
                    if (manage) access.manageSubscription(userId) else access.checkout(userId)
                }
                check(openBrowser(context, url))
                returningFromBilling = true
                status = "Your subscription will be checked when you return."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status = "Couldn’t open the billing page. Check subscription access and try again." }
            finally { busy = false }
        }
    }

    LaunchedEffect(userId) {
        if (access.issuerConfigured) checkAccess()
    }
    LifecycleResumeEffect(userId) {
        if (returningFromBilling && !busy) {
            returningFromBilling = false
            checkAccess()
        }
        revision++
        onPauseOrDispose { }
    }
    LaunchedEffect(userId, revision) {
        do {
            val expiry = withContext(Dispatchers.IO) { access.validUntil(userId) }
            until = expiry
            if (expiry != null) {
                val remaining = expiry - System.currentTimeMillis() / 1000
                delay(remaining.coerceIn(1L, 60L) * 1000)
            }
        } while (expiry != null)
    }


    val vaultPackage = remember(initialPackage) { initialPackage?.takeIf { MessengerVVault.isChatPackage(it) } }
    var offeredVaultPackage by remember(userId, vaultPackage) { mutableStateOf(false) }
    val fileState = (androidx.activity.compose.LocalActivity.current as? MainActivity)?.toolFilePickers?.state
    val returnedFile = fileState?.result
    val tool = selected
    val currentAccess = until?.let { System.currentTimeMillis() / 1000 < it } == true
    LaunchedEffect(currentAccess) { if (!currentAccess) selected = null }
    LaunchedEffect(returnedFile, currentAccess) {
        if (currentAccess && returnedFile?.request?.owner == userId) selected = returnedFile.request.tool
    }
    LaunchedEffect(vaultPackage, currentAccess) {
        if (currentAccess && vaultPackage != null && !offeredVaultPackage) {
            offeredVaultPackage = true
            selected = HardenedTool.Vault
        }
    }
    if (showGuide) {
        AlertDialog(onDismissRequest = { showGuide = false }, title = { Text("Set up V Cipher on two phones") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Use Messenger to carry encrypted messages. Scan the setup QR on your other phone. Install the Vault’s offline files, disconnect that phone, and create your keys there. Exchange public contact cards and verify their fingerprints before sending a message.")
                VaultSetupLink()
            } }, confirmButton = { TextButton(onClick = { showGuide = false }) { Text("Back") } })
        return
    }
    if (currentAccess && tool != null) {
        val back = { fileState?.clear(); selected = null }
        BackHandler(onBack = back)
        when (tool) {
            HardenedTool.Guard -> MessengerGuardPanel(userId, back)
            HardenedTool.Vault, HardenedTool.Relay ->
                MessengerVaultRelayPanel(relay = tool == HardenedTool.Relay, onBack = back, onUsePackage = onUsePackage, initialPackage = vaultPackage)
            else -> key(userId, tool) { MessengerToolScreen(userId, tool, back) }
        }
        return
    }

    AlertDialog(onDismissRequest = onClose, title = { Text("Hardened tools") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val expiry = until
                if (expiry == null) {
                    Text("Hardened includes the Vellivex tools inside Messenger and a V Cipher relay for a separate offline phone. Everyday Messenger stays free.")
                    if (subscription?.state == "available") Text("£4.99 per month")
                    if (initialPackage != null && vaultPackage == null) {
                        Text("Show this received package to your separate V Cipher Vault to open it with the recipient’s keys.")
                        val received = remember(initialPackage) {
                            runCatching { MessengerCipherRelay.inspect(initialPackage) }.getOrNull()
                        }
                        if (received != null) RelayOutput(received, onUsePackage = null, canExport = { true })
                    }
                    VaultSetupLink()
                    TextButton(onClick = { showGuide = true }) {
                        Text("Open the two-phone guide")
                    }
                    if (!access.issuerConfigured) Text("Activation is unavailable in this build.")
                    else if (subscription?.state == "available" || subscription?.checkoutOpen == true) {
                        Button(onClick = { launchProvider(false) }, enabled = !busy) {
                            Text(if (subscription?.checkoutOpen == true) "Resume checkout" else "Subscribe · £4.99/month")
                        }
                    }
                    if (subscription?.canManage == true) {
                        TextButton(onClick = { launchProvider(true) }, enabled = !busy) { Text("Manage subscription") }
                    }
                } else {
                    if (subscription?.complimentary == true) Text("Hardened is included free with this account.")
                    Text("Offline access verified through " + DateTimeFormatter.ofPattern("d MMM yyyy")
                        .withZone(ZoneId.systemDefault()).format(Instant.ofEpochSecond(expiry)))
                    if (subscription?.canManage == true) {
                        TextButton(onClick = { launchProvider(true) }, enabled = !busy) { Text("Manage subscription") }
                    }
                    CipherRelayPanel(initialPackage?.takeIf { vaultPackage == null }, onUsePackage,
                        canUse = { until?.let { System.currentTimeMillis() / 1000 < it } == true })
                    HorizontalDivider()
                    Text("Tools in Messenger", style = MaterialTheme.typography.titleMedium)
                    Text("Online tools may ask for your Vellivex email code here. Keep V Cipher Vault keys on your separate offline phone.")
                    VaultSetupLink()
                    TextButton(onClick = { showGuide = true }) { Text("V Cipher · two-phone guide") }
                    for (entry in HardenedTool.entries) TextButton(onClick = {
                        if (until?.let { System.currentTimeMillis() / 1000 < it } == true) selected = entry
                    }) { Text(entry.title) }
                }
                if (access.issuerConfigured) OutlinedButton(onClick = ::checkAccess, enabled = !busy) {
                    Text(if (busy) "Checking…" else "Refresh Hardened access")
                }
                if (status.isNotEmpty()) Text(status)
            }
        }, confirmButton = { TextButton(onClick = onClose) { Text("Done") } })
}

@Composable
private fun VaultSetupLink() {
    var visible by remember { mutableStateOf(false) }
    TextButton(onClick = { visible = !visible }) {
        Text(if (visible) "Hide Vault setup QR" else "Show Vault setup QR for the other phone")
    }
    if (visible) {
        val url = "$TOOLS_ORIGIN/apps/cipher/vault"
        val image = remember { frameBitmap(url).asImageBitmap() }
        Image(image, "V Cipher Vault setup URL", Modifier.fillMaxWidth().height(180.dp))
        Text("Scan on the separate Vault phone during initial setup. Install its offline files, disconnect, then create or restore keys there.")
    }
}

private fun openBrowser(context: Context, url: String) = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
    true
} catch (_: android.content.ActivityNotFoundException) { false }

@Composable
private fun CipherRelayPanel(initialPackage: String?, onUsePackage: (String) -> Unit, canUse: () -> Boolean) {
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    var item by remember { mutableStateOf<MessengerCipherRelay.Package?>(null) }
    var collection by remember { mutableStateOf(MessengerCipherRelay.Collector()) }
    var notice by remember { mutableStateOf("") }
    var reading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun readTransfer(value: String) {
        if (!canUse()) return
        try {
            val text = value.trim()
            val received = if (text.startsWith("VCQR1|")) collection.add(text, SystemClock.elapsedRealtime())
                else MessengerCipherRelay.inspect(text)
            input = ""
            item = received
            notice = if (received == null) "Received ${collection.progress}." else {
                collection = MessengerCipherRelay.Collector()
                if (received.isCard) "Validated public contact card. Verify its fingerprint separately."
                else "Encrypted package validated. The recipient’s Vault checks the signature."
            }
        } catch (_: Exception) {
            item = null
            notice = "Invalid package or mismatched QR frames. Use Clear to start a fresh transfer."
        }
    }

    LaunchedEffect(initialPackage) { if (initialPackage != null) readTransfer(initialPackage) }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && canUse()) scope.launch {
            reading = true
            try {
                val decoded = withContext(Dispatchers.IO) { decodeFrameImage(context, uri) }
                require(decoded.startsWith("VCQR1|"))
                readTransfer(decoded)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { notice = "No readable V Cipher QR frame in this image." }
            finally { reading = false }
        }
    }
    Text("V Cipher Relay", style = MaterialTheme.typography.titleMedium)
    Text("Carry encrypted messages and public contact cards between phones. Keep Vault keys, backups and conversation passphrases on the offline device.")
    OutlinedTextField(input, {
        if (it.length <= MessengerCipherRelay.LIMIT) {
            input = it; item = null
        }
    }, label = { Text("Encrypted package, public card or QR frame") }, maxLines = 4,
        modifier = Modifier.fillMaxWidth())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { readTransfer(input) }, enabled = input.isNotBlank() && !reading) { Text("Validate") }
        OutlinedButton(onClick = { pick.launch("image/*") }, enabled = !reading) { Text("Read QR image") }
    }
    if (notice.isNotEmpty()) Text(notice)
    item?.let { RelayOutput(it, onUsePackage, canUse) }
    TextButton(onClick = {
        item = null; input = ""; notice = ""; collection = MessengerCipherRelay.Collector()
    }, enabled = !reading) { Text("Clear transfer") }
}

@Composable
private fun RelayOutput(verified: MessengerCipherRelay.Package, onUsePackage: ((String) -> Unit)?, canExport: () -> Boolean) {
    val context = LocalContext.current
    var notice by remember(verified) { mutableStateOf("") }
    MessengerCipherQrFrames(verified)
    if (onUsePackage != null) Button(onClick = { if (canExport()) onUsePackage(verified.text) }) {
        Text("Use in chat")
    }
    OutlinedButton(onClick = {
        if (canExport()) try {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, verified.text)
            context.startActivity(Intent.createChooser(send, "Share V Cipher package"))
        } catch (_: android.content.ActivityNotFoundException) { notice = "No sharing app is available." }
    }) { Text("Share validated package") }
    if (notice.isNotEmpty()) Text(notice)
}

@Composable
internal fun MessengerCipherQrFrames(verified: MessengerCipherRelay.Package) {
    var frame by remember(verified) { mutableIntStateOf(0) }
    val frames = verified.frames
    val bitmap by produceState<Bitmap?>(null, verified, frame) {
        value = null
        value = withContext(Dispatchers.Default) { frameBitmap(frames[frame]) }
    }
    bitmap?.let { Image(it.asImageBitmap(), "V Cipher QR frame ${frame + 1} of ${frames.size}",
        Modifier.fillMaxWidth().height(220.dp)) }
    Text("QR frame ${frame + 1} of ${frames.size}")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { frame-- }, enabled = frame > 0) { Text("Previous") }
        TextButton(onClick = { frame++ }, enabled = frame < frames.lastIndex) { Text("Next") }
    }
}

private fun frameBitmap(frame: String): Bitmap {
    val matrix = QRCodeWriter().encode(frame, BarcodeFormat.QR_CODE, 440, 440,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    val pixels = IntArray(matrix.width * matrix.height) { index ->
        if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

private fun decodeFrameImage(context: Context, uri: Uri): String {
    require(uri.scheme == "content")
    val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { source ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16384)
        while (true) {
            val n = source.read(buffer)
            if (n < 0) break
            require(out.size() + n <= 8 * 1024 * 1024)
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    }
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    require(opts.outWidth in 1..16384 && opts.outHeight in 1..16384)
    opts.inSampleSize = 1
    while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > 1600) opts.inSampleSize *= 2
    opts.inJustDecodeBounds = false
    val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts))
    try {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels)))).text
    } finally { bitmap.recycle() }
}
