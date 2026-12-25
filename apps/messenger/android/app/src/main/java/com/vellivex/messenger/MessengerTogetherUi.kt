package com.vellivex.messenger

import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.ZonedDateTime

internal enum class TogetherPage(val title: String) {
    Arcade("Game room"), Money("Money"), Customers("Customers"),
    Board("Shared here"), MyDay("My Day"), DayEdit("New entry"), DayView("Shared"), Controls("Chat controls"),
    Home("Together"), Game("Play a friend"), Thread("In this chat"), Compose("Plan together"),
    Catch("Catch up"), Find("Find & follow up"), Share("Share carefully"),
    Reader("Discreet reader"), Work("Business"), Review("Review draft"), Data("Data use")
}

internal class TogetherSession(val revision: TextDraftRevision?, val original: String) {
    var page by mutableStateOf(TogetherPage.Home)
    var previous by mutableStateOf(TogetherPage.Home)
    var root by mutableStateOf<TogetherEntry?>(null)
    var kind by mutableStateOf(TogetherKind.Arm)
    var key by mutableStateOf(roundKey())
    var prepared by mutableStateOf("")
    var dayKind by mutableStateOf(DayKind.Todo)
    var arcadeKey by mutableStateOf<String?>(null)
    var dayRoot by mutableStateOf<String?>(null)
    var expectedDay by mutableStateOf<DayPost?>(null)
    var dayImport by mutableStateOf<DayItem?>(null)
    var dayDraft by mutableStateOf<DayItem?>(null)
    var pendingRows by mutableStateOf<List<DayRow>?>(null)
    var dayPick by mutableStateOf<String?>(null)
    var replaces by mutableStateOf(false)
    fun openDay(day: SharedDay) {
        dayRoot = day.original
        key = day.current.key
        expectedDay = null
        page = TogetherPage.DayView
    }
    fun open(thread: TogetherThread) {
        kind = thread.card.kind
        key = thread.card.key
        root = thread.start
        page = TogetherPage.Thread
    }
    fun create(choice: TogetherKind) {
        key = roundKey()
        root = null
        kind = choice
        page = if (kind.game) TogetherPage.Game else TogetherPage.Compose
    }
    fun review(text: String, replace: Boolean = false) {
        previous = page
        prepared = text
        replaces = replace
        page = TogetherPage.Review
    }
    fun home() {
        root = null
        arcadeKey = null
        dayRoot = null
        dayImport = null
        dayDraft = null
        pendingRows = null
        dayPick = null
        expectedDay = null
        prepared = ""
        page = TogetherPage.Home
    }
    override fun toString() = "TogetherSession(private)"
}

private val light = Color(0xFFAED5FF)
private val glow = Color(0xFF66F3C8)
private val tile = RoundedCornerShape(18.dp)

