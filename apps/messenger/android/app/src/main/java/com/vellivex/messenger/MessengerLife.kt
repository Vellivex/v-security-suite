package com.vellivex.messenger

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

internal enum class LifeModule(val label: String, val section: DaySection? = null) {
    Messages("Messages"), Today("Today",DaySection.Today), Tasks("Tasks",DaySection.Tasks),
    Shopping("Shopping",DaySection.Shopping), Money("Money"), Family("Family",DaySection.Family),
    Games("Games"), Memories("Memories",DaySection.Memories), Alerts("Alerts"), Business("Business")
}

internal data class LifeOptions(val hidden: Set<LifeModule> = emptySet()) {
    // All sections may be hidden. Customisation and the inbox menu remain reachable.
    fun toggle(item: LifeModule) = LifeOptions(if (item in hidden) hidden - item else hidden + item)
    fun encode(): ByteArray = ("1|" + LifeModule.entries.filter { it in hidden }.joinToString(",") { it.name }).encodeToByteArray()
    companion object {
        fun decode(bytes: ByteArray): LifeOptions {
            require(bytes.size in 2..200)
            val body = bytes.decodeToString(throwOnInvalidSequence = true).substringAfter('|')
            val options = LifeOptions(if (body.isEmpty()) emptySet() else body.split(',').map { LifeModule.valueOf(it) }.toSet())
            require(options.encode().contentEquals(bytes))
            return options
        }
    }
}

internal class LifeRoute(val room: String, val store: String, val page: TogetherPage,
    val until: Long = SystemClock.elapsedRealtime() + 30000)

internal fun MessengerState.lifeChats(owner: String): List<MessengerRoom> {
    if (owner != userId || recovery != MessengerRecovery.Ready || verification != null) return emptyList()
    return rooms.filter { room ->
        !room.archived && !room.selfNotes && !room.contactKeyChanged &&
            copy(selectedRoomId = room.id).canSend
    }
}

internal fun isLifeActivity(text: String): Boolean = text.length <= 4096 &&
    (("\nVX1 " in text && togetherCard(text) != null) || ("\nVP1 " in text && dayPost(text) != null) ||
        ("\nVA1 " in text && arcadePost(text) != null))

internal fun MessengerMessage.canBecomeDayItem() = togetherVisible() && !isLifeActivity(text) &&
    !MessengerVVault.isChatPackage(text) && !text.startsWith("VCQR1|")

@Composable
internal fun LifeLauncher(open: () -> Unit, day: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
        .clip(RoundedCornerShape(18.dp)).background(Brush.horizontalGradient(listOf(Color(0xFF173952), VxPanel))),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(onClick = open).heightIn(min = 48.dp).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Outlined.Star, contentDescription = null, tint = VxBlue, modifier = Modifier.size(21.dp))
            Text("Vellivex Life", color = VxWhite, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        }
        TextButton(onClick = day, modifier = Modifier.padding(end = 6.dp)) {
            Text("My Day", color = VxSky)
            Icon(Icons.Outlined.DateRange, null, Modifier.padding(start = 6.dp).size(18.dp), tint = VxSky)
        }
    }
}

@Composable
internal fun LifeSheet(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false,
            securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false)) {
            PrivateClipboardProvider {
                Column(Modifier.fillMaxSize().background(VxInk).safeDrawingPadding().imePadding()
                    .padding(horizontal = 17.dp)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 62.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, color = VxWhite, fontSize = 23.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f))
                        TextButton(onClick = close) { Text("Close", color = VxSky) }
                    }
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                        .padding(bottom = 26.dp), verticalArrangement = Arrangement.spacedBy(11.dp), content = content)
                }
            }
        }
    }
}

