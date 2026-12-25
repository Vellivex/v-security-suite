package com.vellivex.messenger

// Encryption can be ready on the first keys received. Show a separate review
// status without promoting an automatic check or a saved comparison to verification.
internal enum class ContactReviewStatus(val guidance: String) {
    Conflict("Reconnect and check again. If both phones agree, compare the codes in person."),
    CodeChanged("Open the chat and compare both phones in person before saving the new code."),
    KeyChanged("Ask what changed in person. Use Verify contact to check the new key."),
    Unavailable("Open the chat when connected and check both keys again."),
    Unverified("Open the chat and use Verify contact. Check the symbols or numbers together."),
    FirstKeys("These are the first keys this phone received. Compare the security code outside this chat."),
    ComparedOnly("Your saved code matches. Choose Verify contact in the chat menu to confirm the person."),
    Verified("You can compare the security code again in the chat menu.");

    val needsReview get() = this != Verified
}

internal fun MessengerRoom.contactReviewStatus(): ContactReviewStatus = when {
    contactComparison == ContactComparison.Disagreement -> ContactReviewStatus.Conflict
    contactComparison == ContactComparison.Changed -> ContactReviewStatus.CodeChanged
    contactComparison == ContactComparison.Unavailable -> ContactReviewStatus.Unavailable
    contactKeyChanged -> ContactReviewStatus.KeyChanged
    contactKeyRevision == null -> ContactReviewStatus.Unavailable
    !peerVerified -> ContactReviewStatus.Unverified
    firstContact && contactComparison == ContactComparison.Same -> ContactReviewStatus.ComparedOnly
    firstContact -> ContactReviewStatus.FirstKeys
    else -> ContactReviewStatus.Verified
}

internal fun MessengerRoom.contactReviewLabel(): String = when (contactReviewStatus()) {
    ContactReviewStatus.Unavailable -> "Key check unavailable"
    ContactReviewStatus.ComparedOnly -> "Saved code matches · Verify contact"
    else -> contactCheckLabel()
}

// Active only inside one comparison dialog. A mismatch survives retries and
// cancelled scans in that dialog. No scan, key, account or decision is persisted.
internal enum class ContactComparisonPrompt(val label: String) {
    Older("I confirmed the return to this older code in person"),
    Changed("I confirmed the key change and compared the new code in person"),
    Conflict("I compared both phones in person after the key disagreement"),
    Mismatch("I compared both phones in person after the mismatch"),
    Unverified("I checked who I’m talking to outside this chat"),
}

internal fun MessengerRoom.comparisonPrompt(revisited: Boolean, afterMismatch: Boolean): ContactComparisonPrompt? =
    when {
        revisited -> ContactComparisonPrompt.Older
        contactComparison == ContactComparison.Disagreement -> ContactComparisonPrompt.Conflict
        contactComparison == ContactComparison.Changed || contactKeyChanged -> ContactComparisonPrompt.Changed
        afterMismatch -> ContactComparisonPrompt.Mismatch
        !peerVerified || firstContact -> ContactComparisonPrompt.Unverified
        else -> null
    }

internal fun Set<Int>.inspectedEveryContactLine(): Boolean =
    size == 4 && (0..3).all { it in this }

// This is a UI acknowledgement only. The repository independently rechecks
// each selected room, identity revision and warning immediately before sending.
internal fun List<MessengerRoom>.privateCopyAcknowledged(approved: List<MessengerRoom>?): Boolean =
    none { it.firstContact } || this == approved

internal fun MessengerRoom.canSaveComparison(result: ContactCodeResult?): Boolean =
    contactComparison != ContactComparison.Same && (result == null || result == ContactCodeResult.Match)

// A successful fresh query is required before saving, even when an older
// comparison could normally be replaced. The repository checks the pair again.
internal fun MessengerRoom.canReviewComparison(result: ContactCodeResult?): Boolean =
    encrypted && !isGroup && !selfNotes && membership == MessengerMembership.Joined &&
        !peerId.isNullOrBlank() && contactComparison != ContactComparison.Unavailable &&
        canSaveComparison(result)
