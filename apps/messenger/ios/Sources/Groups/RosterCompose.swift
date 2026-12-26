// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum VxRosterCompose {
    enum Unit: Int64, CaseIterable {
        case seconds = 1000, minutes = 60_000, hours = 3_600_000, days = 86_400_000
        var name: String {
            switch self {
            case .seconds: return "seconds"
            case .minutes: return "minutes"
            case .hours: return "hours"
            case .days: return "days"
            }
        }
    }
    static let reactions = ["👍","❤️","😂","😮","😢","🙏","👎","🎉","👏"]
    static func duration(_ input: String, unit: Unit) -> Int64? {
        guard (1...7).contains(input.utf8.count), input.utf8.allSatisfy({ (48...57).contains($0) }),
              let count = Int64(input) else { return nil }
        let value = count * unit.rawValue
        return (5_000...2_419_200_000).contains(value) ? value : nil
    }
    static func label(_ millis: Int64) -> String {
        let unit = Unit.allCases.last { millis % $0.rawValue == 0 } ?? .seconds
        let count = millis / unit.rawValue
        return String(count) + " " + (count == 1 ? String(unit.name.dropLast()) : unit.name)
    }
    static func suggestions(_ text: String, members: [String], owner: String) -> [String] {
        guard text.utf8.count <= 8192 else { return [] }
        let start = text.lastIndex(where:{ $0.isWhitespace }).map { text.index(after:$0) } ?? text.startIndex
        let token = text[start...]
        guard token.first == "@", token.utf8.count <= 255, !token.contains(":"), !token.dropFirst().contains("@")
        else { return [] }
        return members.filter { $0 != owner && $0.lowercased().hasPrefix(token.lowercased()) }
    }
    static func insert(_ peer: String, into text: String, members: [String], owner: String) -> String? {
        guard suggestions(text,members:members,owner:owner).contains(peer), let start = text.lastIndex(of:"@")
        else { return nil }
        let revised = String(text[..<start]) + peer + " "
        return revised.utf8.count <= 8192 ? revised : nil
    }
}
