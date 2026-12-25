package com.vellivex.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

private val locationPermissions = arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
private fun Context.canReadLocation() = locationPermissions.any { ContextCompat.checkSelfPermission(this, it) == PERMISSION_GRANTED }
private fun Context.hasPreciseLocation() = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PERMISSION_GRANTED

internal fun Context.permitsLocationFix(fix: MessengerLocationFix) =
    canReadLocation() && (!fix.preciseGrant || hasPreciseLocation())

@SuppressLint("MissingPermission")
private suspend fun readLocation(context: Context): MessengerLocationFix? = coroutineScope {
    if (!context.canReadLocation()) return@coroutineScope null
    val manager = context.getSystemService(LocationManager::class.java) ?: return@coroutineScope null
    val enabled = try { manager.getProviders(true) } catch (_: SecurityException) { return@coroutineScope null }
    val providers = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { it in enabled }
    if (providers.isEmpty()) return@coroutineScope null
    val results = Channel<MessengerLocationFix?>(providers.size)
    val jobs = providers.map { provider ->
        launch {
            val location = suspendCancellableCoroutine<Location?> { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                try {
                    LocationManagerCompat.getCurrentLocation(manager, provider, signal, ContextCompat.getMainExecutor(context)) {
                        continuation.resume(it)
                    }
                } catch (_: SecurityException) { continuation.resume(null) }
                catch (_: IllegalArgumentException) { continuation.resume(null) }
            }
            val fix = location?.let {
                locationFix(it.latitude, it.longitude, it.accuracy.takeIf { _ -> it.hasAccuracy() },
                    context.hasPreciseLocation(), it.elapsedRealtimeNanos / 1_000_000L)
            }?.takeIf { context.canReadLocation() && it.fresh(SystemClock.elapsedRealtime()) }
            results.send(fix)
        }
    }
    try {
        withTimeoutOrNull(LOCATION_TIMEOUT_MS) {
            repeat(providers.size) { results.receive()?.let { return@withTimeoutOrNull it } }
            null
        }
    } finally {
        jobs.forEach { it.cancel() }
        results.close()
    }
}

@Composable
internal fun ShareMessengerLocationDialog(roomTitle: String, close: () -> Unit,
    readFix: suspend (Context) -> MessengerLocationFix? = ::readLocation,
    hasPermission: (Context) -> Boolean = { it.canReadLocation() },
    requestPermission: ((() -> Unit) -> Unit)? = null,
    send: (MessengerLocationFix, (Boolean) -> Unit) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var allowed by remember { mutableStateOf(hasPermission(context)) }
    var job by remember { mutableStateOf<Job?>(null) }
    var fix by remember { mutableStateOf<MessengerLocationFix?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    val permissionResult = {
        allowed = hasPermission(context)
        status = if (allowed) null else "Location permission is off. You can allow it in Android app settings."
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionResult() }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                job?.cancel()
                job = null
                fix = null
            } else if (event == Lifecycle.Event.ON_RESUME) allowed = hasPermission(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); job?.cancel() }
    }
    val current = fix
    LaunchedEffect(current) {
        if (current != null) {
            delay((current.elapsedMillis + LOCATION_MAX_AGE_MS + 1 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            if (fix == current) { fix = null; status = "The location expired. Find it again to share." }
        }
    }
    AlertDialog(onDismissRequest = { if (!sending) close() }, title = { Text("Share current location") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Send your location once to $roomTitle. Everyone in the conversation can see the point you send.")
            if (current != null) LocationCoordinates(current.point)
            else if (job != null) Text("Finding your location…")
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }, confirmButton = {
        TextButton(enabled = !sending && job == null, onClick = {
            when {
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) -> Unit
                !hasPermission(context) -> {
                    fix = null
                    if (requestPermission != null) requestPermission(permissionResult) else permission.launch(locationPermissions)
                }
                current?.preciseGrant == true && !context.hasPreciseLocation() -> { fix = null; status = "Permission changed. Find your location again." }
                current == null || !current.fresh(SystemClock.elapsedRealtime()) -> {
                    status = null
                    fix = null
                    val lookup = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            fix = readFix(context)
                            if (fix == null) status = "No recent location found. Check Android location settings or try again outdoors."
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { status = "Could not read a location. Try again." }
                        finally { if (job === coroutineContext[Job]) job = null }
                    }
                    job = lookup
                    lookup.start()
                }
                else -> {
                    sending = true
                    send(current) { sent -> sending = false; if (sent) close() else status = "Could not share this location." }
                }
            }
        }) { Text(when { !allowed -> "Allow location"; current == null -> "Find my location"; sending -> "Sending…"; else -> "Send location" }) }
    }, dismissButton = { TextButton(onClick = close, enabled = !sending) { Text("Cancel") } })
}

@Composable
private fun LocationCoordinates(point: MessengerLocation) {
    Text(point.coordinates)
    point.uncertainty?.let { Text("Estimated accuracy: $it m", style = MaterialTheme.typography.bodySmall) }
}

@Composable
internal fun MessengerLocationCard(point: MessengerLocation, timed: Boolean = false) {
    val context = LocalContext.current
    if (maximumChosen()) {
        Text("Location hidden by Maximum Protection")
        return
    }
    var confirm by remember(point, timed) { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Shared location", fontWeight = FontWeight.SemiBold)
        HeldMessage(point) { LocationCoordinates(point) }
        if (!timed) TextButton(onClick = { confirm = true }) { Text("Open in maps") }
        if (unavailable) Text("No map app could open these coordinates.", style = MaterialTheme.typography.bodySmall)
    }
    if (confirm && !timed) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Open in a map app?") },
        text = { Text("The map app will receive these coordinates.") },
        confirmButton = { TextButton(onClick = {
            confirm = false
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(point.geoUri)))
                unavailable = false
            } catch (_: ActivityNotFoundException) { unavailable = true }
            catch (_: SecurityException) { unavailable = true }
        }) { Text("Open map") } }, dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
}