@Composable
internal fun TogetherTile(label: String, detail: String, featured: Boolean = false, action: () -> Unit) {
    val colours = if (featured) listOf(Color(0xFF164FA0), Color(0xFF15376D)) else
        listOf(Color(0xFF172F50), Color(0xFF12263F))
    Row(Modifier.fillMaxWidth().background(Brush.horizontalGradient(colours), tile)
        .clickable(onClick = action).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, color = VxWhite, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(detail, color = if (featured) Color(0xFFD4E8FF) else light, fontSize = 13.sp,
                lineHeight = 17.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        Text("›", Modifier.padding(start = 10.dp), fontSize = 24.sp, color = glow)
    }
}

@Composable
internal fun TogetherHeading(value: String) {
    Text(value, Modifier.padding(top = 6.dp), color = glow, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun TogetherHint(value: String) {
    Text(value, color = light, fontSize = 14.sp, lineHeight = 19.sp)
}

@Composable
internal fun TogetherValue(value: String) {
    Text(value, Modifier.fillMaxWidth().background(Color(0xFF152A47), tile).padding(14.dp),
        color = VxWhite, fontSize = 16.sp, lineHeight = 22.sp)
}

@Composable
internal fun TogetherField(label: String, text: String, limit: Int = 100, change: (String) -> Unit) {
    OutlinedTextField(text, { if (it.length <= limit) change(it) }, label = { Text(label) }, singleLine = true,
        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = VxWhite, unfocusedTextColor = VxWhite,
            focusedLabelColor = light, unfocusedLabelColor = light, cursorColor = light),
        modifier = Modifier.fillMaxWidth().testTag(label), shape = RoundedCornerShape(15.dp))
}

@Composable
internal fun TogetherBubble(thread: TogetherThread, body: String, open: () -> Unit) {
    Text(body.substringBeforeLast("\nVX1 "), color = VxWhite, fontWeight = FontWeight.SemiBold)
    Text(thread.status, color = light, fontSize = 13.sp)
    val title = when {
        thread.card.kind.game && thread.mine == null -> "Play challenge"
        thread.card.kind.game -> "Scores & rematch"
        thread.card.kind == TogetherKind.Task -> "Update task"
        else -> "See answers & reply"
    }
    TextButton(onClick = open, contentPadding = PaddingValues(horizontal = 4.dp)) {
        Text(title, color = glow, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun TogetherDialog(
    session: TogetherSession, threads: List<TogetherThread>, messages: List<MessengerMessage>,
    ready: Boolean, timed: Boolean, days: List<SharedDay>, destination: String,
    earlier: ((Boolean, (EarlierSearchResult) -> Unit) -> Unit)?, busy: Boolean,
    showGames: Boolean, toggleGames: () -> Unit, mute: (() -> Unit)?, privacy: (() -> Unit)?,
    close: () -> Unit, jump: (String) -> Unit, place: (String) -> Unit,
) {
    val thread = session.root?.let { root -> threads.firstOrNull {
        it.start.message.id == root.message.id && it.start.message.sender == root.message.sender && it.card == root.card
    } }
    val inbox = LocalInbox.current
    val activeDay = days.firstOrNull { it.original == session.dayRoot && it.current.key == session.key }
    val visible = remember(messages) { messages.filter { it.togetherVisible() } }
    val valid = (session.root == null || thread != null) && (session.dayRoot == null || activeDay != null)
    val playing = session.page == TogetherPage.Game
    fun back() {
        if (session.page == TogetherPage.Home) close()
        else if (session.page == TogetherPage.Review && session.previous != TogetherPage.Game)
            session.page = session.previous
        else if (playing && thread != null) session.page = TogetherPage.Thread
        else session.home()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { close() }
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        Dialog(onDismissRequest = ::back, properties = DialogProperties(
            usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn,
            dismissOnClickOutside = false)) {
            Column(Modifier.fillMaxSize().background(VxInk).safeDrawingPadding().imePadding()
                .padding(horizontal = 14.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (session.page != TogetherPage.Home)
                        TextButton(onClick = ::back) { Text("Back", color = light) }
                    Text(if (playing) session.kind.title else session.page.title, color = VxWhite,
                        fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = close) { Text("Close", color = light) }
                }
                key(session.page, session.key) {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(bottom = 22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (!valid) TogetherHint("This activity has changed or left the chat. Close it and check the conversation.")
                        else when (session.page) {
                            TogetherPage.Home -> TogetherHome(session, threads, timed, days, destination, showGames)
                            TogetherPage.Board -> SharedDayBoard(session, days, earlier, busy)
                            TogetherPage.DayEdit -> {
                                val newItem = remember(session.dayKind) { session.dayDraft ?: blankDay(session.dayKind) }
                                TogetherHeading(session.dayKind.label)
                                DayEditor(newItem, destination) { item ->
                                    session.dayDraft = item
                                    item.forChat(session.key)?.let { session.review(it.text()) }
                                }
                            }
                            TogetherPage.DayView -> if (activeDay != null) SharedDayPage(session, activeDay, destination)
                            TogetherPage.MyDay -> if (inbox != null) PersonalDay(inbox, destination,
                                seed = session.dayImport, pick = session.dayPick, share = { item ->
                                    session.dayRoot = null
                                    session.expectedDay = null
                                    item.forChat(roundKey())?.let { session.review(it.text()) }
                                }, close = { session.home() })
                            TogetherPage.Arcade -> if (showGames) MessengerArcade(session, visible, timed, earlier, busy)
                                else TogetherHint("Games are hidden.")
                            TogetherPage.Money, TogetherPage.Customers -> if (inbox != null)
                                MessengerOfficeDialog(inbox, session.page == TogetherPage.Customers,
                                    close = { session.home() }, review = { session.review(it) })
                            TogetherPage.Controls -> {
                                TogetherTile(if (showGames) "Hide game shortcuts" else "Show game shortcuts",
                                    "Applies to this device. Scores are still readable.", action = toggleGames)
                                if (mute != null) TogetherTile("Notifications", "Mute or resume this conversation", action = mute)
                                if (privacy != null) TogetherTile("Chat privacy", "Manage what this chat can see", action = privacy)
                                TogetherTile("Discreet reader", "Cover messages while reading nearby") { session.page = TogetherPage.Reader }
                            }
                            TogetherPage.Game -> TogetherPlay(session.kind, session.key, thread?.results?.firstOrNull()?.card?.score) {
                                session.review(TogetherCard(session.kind, session.key, thread != null, it.toString()).body())
                            }
                            TogetherPage.Thread -> if (thread != null) TogetherBoard(session, thread)
                            TogetherPage.Compose -> TogetherPlan(session)
                            TogetherPage.Catch -> TogetherCatch(session)
                            TogetherPage.Find -> TogetherFind(visible, jump)
                            TogetherPage.Reader -> TogetherReader(visible)
                            TogetherPage.Data -> TogetherData(messages, session.original)
                            TogetherPage.Work -> TogetherWork(session)
                            TogetherPage.Share -> TogetherShare(session)
                            TogetherPage.Review -> {
                                TogetherHeading("To " + destination)
                                val preview = dayPost(session.prepared)
                                if (preview != null) {
                                    TogetherValue(preview.title + "\n" + if (preview.kind.list)
                                        preview.rows.joinToString("\n") { it.display() } else
                                        localStamp(preview.localCopy().time) + "\n" + preview.note)
                                    TogetherHint("The chat text includes a reference for this activity.")
                                } else TogetherValue(session.prepared)
                                val gameIssue = if (arcadePost(session.prepared) != null) arcadeReviewIssue(session.prepared, visible) else null
                                val conflict = !session.replaces && session.original.isNotEmpty()
                                val answered = thread?.card?.kind?.game == true && thread.mine != null
                                val blocked = when {
                                    !ready -> "The chat or draft changed. Close and check it before continuing."
                                    answered -> "You’ve already posted a score. Start a rematch for a new round."
                                    conflict -> "Your existing draft is safe. Finish it before starting a new message."
                                    session.expectedDay != null && activeDay?.current != session.expectedDay ->
                                        "Someone updated this list. Reopen it to check the latest changes."
                                    gameIssue != null -> gameIssue
                                    timed && isLifeActivity(session.prepared) -> "A message timer is active. Activities need ordinary messages. Your timer stays on."
                                    session.prepared.isBlank() || session.prepared.encodeToByteArray().size > 4096 ->
                                        "This text won’t fit in one message."
                                    else -> null
                                }
                                if (blocked != null) TogetherHint(blocked)
                                else TogetherHint(if (session.replaces) "This replaces your draft. Review it in chat before sending."
                                    else "This goes into the message box. Only you can press Send.")
                                Button(onClick = { place(session.prepared) }, enabled = blocked == null,
                                    modifier = Modifier.fillMaxWidth()) { Text("Use in chat") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TogetherHome(s: TogetherSession, threads: List<TogetherThread>, timed: Boolean, days: List<SharedDay>,
    destination: String, showGames: Boolean) {
    if (s.original.isNotEmpty()) TogetherTile("Check my draft", "Review contact details and tracking links", true) {
        s.page = TogetherPage.Share
    }
    if (s.original.isNotEmpty() || timed) TogetherHint(if (timed)
        "Your timer is on. You can practise games, but activity cards need an untimed message."
        else "Finish your draft before posting a separate activity.")
    TogetherHint("In " + destination)
    DayChoices(true) { choice ->
        s.dayDraft = null
        s.dayKind = choice
        s.key = roundKey()
        s.page = TogetherPage.DayEdit
    }
    if (LocalInbox.current != null) TogetherTile("My Day", "Your private organiser · choose an item to share") {
        s.page = TogetherPage.MyDay
    }
    TogetherTile("Shared here", days.size.toString() + " loaded · find older lists and dates") { s.page = TogetherPage.Board }
    days.firstOrNull()?.let { day ->
        TogetherTile(day.current.title, day.current.kind.label + " · " + day.current.localCopy().summary) { s.openDay(day) }
    }
    val due = threads.firstOrNull { showGames && it.mine == null && it.card.kind.game }
    if (due != null) TogetherTile("Your turn · " + due.card.kind.title, due.status, true) { s.open(due) }
    if (showGames) {
    TogetherHeading("Play a friend")
    TogetherTile("Arm wrestling", "Time five pulls to take the table", true) { s.create(TogetherKind.Arm) }
    TogetherTile("Target range", "A race for eight bullseyes", true) { s.create(TogetherKind.Range) }
    TogetherTile("Penalty shootout", "Beat the keeper from the spot", true) { s.create(TogetherKind.Goal) }
    TogetherTile("Game room", "Daily challenges, tournaments and more games", true) { s.page = TogetherPage.Arcade }
    }
    TogetherHeading("Make a plan")
    TogetherTile("Catch up", "Check who’s free or send a conversation starter") { s.page = TogetherPage.Catch }
    TogetherTile("Meet up", "Pick a time and collect replies") { s.create(TogetherKind.Meet) }
    TogetherTile("Team task", "Claim it, finish it or reopen it") { s.create(TogetherKind.Task) }
    TogetherTile("Quick decision", "Collect a yes, no or request to talk") { s.create(TogetherKind.Decide) }
    TogetherHeading("Chat tools")
    TogetherTile("Find & follow up", "Questions, links and messages that still need a reply") { s.page = TogetherPage.Find }
    TogetherTile("Share carefully", "Preview a cleaned link or mask contact details") { s.page = TogetherPage.Share }
    TogetherTile("Discreet reader", "Replace sender names and peek at one message at a time") { s.page = TogetherPage.Reader }
    TogetherTile("Chat controls", "Game shortcuts, privacy and notifications") { s.page = TogetherPage.Controls }
    if (LocalInbox.current != null) {
        TogetherTile("Money", "Bills, budgets and expenses · choose a summary to share") { s.page = TogetherPage.Money }
        TogetherTile("Customers", "Bookings and documents · review a copy before sharing") { s.page = TogetherPage.Customers }
    }
    TogetherTile("Business", "Itemised estimates and quick replies") { s.page = TogetherPage.Work }
    TogetherTile("Data use", "See attachment sizes and check the draft size") { s.page = TogetherPage.Data }
    if (threads.isNotEmpty()) {
        TogetherHeading("Recent activities in this chat")
        threads.filter { showGames || !it.card.kind.game }.take(20).forEach { t ->
            TogetherTile(t.card.kind.title, (if (t.card.kind.game) "" else t.card.value + " · ") + t.status) { s.open(t) }
        }
    }
    TogetherHint("Activities use the messages loaded here. Anyone in the chat can see posted replies. Deleted or expired messages don’t count.")
}

@Composable
private fun TogetherBoard(s: TogetherSession, t: TogetherThread) {
    TogetherHeading(t.card.kind.title)
    val kind = t.card.kind
    if (!kind.game) TogetherValue(t.card.value)
    Text(t.status, fontSize = 22.sp, color = VxWhite, fontWeight = FontWeight.Bold)
    if (kind.game) {
        if (t.mine == null) TogetherTile("Take my turn", "Play the same course on this phone", true) { s.page = TogetherPage.Game }
        TogetherTile("Start rematch", "New round with a fresh course") { s.create(kind) }
        TogetherHint("First score per player in the loaded chat. Friendly, self-reported scores. No official rankings.")
    } else {
        TogetherHint("Each person’s latest reply counts. Send an update if your answer changes.")
        kind.answers.forEach { answer ->
            val count = t.results.count { it.card.value == answer }
            TogetherTile(answer, "$count replies" + if (t.mine?.card?.value == answer) " · Your answer" else "") {
                s.review(TogetherCard(kind, t.card.key, true, answer).body())
            }
        }
    }
    t.results.forEach { row ->
        val who = if (row.message.own) "You" else row.message.sender
        TogetherValue(who + "\n" + row.card.value + if (kind.game) " pts" else "")
    }
}

@Composable
private fun TogetherCatch(s: TogetherSession) {
    TogetherTile("Free for a call?", "Let friends pick a good time", true) { s.create(TogetherKind.Call) }
    TogetherHeading("Start a conversation")
    listOf("What made you laugh today?", "What’s one thing I can take off your plate?",
        "Fancy a quick game?", "Just checking in. How did it go?", "Send me the best photo from your day.").forEach {
        TogetherTile(it, "Review message") { s.review(it) }
    }
}

@Composable
private fun TogetherPlan(s: TogetherSession) {
    val kind = s.kind
    var what by remember { mutableStateOf(if (kind == TogetherKind.Call) "Free for a call?" else "") }
    var whenAt by remember { mutableStateOf(ZonedDateTime.now().plusHours(1).withMinute(0).withSecond(0).withNano(0)) }
    TogetherHeading(kind.title)
    TogetherField(when (kind) {
        TogetherKind.Meet -> "What and where"
        TogetherKind.Task -> "What needs doing"
        else -> "Question"
    }, what, 64) { what = it }
    if (kind == TogetherKind.Meet) {
        TogetherValue(localStamp(whenAt.toInstant().toEpochMilli()))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { whenAt = whenAt.minusDays(1) }) { Text("− day") }
            TextButton(onClick = { whenAt = whenAt.plusDays(1) }) { Text("+ day") }
            TextButton(onClick = { whenAt = whenAt.minusMinutes(30) }) { Text("− 30m") }
            TextButton(onClick = { whenAt = whenAt.plusMinutes(30) }) { Text("+ 30m") }
        }
        TogetherHint("Your local time and UTC offset will be sent. No calendar access required.")
    }
    val value = what.trim() + if (kind == TogetherKind.Meet) " · " + localStamp(whenAt.toInstant().toEpochMilli()) else ""
    val later = kind != TogetherKind.Meet || whenAt.toInstant().toEpochMilli() > System.currentTimeMillis()
    if (!later) TogetherHint("Choose a future time.")
    TogetherHint(kind.answers.joinToString("   /   "))
    Button(onClick = {
        if (kind != TogetherKind.Meet || whenAt.toInstant().toEpochMilli() > System.currentTimeMillis())
            s.review(TogetherCard(kind, s.key, false, value).body())
    }, enabled = later && what.isNotBlank() && togetherLabel(value), modifier = Modifier.fillMaxWidth()) {
        Text("Review invitation")
    }
}

@Composable
private fun TogetherFind(messages: List<MessengerMessage>, jump: (String) -> Unit) {
    var filter by remember { mutableStateOf("Open") }
    var query by remember { mutableStateOf("") }
    val answered = messages.filter { it.own }.mapNotNull { it.replyToId }.toSet()
    TogetherField("Filter messages", query, 60) { query = it }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        listOf("Open", "Plans", "Links", "All").forEach { label ->
            TextButton(onClick = { filter = label }, contentPadding = PaddingValues(4.dp)) {
                Text(label, color = if (filter == label) glow else light, fontWeight = FontWeight.SemiBold)
            }
        }
    }
    if (filter == "Open") TogetherHint("Incoming questions without a direct reply from you. An ordinary chat response may have answered them.")
    if (filter == "Plans") TogetherHint("Possible tasks and dates in loaded messages. Jump to a message, then use Add to My Day to review it.")
    val rows = messages.asReversed().filter { m ->
        m.text.contains(query.trim(), ignoreCase = true) && when (filter) {
            "Open" -> !m.own && m.id !in answered && '?' in m.text
            "Plans" -> m.canBecomeDayItem() && daySuggestion(m.text) != null
            "Links" -> m.text.contains("https://", true) || m.text.contains("http://", true)
            else -> true
        }
    }
    TogetherHint(rows.size.toString() + " matches in loaded chat text. Tap to jump to a message.")
    rows.take(50).forEach { m -> TogetherTile(localStamp(m.timestampMillis), m.text) { jump(m.id) } }
    if (rows.size > 50) TogetherHint("Showing the latest 50. Refine your filter for earlier messages.")
}

@Composable
private fun TogetherReader(messages: List<MessengerMessage>) {
    var open by remember(messages) { mutableStateOf<String?>(null) }
    val aliases = messages.filterNot { it.own }.map { it.sender }.distinct()
    TogetherHint("Only on this screen. Names become numbers and likely contact details are masked. Wording can still identify people. Your identity in the chat stays the same.")
    TogetherHint("Tap to reveal one message. Tap again to cover it. The reader closes when you leave the app.")
    messages.takeLast(40).asReversed().forEach { m ->
        val name = if (m.own) "You" else "Person " + (aliases.indexOf(m.sender) + 1)
        val show = open == m.id
        Column(Modifier.fillMaxWidth().background(Color(0xFF162E4D), tile).clickable { open = if (show) null else m.id }
            .padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(name, color = glow, fontWeight = FontWeight.Bold)
            Text(if (show) readerText(m.text) else "Tap to reveal", color = if (show) VxWhite else light)
        }
    }
}

@Composable
private fun TogetherShare(s: TogetherSession) {
    val raw = s.original
    if (raw.isBlank()) {
        TogetherHint("Write a draft first, then open Together to check it before sending.")
        return
    }
    val clean = remember(raw) { cleanSharedText(raw) }
    val masked = remember(raw) { maskContacts(raw) }
    val both = remember(raw) { maskContacts(clean) }
    TogetherHeading("Original draft")
    TogetherValue(raw)
    TogetherHint("Only common email addresses, long numbers and campaign links are checked. Check every change. Mixed URL queries stay intact.")
    if (clean != raw) TogetherTile("Remove tracking fields", clean) { s.review(clean, true) }
    if (masked != raw) TogetherTile("Mask contact details", masked) { s.review(masked, true) }
    if (both != clean && both != masked) TogetherTile("Apply both", both) { s.review(both, true) }
    if (clean == raw && masked == raw) TogetherHint("No matching details detected. Names and other private information may still appear.")
    if (!raw.contains("||") && !raw.contains('\n') && raw == raw.trim() && raw.encodeToByteArray().size <= 4092)
        TogetherTile("Cover as a spoiler", "Readers can tap to reveal it. Older apps may show the full text.") {
            s.review("||" + raw + "||", true)
        }
}

@Composable
private fun TogetherWork(s: TogetherSession) {
    var label by remember { mutableStateOf("") }
    var count by remember { mutableStateOf("1") }
    var price by remember { mutableStateOf("") }
    var items by remember { mutableStateOf(listOf<QuotePart>()) }
    val next = quotePart(label, count, price)
    TogetherHeading("Build an estimate")
    TogetherField("Item", label) { label = it }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { TogetherField("Quantity", count, 4) { count = it } }
        Box(Modifier.weight(1.5f)) { TogetherField("Unit price (£)", price, 9) { price = it } }
    }
    Button(enabled = next != null && items.size < 8, onClick = {
        if (next != null) { items = items + next; label = ""; count = "1"; price = "" }
    }) { Text("Add item") }
    TogetherHint("Up to eight items. Use pounds and pence. Taxes and payments are not calculated.")
    items.forEachIndexed { i, item ->
        TogetherTile(item.label + " · " + pounds(item.total), "Remove item " + (i + 1)) {
            items = items.filterIndexed { index, _ -> index != i }
        }
    }
    val estimate = quoteText(items)
    if (estimate != null) {
        TogetherValue(estimate)
        Button(onClick = { s.review(estimate) }, enabled = label.isBlank() && price.isBlank()) { Text("Review estimate") }
    }
    TogetherHeading("Quick replies")
    listOf("Thanks for getting in touch. What date, location and quantity do you have in mind?",
        "Is there anything you’d like me to change in the estimate?",
        "Thanks for confirming. I’ll send over the next steps.").forEach { reply ->
        TogetherTile(reply, "Edit in chat before sending") { s.review(reply) }
    }
}

@Composable
private fun TogetherData(messages: List<MessengerMessage>, draft: String) {
    val files = messages.mapNotNull { m ->
        m.attachment?.takeIf { !it.viewOnce && !m.waitingForRead && m.openWindowMillis == 0L &&
            m.expiresAt == null && !m.openedHere && m.delivery in setOf(MessengerDelivery.Received, MessengerDelivery.Sent) }
    }
    val bytes = files.sumOf { it.size.toLong().coerceIn(0L, MAX_ATTACHMENT_BYTES.toLong()) }
    TogetherHeading("Loaded attachments")
    TogetherValue(files.size.toString() + " files · " + dataAmount(bytes))
    TogetherHint("Combined file sizes. Actual network use depends on what you download, encryption and retries.")
    TogetherHeading("Current text")
    TogetherValue(draft.encodeToByteArray().size.toString() + " of 4096 bytes")
    TogetherHint("For a smaller JPEG, attach one photo and choose Data saver in the review. You’ll see the size before you send.")
}

@Composable
internal fun TogetherShortcut(enabled: Boolean, games: Boolean, open: () -> Unit) {
    IconButton(onClick = open, enabled = enabled,
        modifier = Modifier.padding(bottom = 4.dp).size(48.dp),
        colors = IconButtonDefaults.iconButtonColors(containerColor = Color(0xFF154278),
            contentColor = Color(0xFFBEE2FF))) {
        androidx.compose.material3.Icon(if (games) androidx.compose.material.icons.Icons.Outlined.Star
            else androidx.compose.material.icons.Icons.Outlined.DateRange, "Together · play and plan", Modifier.size(24.dp))
    }
}
