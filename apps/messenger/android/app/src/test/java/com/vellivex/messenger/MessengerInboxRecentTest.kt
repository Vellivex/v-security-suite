package com.vellivex.messenger

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class MessengerInboxRecentTest {
    private val owner = "@owner:example.test"
    private val peer = "@kit:example.test"
    private val now = Instant.parse("2026-12-22T10:20:50Z").toEpochMilli()
    private val room = MessengerRoom("!test:example.test", "Kit", peer, MessengerMembership.Joined, true, true,
        contactKeyRevision = ContactKeyRevision("verified"))
    private val group = room.copy(peerId = null, isGroup = true, canReadHistory = true,
        contactKeyRevision = null, members = listOf(
            MessengerGroupMember(owner, MessengerMembership.Joined, true, "\$one"),
            MessengerGroupMember(peer, MessengerMembership.Joined, true, "\$two", "Kit"),
        ))
    private val item = MessengerMessage("\$event", peer, "**Ready**\n for a walk?\u202e", now - 5000,
        own = false, delivery = MessengerDelivery.Received)
    private val policy = MessengerSafetyPolicy()
    private fun recent(row: MessengerMessage = item, chat: MessengerRoom = room,
        rules: MessengerSafetyPolicy = policy, show: Boolean = true) =
        InboxRecent.from(owner, chat, row, rules, show, now)

    @Test fun deliveredContentIsOneLineAndHiddenModeKeepsOnlyTheSortTimeAndAccessChecks() {
        val visible = requireNotNull(recent())
        assertEquals("Ready for a walk?", visible.line)
        assertNull(visible.author)
        assertEquals("Kit", requireNotNull(recent(chat = group)).author)
        assertFalse(visible.toString().contains("Ready"))
        val mine = item.copy(sender = owner, own = true, delivery = MessengerDelivery.Sent)
        assertEquals("You", requireNotNull(recent(mine)).author)
        val hidden = requireNotNull(recent(mine, show = false))
        assertNull(hidden.author)
        assertNull(hidden.line)
        assertEquals(visible.time, hidden.time)
        val long = requireNotNull(recent(item.copy(text = "A".repeat(119) + "👋"))).line.orEmpty()
        assertEquals(119, long.length)
        assertTrue(Charsets.UTF_8.newEncoder().canEncode(long))
    }

    @Test fun timersSpoilersAndViewOnceNeverReturnTheirActualBody() {
        assertEquals("Spoiler", requireNotNull(recent(item.copy(text = "**||secret||**"))).line)
        val media = MessengerAttachment(MessengerAttachmentKind.Image, "secret.jpg", "image/jpeg", 150L, viewOnce = true)
        val one = requireNotNull(recent(item.copy(attachment = media)))
        assertEquals("View-once media", one.line)
        assertNull(one.author)
        assertEquals("Photo", requireNotNull(recent(item.copy(attachment = media.copy(viewOnce = false)))).line)
        val timed = requireNotNull(recent(item.copy(expiresAt = now + 150)))
        assertEquals("Disappearing message", timed.line)
        assertTrue(timed.current(owner, room, policy, null, now + 149))
        assertFalse(timed.current(owner, room, policy, null, now + 150))
        assertNull(recent(item.copy(expiresAt = now)))
        val local = policy.copy(incomingTimers = IncomingTimers().change(room.id, ChatExpiry.Day, now - 6000))
        assertEquals("Disappearing message", requireNotNull(recent(rules = local)).line)
    }

    @Test fun revokedChatsChangedKeysAndHiddenRowsLoseTheirTimestampAsWellAsTheirText() {
        val verified = requireNotNull(recent())
        for (unsafe in listOf(room.copy(peerVerified = false), room.copy(contactKeyChanged = true),
            room.copy(encrypted = false), room.copy(contactComparison = ContactComparison.Unavailable),
            room.copy(membership = MessengerMembership.Invited), room.copy(contactKeyRevision = null))) {
            assertFalse(unsafe.inboxReadable(owner))
            assertFalse(verified.current(owner, unsafe, policy, null, now))
            assertNull(recent(chat = unsafe))
        }
        for (rules in listOf(policy.hide(room.id, item.id), policy.clear(room.id, item.timestampMillis),
            policy.phoneBlock(peer, false, true), policy.phoneBlock(room.id, true, true))) {
            assertNull(recent(rules = rules))
            assertFalse(verified.current(owner, room, rules, null, now))
        }
        assertFalse(verified.current(peer, room, policy, null, now))
        assertFalse(verified.current(owner, room, policy, peer, now))
        assertFalse(verified.current(owner, room.copy(contactKeyRevision = ContactKeyRevision("changed")), policy, null, now))
        for (bad in listOf(item.copy(id = "pending"), item.copy(own = true), item.copy(sender = owner),
            item.copy(sender = "@unknown:example.test"), item.copy(timestampMillis = now + 30_001),
            item.copy(delivery = MessengerDelivery.Failed), item.copy(delivery = MessengerDelivery.Queued)))
            assertNull(recent(bad))
    }

    @Test fun groupPreviewsRequireTheSameVerifiedMembership() {
        val verified = requireNotNull(recent(chat = group))
        val member = group.members.last()
        val me = group.members.first()
        for (bad in listOf(group.copy(canReadHistory = false),
            group.copy(members = listOf(me, member.copy(verified = false))),
            group.copy(members = listOf(me, member.copy(membership = MessengerMembership.Invited))),
            group.copy(members = listOf(member, member)))) {
            assertFalse(verified.current(owner, bad, policy, null, now))
            assertNull(recent(chat = bad))
        }
        val rejoined = group.copy(members = listOf(me, member.copy(membershipEvent = "\$next")))
        assertFalse(verified.current(owner, rejoined, policy, null, now))
        assertNull(recent(chat = group, rules = policy.phoneBlock(peer, false, true)))
        assertNull(recent(item.copy(sender = "@other:example.test"), group))
    }

    @Test fun cachedGroupPreviewsAreInvalidatedByLocalLimitsAndFirstReads() {
        val file = item.copy(attachment = MessengerAttachment(MessengerAttachmentKind.Image, "photo.jpg", "image/jpeg", 8L))
        val mine = item.copy(sender = owner, own = true, delivery = MessengerDelivery.Sent)
        val rules = IncomingTimers().change(group.id, null, now - 6_000L, afterReading = ChatExpiry.Hour)
            .changeMedia(group.id, ChatExpiry.Day, now - 6_000L)
        val restricted = policy.copy(incomingTimers = rules)
        assertFalse(requireNotNull(recent(item, group)).current(owner, group, restricted, null, now))
        assertFalse(requireNotNull(recent(file, group)).current(owner, group, restricted, null, now))
        assertTrue(requireNotNull(recent(mine, group)).current(owner, group, restricted, null, now))
        val waiting = requireNotNull(recent(item, group, restricted))
        assertEquals("Disappearing message", waiting.line)
        val started = policy.copy(incomingTimers = rules.startReading(group, listOf(item), now))
        assertFalse(waiting.current(owner, group, started, null, now))
        val read = requireNotNull(recent(item, group, started))
        assertFalse(read.current(owner, group, started, null, now + ChatExpiry.Hour.millis))
    }

    @Test fun learningASharedLimitRevokesOldPreviewsAndMasksBothSidesAfterSwitchingOff() {
        val timer = SharedTextTimer("\$on", now - 6_000L, ChatExpiry.Hour)
        val off = SharedTextTimer("\$off", now - 4_000L, null)
        val mine = item.copy(sender = owner, own = true, delivery = MessengerDelivery.Sent)
        val media = MessengerAttachment(MessengerAttachmentKind.Image, "secret.jpg", "image/jpeg", 8L)
        for (chat in listOf(room, group)) {
            val changed = policy.withSharedTimer(chat.id, timer).withSharedTimer(chat.id, off)
            for (row in listOf(item, mine, item.copy(attachment = media), mine.copy(attachment = media))) {
                val cached = requireNotNull(recent(row, chat))
                assertFalse(cached.current(owner, chat, changed, null, now))
                val masked = requireNotNull(recent(row, chat, changed))
                assertEquals("Disappearing message", masked.line)
                assertNull(masked.author)
                assertNull(inboxProjection(owner, chat, row, changed, preview = false, now = now))
                val projection = requireNotNull(inboxProjection(owner, chat, row, changed, preview = true, now = now))
                assertEquals("", projection.text)
                assertTrue(projection.attachment?.name.isNullOrEmpty())
                assertFalse(masked.current(owner, chat, changed, null, row.timestampMillis + ChatExpiry.Hour.millis))
            }
        }
    }

    @Test fun pinnedChatsStayFirstAndTimeOrdersTheRestEvenWithHiddenText() {
        val pin = room.copy(id = "pin", pinned = true)
        val later = room.copy(id = "later")
        val empty = room.copy(id = "empty")
        val activity = mapOf(room.id to requireNotNull(recent()),
            later.id to requireNotNull(recent(item.copy(timestampMillis = now), later, show = false)))
        assertEquals(listOf(pin, later, room, empty), orderInboxRooms(listOf(empty, room, later, pin), activity))
        val zone = ZoneId.of("Europe/London")
        fun label(offset: Long) = inboxTimeLabel(now - offset, now, zone, Locale.UK)
        assertEquals("10:20", label(0))
        assertEquals("Yesterday", label(86_400_000L))
        assertEquals("Sun", label(2 * 86_400_000L))
        assertEquals("15 Dec", label(7 * 86_400_000L))
    }

    @Test fun existingEncryptedInboxEncodingCanSaveOnlyThePrivacyPreference() {
        val original = PersonalInbox(name = "Member").editFolder(null, "Friends", setOf(room.id))
        assertFalse(PersonalInbox.parse(original.serialize()).hideInboxPreviews)
        val hidden = original.copy(hideInboxPreviews = true)
        assertEquals(hidden, PersonalInbox.parse(hidden.serialize()))
        assertFalse(hidden.serialize().decodeToString().contains("Ready"))
        val invalid = org.json.JSONObject(hidden.serialize().decodeToString()).put("hideInboxPreviews", "false")
        assertTrue(runCatching { PersonalInbox.parse(invalid.toString().encodeToByteArray()) }.isFailure)
    }
}
