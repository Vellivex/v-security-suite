package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerTextDraftsTest {
    private val me = "@me:example.test"
    private val peer = "@contact:example.test"
    private val direct = MessengerRoom("!test:example.test", "Contact", peer, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("first"))
    private val notes = direct.copy(id = "!notes:example.test", peerId = null, contactKeyRevision = null, selfNotes = true)
    private val group = direct.copy(id = "!group:example.test", peerId = null, contactKeyRevision = null,
        isGroup = true, canReadHistory = true, members = listOf(me, peer).mapIndexed { n, id ->
            MessengerGroupMember(id, MessengerMembership.Joined, true, "\$join$n")
        })
    private val state = MessengerState(userId = me, recovery = MessengerRecovery.Ready,
        connection = MessengerConnection.Synced, rooms = listOf(direct, notes, group))
    private var clock = 100L
    private val drafts = MessengerTextDrafts(me) { clock }

    private fun open(room: MessengerRoom = direct, editor: MessengerTextDraftEditor = MessengerTextDraftEditor(),
        timer: ChatTimerChoice? = ChatTimerChoice(null), reply: Boolean = false, once: Boolean = false,
        imported: Boolean = false, generation: Int = drafts.generation): MessengerTextDraftEditor {
        drafts.sync(requireNotNull(room.textDraftAudience(me)), editor, generation, timer, reply, once, imported)
        return editor
    }

    private fun write(body: String, room: MessengerRoom = direct) =
        open(room, MessengerTextDraftEditor().apply { text = body })

    @Test fun restoresByAudienceWithoutCopyingBodyIntoStatusOrLogs() {
        val text = " Unfinished\nmessage 👋 "
        val editor = write(text)
        write("my list", notes)
        write("group plans", group)
        assertTrue(drafts.has(direct))
        assertEquals(text, open(direct.copy(title = "Renamed", unread = true, pinned = true)).text)
        assertEquals("my list", open(notes).text)
        assertEquals("group plans", open(group.copy(members = group.members.reversed())).text)
        assertFalse(editor.revision.toString().contains(text))
        assertFalse(direct.textDraftAudience(me).toString().contains(peer))
        assertEquals("", open(direct.copy(id = "!different:example.test")).text)
    }

    @Test fun acceptanceFollowsExactRevisionAcrossNavigationButNeverRemovesANewerEdit() {
        val first = requireNotNull(write("message").revision)
        val restored = open()
        first.clear()
        assertFalse(drafts.has(direct))
        assertEquals("", restored.text)
        assertEquals("", open().text)
        val second = requireNotNull(write("message").revision)
        val next = open()
        next.text = "message plus"
        next.text = "message"
        open(editor = next)
        second.clear()
        assertTrue(drafts.has(direct))
        assertEquals("message", open().text)
    }

    @Test fun loadingATimerNeverRestoresEarlyOrOverwritesTyping() {
        write("old")
        val loading = open(timer = null)
        assertEquals("", loading.text)
        assertTrue(drafts.has(direct))
        loading.text = "typed before load"
        open(editor = loading, timer = null)
        assertFalse(drafts.has(direct))
        open(editor = loading)
        assertEquals("typed before load", open().text)
        val timed = open(timer = ChatTimerChoice(ChatExpiry.Day))
        assertEquals("", timed.text)
        assertFalse(drafts.has(direct))
    }

    @Test fun accountTimerPurgesInheritedDraftsAndPreservesExplicitChatOptOut() {
        val inherited = write("inherited")
        val separate = write("chat override", notes)
        drafts.sync(requireNotNull(notes.textDraftAudience(me)), separate, drafts.generation, ChatTimerChoice(null),
            reply = false, timerOverride = false, imported = false, inheritsAccountTimer = false)
        drafts.discardInherited()
        assertEquals("", inherited.text)
        assertFalse(drafts.has(direct))
        assertTrue(drafts.has(notes))
        assertEquals("chat override", separate.text)
        val timed = PersonalTextTimers(ChatTimerChoice(ChatExpiry.Day), null)
        open(editor = write("timed"), timer = timed.effective)
        assertFalse(drafts.has(direct))
    }

    @Test fun repliesEditedSharesExplicitOffAndNonOrdinaryTextAreNotRetained() {
        val editor = write("plain")
        open(editor = editor, reply = true)
        assertEquals("plain", editor.text)
        assertFalse(drafts.has(direct))
        open(editor = write("next"), once = true)
        assertFalse(drafts.has(direct))
        open(editor = write("replacement"), imported = true)
        assertFalse(drafts.has(direct))
        write("é".repeat(2048))
        assertTrue(drafts.has(direct))
        for (body in listOf("", "   \t", "é".repeat(2049), "x".repeat(4097))) {
            write(body)
            assertFalse(drafts.has(direct))
        }
    }

    @Test fun trustAccessAndTimerChangesPurgeHeldRevisionsEvenIfRoomLaterReturns() {
        for (changed in listOf(direct.copy(peerVerified = false), direct.copy(encrypted = false),
            direct.copy(membership = MessengerMembership.Invited), direct.copy(canPost = false),
            direct.copy(peerId = "@other:example.test"), direct.copy(contactKeyChanged = true),
            direct.copy(contactKeyRevision = null), direct.copy(contactKeyRevision = ContactKeyRevision("second")),
            direct.copy(contactComparison = ContactComparison.Changed), direct.copy(sharedTextMillis = 60_000L),
            direct.copy(sharedTimerUnavailable = true))) {
            val editor = write("discard")
            assertFalse(drafts.has(changed))
            drafts.prune(state.copy(rooms = listOf(changed)))
            assertEquals("", editor.text)
            assertEquals("", open().text)
        }
        write("gone")
        drafts.prune(state.copy(rooms = emptyList()))
        assertFalse(drafts.has(direct))
        write("waiting")
        write("other", notes)
        drafts.prune(state.copy(verification = MessengerVerification(peer, MessengerVerificationStage.Compare)))
        assertFalse(drafts.has(direct))
        assertTrue(drafts.has(notes))
    }

    @Test fun groupsRequireMatchingVerifiedJoinsAndSync() {
        val member = group.members.last()
        for (changed in listOf(member.copy(verified = false), member.copy(membershipEvent = null),
            member.copy(membershipEvent = "\$rejoined"), member.copy(membership = MessengerMembership.Invited))) {
            write("group", group)
            val updated = group.copy(members = listOf(group.members.first(), changed))
            assertFalse(drafts.has(updated))
            drafts.prune(state.copy(rooms = listOf(updated)))
            assertFalse(drafts.has(group))
        }
        write("group", group)
        drafts.prune(state.copy(connection = MessengerConnection.Offline))
        assertFalse(drafts.has(group))
    }

    @Test fun expiryIsBasedOnLastEditAndCapacityEvictsOldest() {
        val saved = write("expiring")
        clock += TEXT_DRAFT_LIFETIME - 1
        assertEquals("expiring", open().text)
        clock++
        assertFalse(drafts.has(direct))
        assertEquals("", open().text)
        assertEquals("", saved.text)
        write("oldest")
        repeat(TEXT_DRAFT_LIMIT) {
            clock++
            write("draft $it", direct.copy(id = "!room$it:example.test"))
        }
        assertFalse(drafts.has(direct))
        assertTrue(drafts.has(direct.copy(id = "!room0:example.test")))
    }

    @Test fun lockLogoutRecoveryAndAccountChangesRejectStaleEditors() {
        for (invalid in listOf(null, state.copy(userId = peer), state.copy(recovery = MessengerRecovery.Checking),
            state.copy(connection = MessengerConnection.SignedOut))) {
            val generation = drafts.generation
            val editor = write("before")
            if (invalid == null) drafts.clear() else drafts.prune(invalid)
            assertEquals("", editor.text)
            editor.text = "late event"
            open(editor = editor, generation = generation)
            assertFalse(drafts.has(direct))
        }
        val foreign = requireNotNull(notes.textDraftAudience(peer))
        drafts.sync(foreign, MessengerTextDraftEditor().apply { text = "different owner" },
            drafts.generation, ChatTimerChoice(null), reply = false, timerOverride = false, imported = false)
        assertFalse(drafts.has(notes))
    }
}