private fun LifeModule.description(counts: DayCounts?, office: OfficeCounts?, unread: Int, hidden: Boolean): String {
    fun count(n: Int?, noun: String, empty: String) = when (n) {
        null -> "Open to check"
        0 -> empty
        else -> "$n $noun"
    }
    return when (this) {
        LifeModule.Messages -> count(unread, "unread", "Open inbox")
        LifeModule.Today -> count(counts?.today, "on your day", "Plan your day")
        LifeModule.Tasks -> count(counts?.tasks, "to do", "Habits & goals")
        LifeModule.Shopping -> count(counts?.shopping, "to get", "Make a list")
        LifeModule.Family -> count(counts?.family, "saved", "Meals & plans")
        LifeModule.Memories -> count(counts?.memories, "saved", "Add a photo")
        LifeModule.Games -> if (hidden) "Shortcuts hidden" else "Play with friends"
        LifeModule.Alerts -> "World Alerts · Hardened"
        LifeModule.Money -> if ((office?.moneyDue ?: 0) > 0) office?.moneyDue.toString() + " due"
            else count(office?.money, "records", "Budgets & bills")
        LifeModule.Business -> if ((office?.businessDue ?: 0) > 0) office?.businessDue.toString() + " due"
            else count(office?.business, "records", "Quotes & jobs")
    }
}

@Composable
private fun LifeCard(module: LifeModule, detail: String, modifier: Modifier, open: () -> Unit) {
    val icon = when (module) {
        LifeModule.Messages -> Icons.Outlined.MailOutline
        LifeModule.Today -> Icons.Outlined.DateRange
        LifeModule.Tasks -> Icons.Outlined.CheckCircle
        LifeModule.Shopping -> Icons.Outlined.List
        LifeModule.Money -> Icons.Outlined.ShoppingCart
        LifeModule.Family -> Icons.Outlined.Home
        LifeModule.Games -> Icons.Outlined.PlayArrow
        LifeModule.Memories -> Icons.Outlined.FavoriteBorder
        LifeModule.Alerts -> Icons.Outlined.Notifications
        LifeModule.Business -> Icons.Outlined.Build
    }
    val tint = when (module) {
        LifeModule.Today, LifeModule.Shopping, LifeModule.Alerts -> VxSky
        LifeModule.Games, LifeModule.Family, LifeModule.Business -> Color(0xFFB7BBFF)
        else -> VxBlue
    }
    Column(modifier.clip(RoundedCornerShape(21.dp)).background(Brush.linearGradient(listOf(
        Color(0xFF1A354A), VxPanel))).clickable(onClick = open).padding(15.dp)) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(25.dp))
        Spacer(Modifier.height(14.dp))
        Text(module.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = VxWhite)
        Text(detail, fontSize = 13.sp, lineHeight = 18.sp, color = VxMuted)
    }
}

