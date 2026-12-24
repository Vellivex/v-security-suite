package com.vellivex.messenger

import org.junit.Test
import org.junit.Assert.*

class MessengerInboxTest {
    private val a = MessengerRoom("a", "Kit", "@kit:example.test", MessengerMembership.Joined, true, true, unread = true)
    private val b = a.copy(id = "b", title = "Other", unread = false)
    private val c = a.copy(id = "c", title = "Old", archived = true)
    private val d = a.copy(id = "d", title = "Team", peerId = null, isGroup = true)
    private val all = listOf(a,b,c,d)
    private val ownerId = "@local:example.test"
    private val invite = a.copy(id = "!invite:example.test", membership = MessengerMembership.Invited,
        peerId = "@requester:example.test", peerVerified = false)
    private val inviterId = requireNotNull(invite.peerId)
    private val inviter = MessengerGroupMember(inviterId, MessengerMembership.Joined, true)
    private val local = MessengerGroupMember(ownerId, MessengerMembership.Joined, true)
    private val groupInvite = d.copy(id = "!pending:example.test", membership = MessengerMembership.Invited,
        peerVerified = false, members = listOf(inviter, local.copy(membership = MessengerMembership.Invited)))

    @Test fun requestsCanBeKeptOutOfAllOtherViewsWithoutLosingSearchOrDecline() {
        val plain = invite.copy(id = "!plain:example.test", encrypted = false, archived = true)
        val requests = listOf(invite, groupInvite, plain)
        val rooms = all + requests
        val folder = rooms.map { it.id }.toSet()
        assertEquals(requests, visibleInboxRooms(rooms, InboxView.Requests, folder, ""))
        assertEquals(requests, visibleInboxRooms(rooms, InboxView.Requests, folder, "@REQUESTER", separateRequests = true))
        assertTrue(visibleInboxRooms(rooms, InboxView.All, folder, "").contains(invite))
        assertTrue(visibleInboxRooms(rooms, InboxView.Groups, folder, "").contains(groupInvite))
        for (filter in InboxView.entries - InboxView.Requests) {
            assertEquals(visibleInboxRooms(all, filter, folder, ""),
                visibleInboxRooms(rooms, filter, folder, "", separateRequests = true))
            assertTrue(visibleInboxRooms(rooms, filter, folder, inviterId, separateRequests = true).isEmpty())
        }
        val accepted = invite.copy(membership = MessengerMembership.Joined)
        assertEquals(listOf(accepted), visibleInboxRooms(listOf(accepted), InboxView.All, folder, "", separateRequests = true))
        assertTrue(visibleInboxRooms(listOf(accepted), InboxView.Requests, folder, "").isEmpty())
    }

    @Test fun oldLocalFoldersSurviveTheRequestsSettingAndMalformedPreferencesDoNotDisableIt() {
        val legacy = PersonalInbox(folders = mapOf("Requests" to setOf("a")), name = "Display name")
        assertFalse(PersonalInbox.parse(legacy.serialize()).separateRequests)
        val separate = legacy.copy(separateRequests = true)
        assertEquals(separate, PersonalInbox.parse(separate.serialize()))
        val edited = separate.editFolder("Requests", "Requests", setOf("a", "b"))
        assertEquals(setOf("a", "b"), edited.folders["Requests"])
        assertTrue(edited.separateRequests)
        assertTrue(runCatching { PersonalInbox().editFolder(null, "requests", emptySet()) }.isFailure)
        val invalid = org.json.JSONObject(separate.serialize().decodeToString()).put("separateRequests", "false")
        assertTrue(runCatching { PersonalInbox.parse(invalid.toString().encodeToByteArray()) }.isFailure)
    }

