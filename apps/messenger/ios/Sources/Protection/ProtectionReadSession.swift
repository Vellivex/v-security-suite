// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Reset the gesture even for a canonically equivalent replacement or
/// a mode change. The SwiftUI ID never prints the contents of a message.
struct ProtectionReadIdentity: Hashable, CustomStringConvertible, CustomDebugStringConvertible {
    private let value: String
    private let maximum: Bool

    init(_ text: String, maximum: Bool) {
        self.value = text
        self.maximum = maximum
    }
    static func == (lhs: Self,rhs: Self) -> Bool {
        lhs.maximum == rhs.maximum && lhs.value.utf8.elementsEqual(rhs.value.utf8)
    }
    func hash(into hasher: inout Hasher) {
        hasher.combine(maximum)
        hasher.combine(value)
    }
    var description: String { "Private message" }
    var debugDescription: String { description }
}

struct ProtectionReadSession: Equatable {
    static let viewport: CGFloat = 220
    private(set) var ended = false
    private var travel: CGFloat = 0
    private var available: CGFloat = 0

    /// Allow a vertical drag after reveal. Moving sideways ends this press
    /// permanently, even when the same finger returns to the original spot.
    mutating func move(x: CGFloat, y: CGFloat, start: CGFloat) {
        guard !ended, x.isFinite, y.isFinite, start.isFinite, abs(x) < 32 else {
            ended = true
            return
        }
        travel = max(0,-y)
        available = max(44,min(180,start - 24))
    }

    /// A single upward drag can reach the last line of a long message.
    func offset(height: CGFloat) -> CGFloat {
        let limit = height - Self.viewport
        guard !ended, height.isFinite, limit > 0, available > 0 else { return 0 }
        return limit * min(1,travel/min(available,limit))
    }

    static func canBegin(active: Bool, keyWindow: Bool, captured: Bool) -> Bool {
        active && keyWindow && !captured
    }
}
