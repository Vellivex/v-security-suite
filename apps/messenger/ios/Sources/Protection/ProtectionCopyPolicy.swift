// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// No clipboard contents, hash of the text, or account identifier are stored.
struct ProtectionCopyPolicy {
    static let lifetime: TimeInterval = 30

    struct Receipt: Equatable {
        let id: UUID
        let revision: Int
        let start: TimeInterval
        var due = false
    }

    private(set) var latest: Receipt?

    mutating func wrote(before: Int, after: Int, now: TimeInterval) -> Receipt? {
        guard before != after else { return nil }
        let item = Receipt(id:UUID(),revision:after,start:now)
        latest = item
        return item
    }

    /// An old timer never erases a more recent copy. Persist the intent to
    /// clear until the board's change count actually advances. No board read.
    mutating func clear(_ id: UUID, now: TimeInterval, immediately: Bool,
                        revision: () -> Int, erase: () -> Void) {
        guard var item = latest, item.id == id else { return }
        let elapsed = now - item.start
        guard immediately || item.due || !elapsed.isFinite || elapsed < 0 || elapsed >= Self.lifetime else { return }
        item.due = true
        latest = item
        if revision() == item.revision { erase() }
        if latest?.id == id && revision() != item.revision { latest = nil }
    }

    /// Check the UIKit range against the exact reviewed UTF-16 text. A
    /// selection crossing a composed character boundary is invalid.
    static func selection(_ range: NSRange, in value: String, expected: String) -> String? {
        guard value.utf8.elementsEqual(expected.utf8), range.length > 0, range.location >= 0,
              range.location < value.utf16.count, range.length <= value.utf16.count - range.location,
              let valid = Range(range,in:value) else { return nil }
        return String(value[valid])
    }

    static func allowed(unlocked: Bool, maximum: Bool, captured: Bool, foreground: Bool,
                        focused: Bool, marked: Bool) -> Bool {
        unlocked && !maximum && !captured && foreground && focused && !marked
    }
}