    @Test fun aReviewIsBoundToThePendingRoomOwnerInviterEncryptionAndGroupTrust() {
        val request = requireNotNull(groupInvite.inboxRequest(ownerId))
        val pending = MessengerState(userId = ownerId, recovery = MessengerRecovery.Ready, rooms = listOf(groupInvite))
        assertTrue(request.current(pending))
        assertEquals(inviterId, request.inviter)
        assertTrue(request.verifiedInviter)
        assertFalse(request.toString().contains(inviterId))
        assertFalse(request.current(pending.copy(userId = "@other:example.test")))
        assertFalse(request.current(pending.copy(recovery = MessengerRecovery.KeyRequired)))
        assertFalse(request.current(pending.copy(rooms = listOf(groupInvite, groupInvite))))
        for (changed in listOf(
            groupInvite.copy(membership = MessengerMembership.Joined), groupInvite.copy(id = "!new:example.test"),
            groupInvite.copy(encrypted = false), groupInvite.copy(selfNotes = true), groupInvite.copy(peerId = inviterId),
            groupInvite.copy(members = groupInvite.members + inviter),
            groupInvite.copy(members = listOf(inviter.copy(verified = false), groupInvite.members.last())),
            groupInvite.copy(members = listOf(inviter.copy(userId = "@other:example.test"), groupInvite.members.last())),
            groupInvite.copy(members = listOf(inviter, local)))) {
            assertFalse(request.current(pending.copy(rooms = listOf(changed))))
        }
        for (sender in listOf(ownerId, "@foreign:other.test", "invalid", "@requester:example.test\n")) {
            assertNull(invite.copy(peerId = sender).inboxRequest(ownerId))
        }
        assertNull(a.inboxRequest(ownerId))
        assertNull(invite.copy(id = "invalid").inboxRequest(ownerId))
        assertNull(invite.copy(peerId = null).inboxRequest(ownerId))
        assertFalse(requireNotNull(invite.copy(encrypted = false).inboxRequest(ownerId)).encrypted)
    }

    @Test fun requestWarningsUseExistingVerifiedChatsAndNoUntrustedOrBlockedGroupNames() {
        val request = requireNotNull(invite.inboxRequest(ownerId))
        val shared = d.copy(id = "!common:example.test", canReadHistory = true, members = listOf(inviter, local))
        val ignored = listOf(
            shared.copy(encrypted = false), shared.copy(peerVerified = false), shared.copy(canReadHistory = false),
            shared.copy(membership = MessengerMembership.Invited), shared.copy(members = listOf(inviter, inviter)),
            shared.copy(members = listOf(inviter.copy(verified = false), local)),
            shared.copy(members = listOf(inviter.copy(membership = MessengerMembership.Invited), local)),
            shared.copy(members = listOf(inviter, local.copy(membership = MessengerMembership.Invited))),
            checkNotNull(MessengerSafetyPolicy(phoneUsers = setOf(inviterId)).visibleRoom(shared))
        ).mapIndexed { i, room -> room.copy(id = "!ignore$i:example.test") }
        val state = MessengerState(userId = ownerId, recovery = MessengerRecovery.Ready,
            rooms = listOf(invite, shared, groupInvite, a) + ignored)
        assertEquals(listOf(shared), request.sharedGroups(state))
        assertTrue(request.nameCollision(state))
        assertFalse(request.nameCollision(state.copy(rooms = listOf(invite, a.copy(peerId = inviterId)))))
        assertFalse(request.nameCollision(state.copy(rooms = listOf(invite, a.copy(contactKeyChanged = true)))))
        assertFalse(request.nameCollision(state.copy(rooms = listOf(invite, a.copy(peerVerified = false)))))
        val contactKey = ContactKeyRevision("fixture")
        val renamed = a.copy(title = "Another name", contactKeyRevision = contactKey)
        val names = mapOf(requireNotNull(a.peerId) to PrivateContact(contactKey.localReference(), "KIT", "private"))
        assertTrue(request.nameCollision(state.copy(rooms = listOf(invite, renamed)), names))
        assertFalse(request.nameCollision(state.copy(rooms = listOf(invite, renamed.copy(
            contactKeyRevision = ContactKeyRevision("replacement")))), names))
        assertFalse(request.nameCollision(state.copy(rooms = listOf(invite.copy(title = "private"), renamed)), names))
        assertTrue(request.sharedGroups(state.copy(rooms = listOf(shared))).isEmpty())
        assertTrue(request.sharedGroups(state.copy(userId = inviterId)).isEmpty())
    }