@Composable
internal fun MessengerLife(inbox: InboxController, state: MessengerState, open: (String) -> Unit, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = inbox.repository.historyStoreId(inbox.owner)
    if (store == null || state.userId != inbox.owner) {
        LifeSheet("Vellivex Life", close) { TogetherHint("Wait for this account to finish opening, then try again.") }
        return
    }
    key(inbox, store) {
        var options by remember { mutableStateOf<LifeOptions?>(null) }
        var section by remember { mutableStateOf<LifeModule?>(null) }
        var counts by remember { mutableStateOf<DayCounts?>(null) }
        var office by remember { mutableStateOf<OfficeCounts?>(null) }
        var failed by remember { mutableStateOf(false) }
        var editing by remember { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        var hidden by rememberGamesHidden()
        val scope = rememberCoroutineScope()
        val current = section
        // Let the child own lifecycle handling during a photo picker or document export.
        if (current?.section != null) {
            MyDayDialog(inbox, state, open, close = close, section = current.section)
        } else if (current == LifeModule.Business || current == LifeModule.Money) {
            MessengerOfficeDialog(inbox, current == LifeModule.Business, close)
        } else {
            LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { close() }
            LaunchedEffect(store) {
                options = inbox.repository.lifeOptions(inbox.owner, store)
                failed = options == null
                if (!failed) {
                    counts = inbox.repository.loadMyDay(inbox.owner, store)?.dashboard()
                    office = messengerOfficeCounts(context, inbox)
                }
            }
            LifeSheet(if (editing) "Your dashboard" else current?.label ?: "Vellivex Life", close) {
                val active = options
                if (failed) Text("Couldn’t read or save your choices. Reopen Life to check.", color = VxCoral)
                when {
                    active == null -> if (!failed) TogetherHint("Opening this account’s dashboard…")
                    current == LifeModule.Alerts -> WorldAlertsPanel(inbox.owner)
                    current == LifeModule.Games -> {
                        TogetherTile(if (hidden) "Show game shortcuts" else "Hide game shortcuts",
                            "For all chats on this device. Posted scores stay readable.") { hidden = !hidden }
                        if (!hidden) {
                            val rooms = remember(state.rooms, state.connection, state.verification) { state.lifeChats(inbox.owner) }
                            TogetherHeading("Choose a verified chat")
                            TogetherHint("Challenges and scores are shared only when you press Send. Open the chat menu for Together.")
                            if (rooms.isEmpty()) TogetherHint("Verify an encrypted chat with a friend to play.")
                            for (room in rooms) {
                                TogetherTile(room.title, if (room.isGroup) "Group · choose a challenge" else "Choose a challenge") {
                                    val latest = inbox.repository.state.value
                                    if (room in latest.lifeChats(inbox.owner) && !latest.busy &&
                                        inbox.repository.historyStoreId(inbox.owner) == store &&
                                        inbox.repository.safetyPolicy(inbox.owner)?.visibleRoom(room) == room) {
                                        inbox.lifeRoute = LifeRoute(room.id, store, TogetherPage.Arcade)
                                        close()
                                        open(room.id)
                                    } else failed = true
                                }
                            }
                        }
                    }
                    editing -> {
                        TogetherHint("Choose which sections appear here. Hiding a section keeps your records on this phone.")
                        for (module in LifeModule.entries) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(module.label, color = VxWhite, modifier = Modifier.weight(1f))
                                Switch(module !in active.hidden, enabled = !saving, onCheckedChange = {
                                    saving = true
                                    scope.launch {
                                        try {
                                            val saved = inbox.repository.lifeOptions(inbox.owner, store, active.toggle(module))
                                            failed = saved == null
                                            if (saved != null) options = saved
                                        } finally { saving = false }
                                    }
                                })
                            }
                        }
                        Button(onClick = { editing = false }, enabled = !saving) { Text("Done") }
                    }
                    else -> {
                        val unread = state.rooms.count { !it.archived && it.unread && it.membership == MessengerMembership.Joined }
                        LifeBoard(active, counts, office, unread, hidden, edit = { editing = true }) { m ->
                            if (m == LifeModule.Messages) {
                                inbox.choose(if (unread == 0) InboxView.All else InboxView.Unread)
                                close()
                            } else section = m
                        }
                    }
                }
            }
        }
    }
}


@Composable
internal fun LifeBoard(active: LifeOptions, counts: DayCounts?, office: OfficeCounts?, unread: Int, hidden: Boolean,
    edit: () -> Unit, select: (LifeModule) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE d MMMM")),
            color = VxBlue, modifier = Modifier.weight(1f), fontWeight = FontWeight.Medium)
        TextButton(edit) { Text("Customise", color = VxSky) }
    }
    val config = LocalConfiguration.current
    val columns = if (config.fontScale > 1.22f || config.screenWidthDp < 345) 1
        else if (config.screenWidthDp >= 680) 3 else 2
    val visible = LifeModule.entries.filter { it !in active.hidden }
    if (visible.isEmpty()) TogetherHint("Use Customise to add sections to your dashboard.")
    for (row in visible.chunked(columns)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (m in row) LifeCard(m, m.description(counts, office, unread, hidden),
                Modifier.weight(1f).fillMaxHeight()) {
                select(m)
            }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
    TogetherHint("Your personal entries stay on this phone. Use Together in a chat to share a copy.")
}
