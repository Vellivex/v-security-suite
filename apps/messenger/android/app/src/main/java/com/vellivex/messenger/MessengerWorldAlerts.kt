package com.vellivex.messenger

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.work.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val WORLD_NAME = "vx_world_v1"
private const val WORLD_ID = 7235
internal data class WorldState(
    val job: String? = null, val seen: List<String> = emptyList(), val checked: Long = 0,
    val failures: List<WorldSource> = emptyList(),
) {
    fun encode() = JSONObject().put("v", 1).put("job", job.orEmpty()).put("seen", JSONArray(seen))
        .put("at", checked).put("failed", JSONArray(failures.map { it.name })).toString().encodeToByteArray()

    fun reviewed(stories: List<WorldStory>, failed: List<WorldSource>, now: Long) =
        copy(seen = (stories.map { it.fingerprint } + seen).distinct().take(240), checked = now, failures = failed)

    fun news(stories: List<WorldStory>, now: Long) = stories.any {
        it.notify && it.fingerprint !in seen && it.at in (now - 86400000L)..now
    }

    companion object {
        fun decode(bytes: ByteArray): WorldState {
            val obj = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            require(obj.getInt("v") == 1)
            fun strings(k: String): List<String> = obj.getJSONArray(k).let { list ->
                require(list.length() <= 240)
                List(list.length()) { list.getString(it) }
            }
            val job = obj.getString("job").ifEmpty { null }
            require(job == null || UUID.fromString(job).toString() == job)
            val seen = strings("seen")
            require(seen.all { it.matches(Regex("[a-zA-Z0-9_-]{43}")) })
            return WorldState(job, seen, obj.getLong("at"), strings("failed").map(WorldSource::valueOf))
        }
    }

    override fun toString() = "WorldState(private)"
}

internal fun dismissWorldNotifications(context: Context) {
    context.getSystemService(NotificationManager::class.java)?.cancel(WORLD_ID)
}

internal fun retireWorldAlerts(context: Context) {
    dismissWorldNotifications(context)
    WorkManager.getInstance(context).cancelUniqueWork(WORLD_NAME)
}

private fun worldPermission(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (manager.getNotificationChannel(WORLD_NAME) == null) manager.createNotificationChannel(
        NotificationChannel(WORLD_NAME, "World Alerts", NotificationManager.IMPORTANCE_DEFAULT).apply {
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        })
    return (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED) && manager.areNotificationsEnabled() &&
        (manager.getNotificationChannel(WORLD_NAME)?.importance ?: 0) > NotificationManager.IMPORTANCE_NONE
}

private fun worldNotification(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val action = PendingIntent.getActivity(context, WORLD_ID, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val item = Notification.Builder(context, WORLD_NAME).setSmallIcon(R.drawable.ic_messenger_notification)
        .setContentTitle("Vellivex").setContentText("Open Life → Alerts to review a source update.")
        .setContentIntent(action).setOnlyAlertOnce(true).setAutoCancel(true).setVisibility(Notification.VISIBILITY_SECRET)
        .setTimeoutAfter(TimeUnit.HOURS.toMillis(6)).build()
    if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED) return
    manager.notify(WORLD_ID, item)
}

// No user ID, email, chat access or feed data enters WorkManager. Recheck the live
// receipt and store before each request and again before any local write or notification.
private class WorldAccess(val app: MessengerApplication, val owner: String?, val store: String?, val worker: UUID? = null) {
    private val files = MessengerSessionStore(app, "default")
    fun <T> use(action: (String, WorldState) -> T): T? {
        if (app.emergency.phase().blocksMessenger || app.emergency.lock.quietUntilPin) return null
        return synchronized(automaticReceiptLock) {
            val current = files.read() ?: return@synchronized null
            try {
                val account = current.session.userId
                if (!current.recoveryConfirmed || !files.hasSdkStore(current) ||
                    (worker == null && (current.storeId != store || account != owner)) ||
                    MessengerHardenedAccess(app).validUntil(account) == null) return@synchronized null
                val state = files.worldState(current.storeId)
                if (worker != null && state.job != worker.toString()) return@synchronized null
                action(current.storeId, state)
            } finally { current.storeKey.fill(0) }
        }
    }

    fun current() = use { _, state -> state }