    @Test fun archivesStaySeparateAndUnreadFilteringUsesCurrentSnapshot() {
        fun ids(view: InboxView, search: String = "") = visibleInboxRooms(all, view, setOf("a", "c", "d"), search).map { it.id }
        assertEquals(listOf("a","b","d"), ids(InboxView.All))
        assertEquals(listOf("a","d"), ids(InboxView.Unread))
        assertEquals(listOf("c"), ids(InboxView.Archive))
        assertEquals(listOf("d"), ids(InboxView.Groups))
        assertEquals(listOf("a"), ids(InboxView.Custom, "KIT:example"))
        assertTrue(ids(InboxView.Custom,"old").isEmpty())
    }

    @Test fun storedProfileAndFolderRoundTrip() {
        val prefs = PersonalInbox(name="Autumn",about="Hello",colours=mapOf("a" to 2))
            .editFolder(null,"Local",setOf("a","b"))
        assertEquals(prefs, PersonalInbox.parse(prefs.serialize()))
        assertTrue(runCatching { prefs.editFolder(null,"local",emptySet()) }.isFailure)
        assertTrue(runCatching { prefs.editFolder(null,"Archived",emptySet()) }.isFailure)
        assertTrue(runCatching { prefs.editFolder(null,"\u202Ehidden",emptySet()) }.isFailure)
        assertEquals(mapOf("Friends" to setOf("d")),prefs.editFolder("Local","Friends",setOf("d")).folders)
    }

    @Test fun folderOrderSurvivesMovesRenamesRemovalAndOldStorage() {
        val old = """{"version":1,"folders":{"Old":["a"]},"colours":{},"name":"","about":"","avatar":""}"""
        val restored = PersonalInbox.parse(old.encodeToByteArray())
        assertEquals(listOf("Old"), restored.folderOrder)
        assertEquals(setOf(a.id), restored.folders["Old"])
        assertTrue(restored.folderRules.isEmpty())
        val groupRule = FolderRules(groups = true, excluded = setOf(d.id))
        val start = restored.copy(separateRequests = true)
            .editFolder(null, "Teams", setOf(b.id), groupRule)
            .editFolder(null, "Weekend", emptySet())
        val moved = start.editFolder("Teams", "Teams", setOf(b.id), position = 0)
        assertNotEquals(start, moved)
        assertEquals(listOf("Teams", "Old", "Weekend"), moved.folderOrder)
        val renamed = moved.editFolder("Teams", "Clubs", setOf(b.id))
        assertEquals(listOf("Clubs", "Old", "Weekend"), renamed.folderOrder)
        assertEquals(mapOf("Clubs" to groupRule), renamed.folderRules)
        assertEquals(renamed, PersonalInbox.parse(renamed.serialize()))
        val removed = renamed.removeFolder("Clubs")
        assertEquals(listOf("Old", "Weekend"), removed.folderOrder)
        assertTrue(removed.folderRules.isEmpty())
        assertTrue(removed.separateRequests)
        assertEquals(setOf(a.id), removed.folders.getValue("Old"))
        assertEquals(removed, PersonalInbox.parse(removed.serialize()))
    }

    @Test fun automaticFoldersFollowNewChatsAndRespectManualOverridesAndSearch() {
        val otherGroup = d.copy(id = "g", title = "Football")
        val notes = a.copy(id = "n", peerId = null, selfNotes = true)
        val rooms = all + listOf(otherGroup, notes, invite, groupInvite)
        fun selected(rules: FolderRules, chosen: Set<String> = emptySet(), query: String = "") =
            visibleInboxRooms(rooms, InboxView.Custom, chosen, query, rules = rules)
        val directs = FolderRules(direct = true)
        assertEquals(listOf(a, b), selected(directs))
        assertEquals(listOf(d, otherGroup), selected(FolderRules(groups = true)))
        val custom = directs.copy(excluded = setOf(a.id))
        assertEquals(listOf(b, d, notes), selected(custom, setOf(d.id, notes.id, c.id)))
        assertEquals(listOf(d), selected(custom, setOf(d.id), "teAM"))
        // The two direct rooms share a peer. Excluding one room must not hide the other.
        assertEquals(listOf(b), selected(custom, query = "Kit"))
        assertEquals(listOf(a, b, d, otherGroup), selected(FolderRules(direct = true, groups = true)))
        assertEquals("FolderRules(redacted)", custom.toString())
    }

