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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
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
    onUsePackage: (String) -> Unit, initialPackage: String? = null,
    lockTools: (@Composable (Boolean) -> Unit)? = null) {
    // Drop picker callbacks, pending sign-in work and private tool UI with the signed-in account.
    key(userId) { HardenedOverview(userId, onClose, onUsePackage, initialPackage, lockTools) }
}

@Composable
private fun HardenedOverview(userId: String, onClose: () -> Unit,
    onUsePackage: (String) -> Unit, initialPackage: String?,
    lockTools: (@Composable (Boolean) -> Unit)?) {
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
    var showOverview by remember { mutableStateOf(false) }
    var startFresh by remember(userId) { mutableStateOf(false) }
    var fileNotice by remember { mutableStateOf("") }

    fun checkAccess() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                // A lost confirmation can leave this phone with a revoked session and an
                // expired offline receipt. Reconcile before requiring renewed access.
                val emergency = (context.applicationContext as? MessengerApplication)?.emergency
                if (emergency != null && withContext(Dispatchers.IO) {
                        emergency.ticket.reconcileProfileReplacement(userId)
                    }) {
                    emergency.resumePending()
                    return@launch
                }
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
    val files = (androidx.activity.compose.LocalActivity.current as? MainActivity)?.toolFilePickers
    val fileState = files?.state
    val returnedFile = fileState?.result
    val tool = selected
    fun canUse() = until?.let { System.currentTimeMillis() / 1000 < it } == true
    val currentAccess = canUse()
    LaunchedEffect(currentAccess) { if (!currentAccess) selected = null }
    LaunchedEffect(returnedFile, currentAccess) {
        val item = returnedFile ?: return@LaunchedEffect
        if (item.request.owner != userId) return@LaunchedEffect
        val bytes = item.request.export
        if (item.request.tool.usesVaultFiles && bytes != null) {
            // Saving a validated encrypted package never needs an active subscription.
            if (fileState?.take(item) == true) saveToolExport(context, item.uri, bytes) { fileNotice = it }
        } else if (currentAccess) selected = item.request.tool
    }
    LaunchedEffect(vaultPackage, currentAccess) {
        if (currentAccess && vaultPackage != null && !offeredVaultPackage) {
            offeredVaultPackage = true
            selected = HardenedTool.Vault
        }
    }
    if (startFresh) {
        MessengerStartFresh(userId, access) { startFresh = false }
        return
    }
    if (showOverview) {
        HardenedGuide { showOverview = false }
        return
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
        val back = { fileState?.clear(); fileNotice = ""; selected = null }
        BackHandler(onBack = back)
        when (tool) {
            HardenedTool.Guard -> VGuardScreen(userId, back)
            HardenedTool.Vault, HardenedTool.Relay ->
                key(tool) {
                    MessengerVaultRelayPanel(userId, relay = tool == HardenedTool.Relay, onBack = back,
                        onUsePackage = onUsePackage, initialPackage = vaultPackage, canUse = ::canUse,
                        fileNotice = fileNotice, clearFileNotice = { fileNotice = "" })
                }
            else -> key(userId, tool) { MessengerToolScreen(userId, tool, back) }
        }
        return
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn
    )) {
        CompositionLocalProvider(LocalContentColor provides VxWhite) {
            Column(Modifier.fillMaxSize().background(VxInk).safeDrawingPadding(),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.widthIn(max = 660.dp).fillMaxWidth().heightIn(min = 60.dp)
                    .padding(start = 18.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Hardened tools", Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Done") }
                }
                HorizontalDivider(color = VxMuted.copy(alpha = .13f))
                Column(Modifier.weight(1f).widthIn(max = 660.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    val expiry = until?.takeIf { currentAccess }
                    if (fileNotice.isNotEmpty()) Text(fileNotice, color = VxBlue)
                    HardenedSection("Your access") {
                        if (expiry == null) {
                            Text("Hardened adds Hold to read, a decoy PIN, voice effects, masking and offline tools. Everyday Messenger and App Lock stay free.")
                            if (subscription?.state == "available")
                                Text("£4.99 per month", style = MaterialTheme.typography.titleMedium)
                            if (!access.issuerConfigured) Text("Activation is unavailable in this build.")
                            else if (subscription?.state == "available" || subscription?.checkoutOpen == true) {
                                Button(onClick = { launchProvider(false) }, enabled = !busy,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                    Text(if (subscription?.checkoutOpen == true) "Resume checkout" else "Subscribe · £4.99/month",
                                        textAlign = TextAlign.Center)
                                }
                            }
                        } else {
                            if (subscription?.complimentary == true) Text("Hardened is included free with this account.")
                            Text("Offline access expires " + DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm:ss z")
                                .withZone(ZoneId.systemDefault()).format(Instant.ofEpochSecond(expiry)),
                                fontWeight = FontWeight.SemiBold)
                            Text("Refresh online before then. If access expires, an emergency PIN you set up becomes inactive.",
                                style = MaterialTheme.typography.bodyMedium, color = VxMuted)
                        }
                        if (access.issuerConfigured) OutlinedButton(onClick = ::checkAccess,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) {
                            Text(if (busy) "Checking…" else "Refresh Hardened access", textAlign = TextAlign.Center)
                        }
                        if (status.isNotEmpty()) Text(status, color = VxMuted, style = MaterialTheme.typography.bodyMedium)
                        if (subscription?.canManage == true) {
                            TextButton(onClick = { launchProvider(true) }, enabled = !busy) { Text("Manage subscription") }
                        }
                        TextButton(onClick = { showOverview = true }) { Text("How Hardened works") }
                    }

                    if (expiry == null && initialPackage != null) HardenedSection("Received package") {
                        if (vaultPackage != null) {
                            Text("Save this encrypted VVault file and open it in VVault with the passphrase you received separately.")
                            OutlinedButton(onClick = {
                                try {
                                    fileNotice = ""
                                    checkNotNull(files).exportVault(userId, HardenedTool.Vault, vaultPackage)
                                } catch (_: Exception) { fileNotice = "Couldn’t save the encrypted file." }
                            }) { Text("Save encrypted VVault file") }
                        } else {
                            Text("Show this received package to your separate V Cipher Vault to open it with the recipient’s keys.")
                            val received = remember(initialPackage) {
                                runCatching { MessengerCipherRelay.inspect(initialPackage) }.getOrNull()
                            }
                            if (received != null) RelayOutput(received, onUsePackage = null, canExport = { true })
                        }
                    }

                    if (expiry != null) HardenedSection("Device protection") {
                        HardenedToolButton(HardenedTool.Guard) { if (canUse()) selected = HardenedTool.Guard }
                    }
                    if (expiry != null) HardenedSection("World Alerts") {
                        WorldAlertsPanel(userId)
                    }
                    HardenedSection("Privacy dashboard") {
                        MessengerPrivacyDashboard(userId, expiry != null)
                    }
                    if (lockTools != null) HardenedSection("Lock & cover") {
                        lockTools(expiry != null)
                    }
                    HardenedSection("Preferences") {
                        MessengerVoicePreferences(userId, expiry != null)
                        HorizontalDivider(color = VxMuted.copy(alpha = .13f))
                        MessengerKeyboardPreferences(userId, expiry != null)
                    }
                    if (expiry != null) {
                        HardenedSection("On this phone") {
                            for (entry in HardenedTool.entries.filter { it.host == null && it != HardenedTool.Guard })
                                HardenedToolButton(entry) { if (canUse()) selected = entry }
                        }
                        HardenedSection {
                            CipherRelayPanel(initialPackage?.takeIf { vaultPackage == null }, onUsePackage, canUse = ::canUse)
                            HorizontalDivider(color = VxMuted.copy(alpha = .13f))
                            VaultSetupLink()
                            TextButton(onClick = { showGuide = true }) { Text("V Cipher · two-phone guide") }
                        }
                        HardenedSection("Online tools") {
                            Text("Some tools ask for your Vellivex email code. VNumber inboxes are public. Keep private codes out of them.",
                                style = MaterialTheme.typography.bodyMedium, color = VxMuted)
                            for (entry in HardenedTool.entries.filter { it.host != null })
                                HardenedToolButton(entry) { if (canUse()) selected = entry }
                        }
                        HardenedSection("Account") {
                            Text("Review your options before resetting. Closing this account ends its Hardened access.",
                                style = MaterialTheme.typography.bodyMedium, color = VxMuted)
                            OutlinedButton(onClick = { if (canUse()) startFresh = true }, enabled = !busy,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = VxCoral),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                Text("Start fresh")
                            }
                        }
                    } else HardenedSection("V Cipher") {
                        VaultSetupLink()
                        TextButton(onClick = { showGuide = true }) { Text("Open the two-phone guide") }
                    }
                }
            }
        }
    }
}