    fun toggle(on: Boolean): WorldState? {
        val task = if (on) PeriodicWorkRequestBuilder<MessengerWorldWorker>(1L, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build() else null
        if (on) check(worldPermission(app))
        val state = use { id, old ->
            val changed = old.copy(job = task?.id?.toString())
            files.saveWorld(id, changed)
            if (task == null) retireWorldAlerts(app)
            else WorkManager.getInstance(app).enqueueUniquePeriodicWork(WORLD_NAME, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, task)
            changed
        }
        return state
    }

    suspend fun refresh(): Pair<WorldState, List<WorldStory>>? {
        val stories = mutableListOf<WorldStory>()
        val failed = mutableListOf<WorldSource>()
        for (source in WorldSource.entries) {
            currentCoroutineContext().ensureActive()
            if (current() == null || (worker != null && !worldPermission(app))) return null
            try { stories += fetchWorldFeed(source) }
            catch (ex: CancellationException) { throw ex }
            catch (_: Exception) { failed.add(source) }
        }
        currentCoroutineContext().ensureActive()
        return use { id, before ->
            val now = System.currentTimeMillis()
            val changed = before.reviewed(stories, failed, now)
            if (worker != null && before.news(stories, now) && worldPermission(app) &&
                !app.emergency.lock.quietUntilPin && !app.emergency.phase().blocksMessenger) {
                worldNotification(app)
                if (app.emergency.lock.quietUntilPin || app.emergency.phase().blocksMessenger) dismissWorldNotifications(app)
            }
            files.saveWorld(id, changed)
            changed to stories.sortedByDescending { it.at }
        }
    }
}

class MessengerWorldWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as MessengerApplication
        try {
            val access = WorldAccess(app, null, null, id)
            if (access.current() == null || !worldPermission(app)) {
                if (!app.emergency.lock.quietUntilPin) {
                    dismissWorldNotifications(app)
                    WorkManager.getInstance(app).cancelWorkById(id)
                }
            } else access.refresh()
            Result.success()
        } catch (ex: CancellationException) { throw ex }
        catch (_: Exception) { if (runAttemptCount < 2) Result.retry() else Result.failure() }
    }
}

@Composable
internal fun WorldAlertsPanel(userId: String) {
    val context = LocalContext.current
    val app = context.applicationContext as? MessengerApplication ?: return
    val store = app.repository.historyStoreId(userId)
    val access = remember(userId, store) { WorldAccess(app, userId, store) }
    var current by remember(access) { mutableStateOf<WorldState?>(null) }
    var checking by remember(access) { mutableStateOf(true) }
    var items by remember(access) { mutableStateOf<List<WorldStory>?>(null) }
    var message by remember(access) { mutableStateOf("") }
    var busy by remember(access) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(access) {
        while (true) {
            current = withContext(Dispatchers.IO) { runCatching { access.current() }.getOrNull() }
            checking = false
            if (current == null) items = null
            delay(30000)
        }
    }
    fun browse(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
            .onFailure { message = "No browser available." }
    }
    fun change(on: Boolean?) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try {
                if (on == null) {
                    items = null
                    val result = withContext(Dispatchers.IO) { checkNotNull(access.refresh()) }
                    current = result.first
                    items = result.second
                    dismissWorldNotifications(app)
                } else current = withContext(Dispatchers.IO) { checkNotNull(access.toggle(on)) }
            } catch (ex: CancellationException) { throw ex }
            catch (_: Exception) { message = "Couldn’t complete this action. Check Hardened access, notifications and connectivity." }
            finally { busy = false }
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        message = if (granted) "Permission granted. Choose hourly checks to continue." else "Notifications are off. You can still check manually."
    }
    val state = current
    TogetherHeading("Official bulletins & reports")
    TogetherHint("Use your phone’s emergency alerts for urgent warnings. This optional reader can be delayed or miss events. It cannot confirm attacks or tell whether you are affected.")
    if (checking) TogetherHint("Checking access…")
    else if (state == null) TogetherHint("An active Hardened account with recovery ready is required. Open Hardened to check access.")
    else {
        TogetherHint("Checks contact GOV.UK and UN News directly. They see your IP address and request time. No chat or location is sent. Matching runs on this phone.")
        TogetherHint("UK emergency notices, plus reports about possible nuclear attacks or Russia–NATO conflict from the UK Ministry of Defence and UN News. The feed covers the last seven days. Open the sources for corrections.")
        Button(onClick = { change(null) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (busy) "Checking…" else "Check sources now")
        }
        OutlinedButton(onClick = {
            if (state.job != null) change(false)
            else if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
            else change(true)
        }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.job != null) "Turn off hourly checks" else "Enable hourly checks")
        }
        TogetherHint("Android may delay hourly checks. New or updated matches from the last 24 hours can prompt a private notification. Checks require a valid Hardened pass.")
        if (state.checked > 0) {
            TogetherHeading("Last attempt · " + localStamp(state.checked))
            for (source in WorldSource.entries) {
                Text(source.label + if (source in state.failures) " · unavailable" else " · checked",
                    color = if (source in state.failures) VxCoral else VxMuted)
            }
        }
        if (message.isNotEmpty()) Text(message, color = VxCoral)
        items?.let { stories ->
            if (stories.isEmpty()) TogetherHint(if (state.failures.size == WorldSource.entries.size)
                "No source could be checked." else "No recent matches from the available sources. Other incidents may exist.")
            for (item in stories) {
                TogetherHeading(item.signal.label)
                TogetherTile(item.title, item.source.label + " · " + localStamp(item.at) + " · open source") { browse(item.url) }
            }
        }
        TogetherHeading("Check the original sources")
        TextButton({ browse("https://www.gov.uk/alerts") }) { Text("Current UK Emergency Alerts") }
        TextButton({ browse("https://www.nato.int/en/news-and-events") }) { Text("NATO news") }
        TextButton({ browse("https://www.iaea.org/news") }) { Text("IAEA news") }
        TextButton({ browse("https://www.nationalarchives.gov.uk/doc/open-government-licence/version/3/") }) {
            Text("GOV.UK content · Open Government Licence v3.0")
        }
    }
}