    @Test fun evenExplicitSelectionNeverIncludesAnInvitationUntilAccepted() {
        val both = FolderRules(direct = true, groups = true)
        for (room in listOf(invite, groupInvite)) {
            for (separate in listOf(true, false)) {
                fun select(value: MessengerRoom) = visibleInboxRooms(listOf(value), InboxView.Custom,
                    setOf(value.id), "", separateRequests = separate, rules = both)
                assertTrue(select(room).isEmpty())
                val joined = room.copy(membership = MessengerMembership.Joined)
                assertEquals(listOf(joined), select(joined))
                assertTrue(select(joined.copy(archived = true)).isEmpty())
            }
        }
    }

    @Test fun invalidFolderMetadataCannotAddFoldersOrChangeMembership() {
        val prefs = PersonalInbox().editFolder(null, "Test", setOf("a"), FolderRules(direct = true))
            .editFolder(null, "Private", emptySet())
        assertTrue(runCatching { prefs.editFolder("Test", "Test", setOf("a"), position = 2) }.isFailure)
        assertTrue(runCatching { prefs.copy(folderOrder = listOf("Test", "Test")) }.isFailure)
        assertTrue(runCatching { prefs.copy(folderRules = mapOf("Unknown" to FolderRules(groups = true))) }.isFailure)
        assertTrue(runCatching { prefs.editFolder("Test", "Test", setOf("a"), FolderRules(excluded = setOf("a"))) }.isFailure)
        val json = org.json.JSONObject(prefs.serialize().decodeToString())
        json.getJSONObject("folderRules").getJSONObject("Test").put("groups", "true")
        assertTrue(runCatching { PersonalInbox.parse(json.toString().encodeToByteArray()) }.isFailure)
        assertFalse(prefs.toString().contains("Private"))
    }

    @Test fun textSizeIsOptInAndDoesNotChangeOtherLocalSettings() {
        val old = PersonalInbox(colours = mapOf(a.id to 2), hideInboxPreviews = true, separateRequests = true)
        val data = org.json.JSONObject(old.serialize().decodeToString())
        assertFalse(data.has("messageTextSize"))
        assertEquals(MessageTextSize.SystemDefault, PersonalInbox.parse(old.serialize()).messageTextSize)
        assertEquals(listOf(14, 16, 20), MessageTextSize.entries.map { it.fontSp })
        assertEquals(listOf(20, 23, 29), MessageTextSize.entries.map { it.lineSp })
        for (size in MessageTextSize.entries) {
            val updated = old.copy(messageTextSize = size)
            val restored = PersonalInbox.parse(updated.serialize())
            assertEquals(updated, restored)
            val reset = restored.copy(messageTextSize = MessageTextSize.SystemDefault).serialize()
            assertFalse(org.json.JSONObject(reset.decodeToString()).has("messageTextSize"))
            assertEquals(old, PersonalInbox.parse(reset))
        }
        for (bad in listOf("unknown", -1, true, org.json.JSONObject.NULL)) {
            data.put("messageTextSize", bad)
            assertEquals(old, PersonalInbox.parse(data.toString().encodeToByteArray()))
        }
    }

