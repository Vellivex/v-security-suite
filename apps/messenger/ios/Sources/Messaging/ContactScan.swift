// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Compare only the other endpoint's display card. A scan never stores an
/// identity or changes Matrix trust. The final Save rechecks the live pair.
struct VxContactScan: CustomStringConvertible {
    static let prefix = "VELLIVEX:CONTACT:1/"
    enum Result: Equatable { case match, own, different, malformed, stale }
    let pair: VxMatrixPair
    let digits: String
    let side: Int
    var description: String { "Contact comparison" }
    var display: String { Self.prefix + String(side) + "/" + digits }

    init(_ pair: VxMatrixPair) throws {
        guard VxMatrixRules.local(pair.owner), VxMatrixRules.local(pair.peer),
              VxMatrixRules.validRoom(pair.roomID) else { throw VxFailure.invalid }
        self.pair = pair
        digits = try VxDirectory.digits(pair.owner,pair.ownerKey,pair.peer,pair.peerKey)
        side = pair.owner.utf8.lexicographicallyPrecedes(pair.peer.utf8) ? 0 : 1
    }

    func result(_ frame: String, current: VxMatrixPair?) -> Result {
        guard current == pair else { return .stale }
        guard frame.utf8.count == Self.prefix.utf8.count + 66,
              frame.utf8.starts(with:Self.prefix.utf8) else { return .malformed }
        let bytes = frame.utf8.dropFirst(Self.prefix.utf8.count)
        guard bytes.first == 48 || bytes.first == 49, bytes.dropFirst().first == 47,
              bytes.dropFirst(2).allSatisfy({ (48...57).contains($0) || (65...70).contains($0) })
        else { return .malformed }
        if frame == display { return .own }
        return frame == Self.prefix + String(1-side) + "/" + digits ? .match : .different
    }
}
