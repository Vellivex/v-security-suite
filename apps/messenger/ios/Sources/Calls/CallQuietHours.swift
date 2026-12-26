// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// The selected bit is the local day on which quiet time starts. Monday
/// is bit zero. Wall clock components handle both folds of a repeated hour.
struct CallQuietHours: Codable, Equatable {
    var enabled = false
    var start = 1320
    var end = 420
    var days = 127
    var allowCalls = false

    var valid: Bool {
        (0..<1440).contains(start) && (0..<1440).contains(end) && start != end && (1...127).contains(days)
    }

    func active(at now: Date,calendar: Calendar = .autoupdatingCurrent) -> Bool {
        guard enabled, valid else { return false }
        let parts = calendar.dateComponents([.weekday,.hour,.minute],from:now)
        guard let day = parts.weekday, let hour = parts.hour, let minute = parts.minute else { return true }
        let time = 60 * hour + minute
        let previous = start > end && time < end
        guard previous || (time >= start && (start > end || time < end)) else { return false }
        return days & (1 << ((day + (previous ? 4 : 5)) % 7)) != 0
    }

    func signal(_ mode: ForegroundCallSignal, maximum: Bool, at now: Date = Date(),
                calendar: Calendar = .autoupdatingCurrent) -> ForegroundCallSignal {
        guard valid, allowCalls || !active(at:now,calendar:calendar) else { return .quiet }
        return mode.effective(maximum:maximum)
    }
}
