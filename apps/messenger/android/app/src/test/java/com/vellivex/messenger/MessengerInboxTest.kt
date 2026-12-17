package com.vellivex.messenger

import org.junit.Test
import org.junit.Assert.*

class MessengerInboxTest {
    private val a = MessengerRoom("a", "Kit", "@kit:example.test", MessengerMembership.Joined, true, true, unread = true)
    private val b = a.copy(id = "b", title = "Other", unread = false)
    private val c = a.copy(id = "c", title = "Old", archived = true)
    private val d = a.copy(id = "d", title = "Team", peerId = null, isGroup = true)
    private val all = listOf(a,b,c,d)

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
}
