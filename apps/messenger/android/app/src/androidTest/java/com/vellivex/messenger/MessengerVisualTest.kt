package com.vellivex.messenger

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Calendar
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in screenshots of fictional content in the Compose test activity. No application window is captured. */
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class MessengerVisualTest {
    @get:Rule val compose = createComposeRule()

    private enum class Screen(val file: String) {
        SignIn("sign-in"), Inbox("inbox"), Select("select"), Chat("chat"), Calls("calls"), Quiet("quiet"), Requests("requests"), Empty("empty"),
        Gif("gif"), Move("move")
    }

    private val owner = "@rowan:example.test"
    private val joined = MessengerMembership.Joined
    private fun direct(id: String, name: String) = MessengerRoom(
        "!$id:example.test", name, "@$id:example.test", joined, encrypted = true, peerVerified = true,
        contactKeyRevision = ContactKeyRevision("fixture-$id"), automaticReady = true,
    )

    private val ivy = direct("ivy", "Ivy Bennett").copy(pinned = true)
    private val kit = direct("kit", "Kit Morgan").copy(unread = true)
    private val bea = direct("bea", "Beatrice Lane")
    private val walkers = MessengerRoom(
        "!walks:example.test", "Sunday walkers", null, joined, encrypted = true, peerVerified = true,
        isGroup = true, canReadHistory = true, unread = true,
        members = listOf(
            MessengerGroupMember(owner, joined, true, "\$joined-rowan", "Rowan Hill"),
            MessengerGroupMember(requireNotNull(ivy.peerId), joined, true, "\$joined-ivy", ivy.title),
            MessengerGroupMember(requireNotNull(kit.peerId), joined, true, "\$joined-kit", kit.title),
        ),
    )
    private val state = MessengerState(
        userId = owner, connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready,
        rooms = listOf(ivy, walkers, kit, bea, direct("leila", "Leila Shaw"), direct("milo", "Milo Hart"),
            direct("nia", "Nia Ellis").copy(membership = MessengerMembership.Invited, peerVerified = false, automaticReady = false,
                contactKeyRevision = null)),
    )
    private val local = PersonalInbox(
        name = "Rowan Hill", folders = mapOf("Weekends" to setOf(ivy.id, walkers.id, kit.id)),
        separateRequests = true, privateContacts = mapOf(requireNotNull(bea.peerId) to
            PrivateContact(requireNotNull(bea.contactKeyRevision).localReference(), "Auntie Bea", "")),
    )

    private fun conversation(): MessengerState {
        val start = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 9)
            set(Calendar.MINUTE, 12)
        }.timeInMillis
        fun line(minute: Int, own: Boolean, text: String) = MessengerMessage(
            id = "\$line-$minute", sender = if (own) owner else requireNotNull(ivy.peerId), text = text,
            timestampMillis = start + minute * 60_000L, own = own, deviceDelivered = own, automaticProtected = true,
            delivery = if (own) MessengerDelivery.Sent else MessengerDelivery.Received,
        )
        return state.copy(selectedRoomId = ivy.id, messages = listOf(
            line(0, false, "Still up for a walk on Sunday?"),
            line(1, true, "Definitely! Shall we take the path by the river?"),
            line(3, false, "Perfect. Meet by the old bridge at ten?"),
            line(4, true, "See you there. I’ll bring coffee.").copy(reactions = listOf(MessengerReaction("❤️", 1, false))),
            line(6, false, "I’ll bring the cinnamon buns!"),
        ))
    }

    // Only fictional, locally constructed Compose content can enter the design report.
    // The production Activity, any existing account, real PIN and saved media are never used.
    @Test fun phoneLayoutReview() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val width = InstrumentationRegistry.getArguments().getString("visualWidth").orEmpty()
        assumeTrue(width.isNotEmpty())
        require(width in listOf("320", "390"))
        val output = File(context.noBackupFilesDir, "design-review")
        check(output.isDirectory || output.mkdirs())
        val store = MessengerAppLockStore(context, "layout-" + UUID.randomUUID())
        val thread = conversation()
        val samples = listOf("lock", "large-lock", "welcome", "inbox", "chat")
        val previews = listOf(ivy to "See you at ten!", kit to "Still up for a walk?", bea to "Thank you!").associate { (room, text) ->
            val now = System.currentTimeMillis()
            val msg = MessengerMessage("\$fixture", requireNotNull(room.peerId), text, now - 60000L, false,
                MessengerDelivery.Received)
            room.id to requireNotNull(InboxRecent.from(owner, room, msg, MessengerSafetyPolicy(), showText = true, now = now))
        }
        var sample by mutableStateOf(samples.first())
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            val config = androidx.compose.ui.platform.LocalConfiguration.current
            val scale = if (sample == "large-lock") 1.65f else 1f
            val adjusted = androidx.compose.runtime.remember(config, scale) {
                android.content.res.Configuration(config).also { it.fontScale = scale }
            }
            CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, scale),
                androidx.compose.ui.platform.LocalConfiguration provides adjusted
            ) {
                VxTheme {
                    Surface(Modifier.fillMaxSize().clipToBounds().testTag("layout-sample"), color = VxInk) {
                        key(sample) {
                            when (sample) {
                                "lock", "large-lock" -> MessengerLockedScreen(store, true, {}, {},
                                    { error("The design fixture never accepts a PIN") }, {})
                                "welcome" -> SignInContent(state = MessengerState(), reset = {}, nearby = {})
                                "inbox" -> Inbox(state, {}, {}, {}, {}, {}, recent = previews)
                                else -> Chat(thread, back = {}, send = { _, _ -> }, retry = {},
                                    verify = {}, join = {}, callControls = { MessengerCallControls(thread) {} },
                                    media = ChatMediaActions(attach = {}, preview = {}, save = {}),
                                    actions = MessengerChatActions(reply = { _, _, _ -> }, react = { _, _, _ -> }))
                            }
                        }
                    }
                }
            }
        }
        for (page in samples) {
            compose.runOnIdle { sample = page }
            compose.waitForIdle()
            if (page.endsWith("lock")) {
                fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
                    .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val input = bounds("app_lock_pin")
                val mark = bounds("app_lock_logo")
                val button = bounds("app_lock_submit")
                check(input.bottom <= mark.top && mark.bottom <= button.top && mark.height > 0f)
                check(kotlin.math.abs(input.center.x - mark.center.x) < 3f)
            }
            val bitmap = compose.onNodeWithTag("layout-sample", useUnmergedTree = true)
                .captureToImage().asAndroidBitmap()
            check(bitmap.height > bitmap.width && bitmap.width == width.toInt() * 2)
            File(output, "$page-$width.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }

    @Test fun syntheticPhoneScreens() {
        val width = InstrumentationRegistry.getArguments().getString("visualWidth").orEmpty()
        assumeTrue(width.isNotEmpty())
        require(width == "320" || width == "390")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pixels = (width.toInt() * context.resources.displayMetrics.density).roundToInt()
        val output = File(context.noBackupFilesDir, "visual-fixtures")
        check(output.isDirectory || output.mkdirs())
        val repository = MatrixRepository(context, "visual-${UUID.randomUUID()}",
            newSdkClientBuilder = { error("Visual tests must stay offline") })
        try {
            val inbox = InboxController(owner, repository, initial = local) { error("Unexpected account operation") }
            val drafts = MessengerTextDrafts(owner)
            drafts.sync(requireNotNull(kit.textDraftAudience(owner)),
                MessengerTextDraftEditor().apply { text = "Only in the composer" }, drafts.generation,
                ChatTimerChoice(null), false, false, false)
            val thread = conversation()
            val now = System.currentTimeMillis()
            fun recent(room: MessengerRoom, minutes: Int, text: String, sender: String = requireNotNull(room.peerId)):
                Pair<String, InboxRecent> {
                val message = MessengerMessage("\$recent-$minutes", sender, text, now - minutes * 60_000L,
                    sender == owner, if (sender == owner) MessengerDelivery.Sent else MessengerDelivery.Received)
                return room.id to requireNotNull(InboxRecent.from(owner, room, message,
                    MessengerSafetyPolicy(), showText = true, now = now))
            }
            val summaries = mapOf(
                recent(ivy, 2, thread.messages.last().text),
                recent(walkers, 8, "All set for Sunday!", requireNotNull(kit.peerId)),
                recent(kit, 25, "Do you still need a lift?"),
                recent(bea, 84, "See you at six", owner),
                recent(state.rooms.first { it.title == "Leila Shaw" }, 190, "I’ll send the route"),
                recent(state.rooms.first { it.title == "Milo Hart" }, 1500, "Great photo!"),
            )
            val shortcuts = listOf(ivy.id, walkers.id, kit.id)
            val calls = state.rooms.filter { it.permitsCallLink() }
                .sortedWith(compareBy<MessengerRoom> { shortcuts.indexOf(it.id).takeIf { n -> n >= 0 } ?: 99 }
                    .thenBy { it.title })
            check(walkers in calls)
            var screen by mutableStateOf(Screen.SignIn)
            compose.setContent {
                VxTheme {
                    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Surface(Modifier.fillMaxSize().clipToBounds().testTag("visual-fixture"),
                            color = MaterialTheme.colorScheme.background,
                            contentColor = MaterialTheme.colorScheme.onBackground) {
                            CompositionLocalProvider(LocalInbox provides if (screen == Screen.SignIn) null else inbox,
                                LocalTextDrafts provides drafts) {
                                key(screen) {
                                    when (screen) {
                                        Screen.SignIn -> SignInContent(state = MessengerState(), reset = {}, nearby = {})
                                        Screen.Inbox, Screen.Select, Screen.Requests, Screen.Empty -> Inbox(
                                            if (screen == Screen.Empty) state.copy(rooms = emptyList()) else state,
                                            profile = {}, newChat = {}, nearby = {}, open = {}, refresh = {}, recent = summaries)
                                        Screen.Chat -> Chat(thread, back = {}, send = { _, _ -> }, retry = {},
                                            verify = {}, join = {}, callControls = { MessengerCallControls(thread) {} },
                                            media = ChatMediaActions(attach = {}, preview = {}, save = {}),
                                            actions = MessengerChatActions(reply = { _, _, _ -> }, react = { _, _, _ -> }))
                                        Screen.Gif -> GifGallery(StickerBook(), false, false, {}, {}, {})
                                        Screen.Move -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
                                            HistoryPhoneGuide(true, true, {}, {}, {})
                                        }
                                        Screen.Quiet -> QuietHoursEditor(QuietHours(), close = {}, save = {})
                                        Screen.Calls -> VxCallsContent(rooms = calls, online = true, shortcuts = shortcuts,
                                            services = CallServices.Three)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            for (next in Screen.entries) {
                compose.runOnIdle {
                    inbox.choose(if (next == Screen.Requests) InboxView.Requests else InboxView.All)
                    screen = next
                }
                compose.waitForIdle()
                when (next) {
                    Screen.Inbox -> {
                        compose.onNodeWithText(walkers.title).assertIsDisplayed()
                        compose.onNodeWithText(thread.messages.last().text).assertIsDisplayed()
                        compose.onNodeWithText("Only in the composer").assertDoesNotExist()
                    }
                    Screen.Select -> {
                        compose.onNodeWithText(ivy.title).performTouchInput { longClick() }
                        compose.onNodeWithText(walkers.title).performClick()
                        compose.onNodeWithText("2 selected").assertIsDisplayed()
                        compose.onNodeWithText("Read").assertIsDisplayed()
                    }
                    Screen.Chat -> {
                        compose.onNodeWithContentDescription("Send message").assertIsDisplayed()
                        compose.onNodeWithText(thread.messages.last().text).assertIsDisplayed()
                    }
                    Screen.Requests -> compose.onNodeWithText("Review request").assertIsDisplayed()
                    Screen.Empty -> compose.onNodeWithContentDescription("Search chats").assertIsDisplayed()
                    Screen.Quiet -> compose.onNodeWithText("Quiet hours").assertIsDisplayed()
                    Screen.Calls -> compose.onNodeWithText("New call group").assertIsDisplayed()
                    Screen.Gif -> compose.onNodeWithText("Back to attachments").assertIsDisplayed()
                    Screen.Move -> compose.onNodeWithText("Move to another phone").assertIsDisplayed()
                    Screen.SignIn -> Unit
                }
                val bitmap = compose.onNodeWithTag("visual-fixture", useUnmergedTree = true)
                    .captureToImage().asAndroidBitmap()
                check(bitmap.width == pixels && bitmap.height > bitmap.width) {
                    "Expected a ${width}dp portrait viewport, got ${bitmap.width} × ${bitmap.height} px"
                }
                File(output, "${next.file}-$width.png").outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        } finally {
            runBlocking { repository.close() }
        }
    }
}