    @Test fun privateWallpapersRoundTripAndCanBeRemovedIndividually() {
        val legacy = """{"version":1,"folders":{},"colours":{},"name":"","about":"","avatar":""}"""
        val initial = PersonalInbox.parse(legacy.encodeToByteArray())
        assertTrue(initial.wallpapers.isEmpty())
        val jpeg = byteArrayOf(-1, -40, 44, -1, -39)
        val first = initial.withWallpaper(a.id, jpeg).withWallpaper(b.id, jpeg)
        assertEquals(first, PersonalInbox.parse(first.serialize()))
        val cleared = first.withWallpaper(a.id, null)
        assertEquals(setOf(b.id), cleared.wallpapers.keys)
        assertTrue(runCatching { initial.withWallpaper(a.id, byteArrayOf(1, 2, 3, 4)) }.isFailure)
        assertTrue(runCatching { initial.withWallpaper(a.id, ByteArray(WALLPAPER_BYTES + 1)) }.isFailure)
        val large = ByteArray(WALLPAPER_BYTES).apply { this[0] = -1; this[1] = -40; this[lastIndex - 1] = -1; this[lastIndex] = -39 }
        val full = (1..5).fold(initial) { inbox, i -> inbox.withWallpaper(i.toString(), large) }
        assertTrue(runCatching { full.withWallpaper("six", large) }.isFailure)
        assertEquals(5, PersonalInbox.parse(full.serialize()).wallpapers.size)
    }

    @Test fun neverUseAGroupOrImpersonatedRoomForPersonalNotes() {
        val self = "@self:example.test"
        fun safe(owner: String? = self, people: List<String> = listOf(self), invite: ULong = 0uL, bot: ULong = 0uL) =
            personalRoomIsSafe(self, owner?.let { listOf(it) }, 1uL, 1uL, invite, bot, people)
        assertTrue(safe())
        assertFalse(safe(null))
        assertFalse(safe("@another:example.test"))
        assertFalse(safe(people=listOf(self,"@other:example.test")))
        assertFalse(safe(invite=1uL))
        assertFalse(safe(bot=1uL))
    }

    @Test fun profileCopiesOnlyIncludeSelectedSavedFields() {
        val owner = "@owner:example.test"
        val image = java.util.Base64.getEncoder().encodeToString(byteArrayOf(-1, -40, 0, -1, -39))
        val profile = PersonalInbox(name = "One", about = "Private", avatar = image,
            folders = mapOf("Work" to setOf("a")))
        assertFalse(ProfileCopy().matchesSaved(profile))
        val copy = ProfileCopy(name = "One")
        assertTrue(copy.matchesSaved(profile))
        assertEquals("Profile update\n$owner\nName · One", copy.label(owner))
        assertEquals("", copy.photo)
        assertFalse(copy.matchesSaved(profile.copy(name = "New")))
        assertFalse(ProfileCopy(about = "Something else").matchesSaved(profile))
        val photo = ProfileCopy(photo = image)
        assertTrue(photo.matchesSaved(profile))
        assertEquals("Profile update\n$owner", photo.label(owner))
        assertFalse(photo.matchesSaved(profile.copy(avatar = "")))
        assertArrayEquals(byteArrayOf(-1, -40, 0, -1, -39), photo.photoBytes())
        assertTrue(runCatching { ProfileCopy(photo = "YWJjZGVm").photoBytes() }.isFailure)
        assertFalse(ProfileCopy(about = "Private").toString().contains("Private"))
    }

    @Test fun profileAuthorisationBindsRoomPeerAndKeyRegardlessOfTitle() {
        val owner = "@owner:example.test"
        val target = a.copy(contactKeyRevision = ContactKeyRevision("key"))
        assertTrue(target.sameProfileRecipient(owner, target.copy(title = "New title", contactKeyRevision = ContactKeyRevision("key"))))
        assertFalse(target.sameProfileRecipient(owner, null))
        for (changed in listOf(target.copy(id = "other"), target.copy(peerId = owner),
            target.copy(isGroup = true), target.copy(selfNotes = true), target.copy(peerId = "@other:test"),
            target.copy(peerId = null), target.copy(encrypted = false), target.copy(peerVerified = false),
            target.copy(canPost = false), target.copy(membership = MessengerMembership.Invited),
            target.copy(contactKeyChanged = true), target.copy(contactKeyRevision = null),
            target.copy(contactKeyRevision = ContactKeyRevision("replacement")))) {
            assertFalse(target.sameProfileRecipient(owner, changed))
            assertFalse(changed.sameProfileRecipient(owner, target))
        }
    }