@Composable
private fun HardenedSection(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(VxPanel).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (title != null) Text(title, Modifier.semantics { heading() }, color = VxBlue,
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        content()
    }
}

@Composable
private fun HardenedToolButton(entry: HardenedTool, open: () -> Unit) {
    TextButton(onClick = open, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        shape = RoundedCornerShape(14.dp), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        colors = ButtonDefaults.textButtonColors(containerColor = VxRaised, contentColor = VxWhite)) {
        Text(entry.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.width(8.dp))
        Text("›", Modifier.clearAndSetSemantics {}, color = VxBlue, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
internal fun HardenedGuide(onClose: () -> Unit) {
    AlertDialog(onDismissRequest = onClose, title = { Text("How Hardened works") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Hardened works inside Messenger. Your account unlocks the tools on this phone. Opening Hardened while online checks your access and refreshes the offline expiry when eligible.")
            Text("Screen privacy", style = MaterialTheme.typography.titleMedium)
            Text("Turn on Hold to read to conceal message text and hide previews. Hold the label or focus it and hold Enter. Lift to hide. Review Android access in Privacy dashboard. These tools cannot guarantee protection against spyware or a camera.")
            Text("Lock & cover", style = MaterialTheme.typography.titleMedium)
            Text("Set up App Lock to use Lock now and silence alerts. A separate decoy PIN opens sample notes. You can also choose to lock as soon as Messenger pauses. Use your regular PIN to return.")
            Text("Voice and pictures", style = MaterialTheme.typography.titleMedium)
            Text("Choose voice effects separately for voice notes, recorded videos, audio calls and video calls. Review recordings before sending. Effects can leave your voice recognisable. Check every mask as people move and use a solid cover for details that must stay hidden.")
            Text("Messenger removes camera and location tags from imported photos. A filename, caption or visible landmark may still identify you. Documents and videos can contain metadata.")
            Text("V Cipher · two phones", style = MaterialTheme.typography.titleMedium)
            Text("Keep private keys on a separate offline phone. Messenger carries encrypted packages and public contact cards. Compare fingerprints before sharing.")
            Text("VVault and VRelay · one phone", style = MaterialTheme.typography.titleMedium)
            Text("VVault encrypts text using a passphrase. Share it separately and keep it safe. VRelay checks the package format. It cannot verify the sender or recover a lost passphrase.")
            Text("VGuard · phone and network", style = MaterialTheme.typography.titleMedium)
            Text("Scan the current Android profile for known monitoring app indicators, sensitive access and network warnings. Some checks are unavailable. VGuard cannot prove this device is clean. The separate app firewall can replace a VPN and does not hide your IP address.")
            Text("Optional emergency PIN", style = MaterialTheme.typography.titleMedium)
            Text("Set up emergency deletion under Profile → App Lock. Entering the separate PIN immediately starts clearing Messenger on this phone and queues account closure. It requires current Hardened access, even offline. Keep Messenger installed until closure is confirmed. Other people’s copies and earlier backups can remain.")
            Text("Start fresh", style = MaterialTheme.typography.titleMedium)
            Text("Use your regular PIN and an email code to start over. Closing your account ends Hardened access and requires a different email. Where the service supports it, you can keep your email and billing with fresh keys. The service can link both profiles. Turn off emergency deletion first for that option.")
            Text("Online tools", style = MaterialTheme.typography.titleMedium)
            Text("Hosted tools connect to their own sites and may need a separate sign-in. VNumber SMS inboxes are public. Keep verification codes and sensitive messages out of them.")
        } }, confirmButton = { TextButton(onClick = onClose) { Text("Back") } })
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
    Text("V Cipher Relay", Modifier.semantics { heading() }, color = VxBlue,
        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Text("Carry encrypted messages and public contact cards between phones. Keep Vault keys, backups and conversation passphrases on the offline device.")
    PrivateClipboardProvider {
        OutlinedTextField(input, {
            if (it.length <= MessengerCipherRelay.LIMIT) {
                input = it; item = null
            }
        }, label = { Text("Encrypted package, public card or QR frame") }, maxLines = 4,
            modifier = Modifier.fillMaxWidth())
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { readTransfer(input) }, enabled = input.isNotBlank() && !reading,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Validate") }
        OutlinedButton(onClick = { pick.launch("image/*") }, enabled = !reading,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Read QR image") }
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
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
    require(isExternalToolDocument(context, uri))
    val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { source ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16384)
        while (true) {
            val n = source.read(buffer)
            if (n < 0) break
            require(n > 0 && out.size() + n <= 8 * 1024 * 1024)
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
