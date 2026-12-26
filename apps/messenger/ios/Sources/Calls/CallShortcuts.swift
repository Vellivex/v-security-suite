// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

/// Android call links only locate a conversation already known to both
/// phones. A link never provides call admission, keys or microphone access.
struct DirectCallLink: Equatable, CustomStringConvertible, CustomDebugStringConvertible {
    enum Duration: Int64, CaseIterable {
        case brief = 900_000, hour = 3_600_000, day = 86_400_000
        var label: String {
            switch self { case .brief: return "15 minutes"; case .hour: return "1 hour"; case .day: return "24 hours" }
        }
    }
    private static let prefix = "https://www.vellivex.com/invite#call/"
    let expires: Int64
    private let nonce: String
    private let locator: String
    var description: String { "Private call link" }
    var debugDescription: String { description }
    var url: String { Self.prefix + String(expires) + "." + nonce + "." + locator }

    init(_ value: String) throws {
        guard value.utf8.count <= 160, value.hasPrefix(Self.prefix),
              value.utf8.allSatisfy({ $0 < 128 }) else { throw CallFailure.invitation }
        let pieces = value.dropFirst(Self.prefix.count).split(separator:".",omittingEmptySubsequences:false)
        guard pieces.count == 3, pieces[0].count == 13, pieces[0].first != "0",
              pieces[0].utf8.allSatisfy({ (48...57).contains($0) }), let expiry = Int64(pieces[0]),
              pieces[1].count == 22, pieces[2].count == 43 else { throw CallFailure.invitation }
        expires = expiry
        nonce = String(pieces[1])
        locator = String(pieces[2])
        _ = try Data(sealed:nonce,size:16...16)
        _ = try Data(sealed:locator,size:32...32)
    }

    init(room: String, duration: Duration, now: Int64) throws {
        guard VxMatrixRules.validRoom(room),
              now >= 1_000_000_000_000, now <= 9_999_999_999_999 - duration.rawValue else { throw CallFailure.invitation }
        let random = VxSealedRoute.random(.bits128)
        let expiry = now + duration.rawValue
        nonce = random
        expires = expiry
        locator = Self.locate(room,expiry,random)
    }

    private static func locate(_ room: String, _ expiry: Int64, _ nonce: String) -> String {
        var bytes = Data()
        for field in ["com.vellivex.messenger.call-link.v1",String(expiry),nonce,room] {
            bytes.append(contentsOf:field.utf8)
            bytes.append(0)
        }
        return Data(SHA256.hash(data:bytes)).sealedBase64URL
    }
    func resolve(_ rooms: [VxMatrixRoom], now: Int64, blocked: Set<String>) -> VxMatrixRoom? {
        guard now >= 0, expires > now, expires-now <= Duration.day.rawValue+60_000 else { return nil }
        let candidates = rooms.filter {
            $0.trusted && !$0.invited && VxMatrixRules.validRoom($0.id) && VxMatrixRules.local($0.peer) &&
                !blocked.contains($0.peer) && Self.locate($0.id,expires,nonce) == locator
        }
        return candidates.count == 1 ? candidates.first : nil
    }
}

/// Volatile, opt-in room shortcuts. No date, duration, direction, call
/// invitations or media are recorded. Disabling discards every entry.
struct CallShortcuts: Equatable, CustomStringConvertible {
    private var account: String?
    private var ids = [String]()
    var description: String { "Local call shortcuts" }
    func enabled(_ owner: String) -> Bool { account != nil && account == owner }
    mutating func enable(_ owner: String, _ on: Bool) {
        account = on && VxMatrixRules.local(owner) ? owner : nil
        ids = []
    }
    mutating func connected(_ owner: String, room: String) {
        guard enabled(owner), VxMatrixRules.validRoom(room) else { return }
        ids.removeAll { $0 == room }
        ids.insert(room,at:0)
        ids = Array(ids.prefix(8))
    }
    func list(_ owner: String, available: [VxMatrixRoom], blocked: Set<String>) -> [VxMatrixRoom] {
        guard enabled(owner) else { return [] }
        return ids.compactMap { id in
            let rooms = available.filter { $0.id == id && !$0.invited && $0.trusted && !blocked.contains($0.peer) }
            return rooms.count == 1 ? rooms.first : nil
        }
    }
}