    @Test fun privateInboxMarksPreserveOlderLabelsAndNeverUploadWhenToggling() {
        val room = "!chat:example.test"
        val legacy = InboxMarks()
        assertFalse(legacy.sync)
        val old = legacy[room]
        assertNull(old.pinned)
        assertNull(old.archived)
        assertTrue(old.unreadAt(true, 0uL, null))
        assertTrue(old.unreadAt(false, 1uL, null))
        assertFalse(old.unreadAt(false, 0uL, null))
        val labels = old.edit(false, false, true, false, 3uL, 123)
        val kept = legacy.apply(mapOf(room to labels))
        assertEquals(InboxMark(), legacy[room])
        val restored = InboxMarks.decode(kept.encode())
        assertTrue(kept.sameSettings(restored))
        assertFalse(kept.sameSettings(restored.syncFuture(true)))
        assertFalse(kept.sameSettings(legacy))
        assertEquals(false, restored[room].pinned)
        assertEquals(true, restored[room].archived)
        assertEquals(labels, restored[room])
        assertFalse(restored.toString().contains(room))
        val enabled = InboxMarks.decode(restored.syncFuture(true).encode())
        assertTrue(enabled.sync)
        assertEquals(labels, enabled[room])
        // A successful server archive write only releases the local archive override.
        val released = enabled[room].edit(enabled.sync, null, false, null)
        assertNull(released.archived)
        assertEquals(labels.copy(archived = null), released)
        val local = enabled.apply(mapOf(room to released)).syncFuture(false)
        assertFalse(local.sync)
        assertEquals(released, local[room])
        assertEquals(labels, enabled[room])
        val empty = local.apply(mapOf(room to released.edit(true, true, null, true)))
        assertEquals(InboxMark(), InboxMarks.decode(empty.encode())[room])
    }

    @Test fun manualReadMarksAllowNewMessagesAndUncertainSnapshotsThrough() {
        val mark = InboxMark().edit(false, null, null, false, 5uL, 1_000L)
        assertTrue(mark.needsStamp(5uL))
        assertFalse(mark.needsStamp(6uL))
        assertFalse(mark.unreadAt(true, 5uL, 1_000L))
        assertFalse(mark.unreadAt(true, 0uL, null))
        assertFalse(mark.unreadAt(true, 5uL, 0L)) // outgoing echo
        assertTrue(mark.unreadAt(false, 6uL, 1_000L))
        assertTrue(mark.unreadAt(false, 5uL, 1_001L))
        assertTrue(mark.unreadAt(false, 5uL, null))
        val manuallyUnread = mark.edit(false, null, null, true)
        assertTrue(manuallyUnread.unreadAt(false, 0uL, null))
        assertEquals(InboxMark(unread = true), manuallyUnread)
        val clear = manuallyUnread.edit(false, null, null, false)
        assertTrue(clear.unreadAt(false, 1uL, 2_000L))
        assertFalse(clear.unreadAt(true, 0uL, null))
    }

    @Test fun invalidPrivateMarksCannotOptInToSync() {
        val id = "!chat:example.test"
        val saved = InboxMarks(entries = mapOf(id to InboxMark(pinned = true)))
        fun record() = org.json.JSONObject(saved.encode().decodeToString())
        fun rejects(value: org.json.JSONObject) {
            assertTrue(runCatching { InboxMarks.decode(value.toString().encodeToByteArray()) }.isFailure)
        }
        rejects(record().put("sync", "true"))
        rejects(record().put("sync", 1))
        rejects(record().put("version", 9))
        rejects(record().apply { remove("sync") })
        rejects(record().apply { getJSONObject("marks").getJSONObject(id).put("p", "false") })
        rejects(record().apply { getJSONObject("marks").getJSONObject(id).put("u", false) })
        rejects(record().apply { getJSONObject("marks").put("@user:example.test", InboxMark(pinned = true).json()) })
        assertTrue(runCatching { InboxMarks.decode(byteArrayOf(1)) }.isFailure)
    }
}
