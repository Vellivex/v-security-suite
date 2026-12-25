// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

enum CallFailure: Error, Equatable {
    case invitation, identity, stale, sequence, signal, denied, unsupported, relay, media, busy, limit
    case http(Int)
}

private extension Data {
    var callBase64: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    init(callBase64 value: String, count: Int? = nil) throws {
        guard !value.isEmpty, value.utf8.count <= 96_000 else { throw CallFailure.signal }
        let pad = String(repeating: "=", count: (4 - value.utf8.count % 4) % 4)
        let raw = value.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        guard let data = Data(base64Encoded: raw + pad), data.callBase64 == value,
              count == nil || count == data.count else { throw CallFailure.signal }
        self = data
    }
}

struct CallInvitation: Equatable, CustomStringConvertible, CustomDebugStringConvertible {
    static let field = "com.vellivex.call"
    static let lifetime: Int64 = 90_000
    static var now: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    let id: String
    let roomID: String
    let caller: String
    let callee: String
    let video: Bool
    let expires: Int64
    fileprivate let secret: String
    private let media: [String]
    var description: String { "CallInvitation(redacted)" }
    var debugDescription: String { description }

    private struct Body: Codable {
        let v: Int
        let id, room, from, to: String
        let video: Bool
        let expires_at: Int64
        let secret: String
        let media: [String]
    }

    private static func identifier(_ value: String, prefix: Character) -> Bool {
        // Printable Matrix identifiers with unambiguous Android JSONArray quoting.
        value.first == prefix && (2...255).contains(value.utf8.count) &&
            value.utf8.allSatisfy { (33...126).contains($0) && ![34, 47, 92].contains($0) }
    }

    private init(_ item: Body, now: Int64) throws {
        guard item.v == 2, item.media.count == 2, Set(item.media + [item.secret]).count == 3,
              item.from != item.to, Self.identifier(item.room, prefix: "!"),
              Self.identifier(item.from, prefix: "@"), Self.identifier(item.to, prefix: "@"),
              now > 0, item.expires_at > now, item.expires_at - now <= Self.lifetime + 10_000 else {
            throw CallFailure.invitation
        }
        _ = try Data(callBase64: item.id, count: 16)
        for key in item.media + [item.secret] { _ = try Data(callBase64: key, count: 32) }
        id = item.id
        caller = item.from
        callee = item.to
        roomID = item.room
        video = item.video
        expires = item.expires_at
        secret = item.secret
        media = item.media
    }

    static func make(roomID: String, caller: String, callee: String, video: Bool,
                     now: Int64 = Self.now) throws -> CallInvitation {
        func random(_ size: SymmetricKeySize) -> String {
            SymmetricKey(size: size).withUnsafeBytes { Data($0).callBase64 }
        }
        guard now > 0, now <= Int64.max - lifetime else { throw CallFailure.stale }
        return try CallInvitation(Body(v: 2, id: random(.bits128), room: roomID, from: caller, to: callee,
            video: video, expires_at: now + lifetime, secret: random(.bits256),
            media: [random(.bits256), random(.bits256)]), now: now)
    }

    func content() throws -> Data {
        try JSONSerialization.data(withJSONObject: [
            "msgtype": "m.text", "body": video ? "Video call invitation" : "Voice call invitation",
            Self.field: ["v": 2, "id": id, "room": roomID, "from": caller, "to": callee,
                         "video": video, "expires_at": expires, "secret": secret, "media": media] as [String: Any]
        ] as [String: Any])
    }

    static func parse(content: Data, roomID: String, sender: String, userID: String,
                      now: Int64 = Self.now) throws -> CallInvitation {
        guard content.count <= 16_384,
              let json = try JSONSerialization.jsonObject(with: content) as? [String: Any],
              json["msgtype"] as? String == "m.text", json["m.relates_to"] == nil,
              let payload = json[field] as? [String: Any] else { throw CallFailure.invitation }
        let item = try JSONDecoder().decode(Body.self, from: JSONSerialization.data(withJSONObject: payload))
        guard item.from == sender, item.room == roomID, item.to == userID,
              json["body"] as? String == (item.video ? "Video call invitation" : "Voice call invitation") else {
            throw CallFailure.identity
        }
        return try CallInvitation(item, now: now)
    }

    func mediaKeys(for user: String) throws -> [String] {
        guard user == caller || user == callee else { throw CallFailure.identity }
        return user == caller ? media : Array(media.reversed())
    }
}

// One duplex cursor per verified call. Never regenerate ciphertext for an HTTP retry.
final class CallSignalCipher {
    private let invite: CallInvitation
    private let userID: String
    private let peerID: String
    private var key: SymmetricKey?
    private var sent = 0
    private var received = 0
    private let lock = NSLock()

    init(_ invite: CallInvitation, userID: String) throws {
        guard userID == invite.caller || userID == invite.callee else { throw CallFailure.identity }
        self.invite = invite
        self.userID = userID
        self.peerID = userID == invite.caller ? invite.callee : invite.caller
        var raw = try Data(callBase64: invite.secret, count: 32)
        defer { raw.resetBytes(in: 0..<raw.count) }
        key = SymmetricKey(data: raw)
    }

    private func binding(sender: String, sequence: Int) throws -> Data {
        try JSONSerialization.data(withJSONObject: ["com.vellivex.call.v1", invite.id, invite.roomID,
            invite.caller, invite.callee, invite.video, sender, sequence] as [Any], options: [.withoutEscapingSlashes])
    }

    func seal(_ message: String) throws -> String {
        lock.lock()
        defer { lock.unlock() }
        guard let key, sent < 32, (1...70_000).contains(message.utf8.count) else { throw CallFailure.sequence }
        let aad = try binding(sender: userID, sequence: sent + 1)
        guard let result = try AES.GCM.seal(Data(message.utf8), using: key, authenticating: aad).combined else {
            throw CallFailure.signal
        }
        sent += 1
        return result.callBase64
    }

    func open(_ value: String, sequence: Int) throws -> String {
        lock.lock()
        defer { lock.unlock() }
        guard let key, sequence == received + 1, sequence <= 32 else { throw CallFailure.sequence }
        let data = try Data(callBase64: value)
        guard (29...70_028).contains(data.count) else { throw CallFailure.signal }
        let aad = try binding(sender: peerID, sequence: sequence)
        let box = try AES.GCM.SealedBox(combined: data)
        var plain = try AES.GCM.open(box, using: key, authenticating: aad)
        defer { plain.resetBytes(in: 0..<plain.count) }
        guard let text = String(data: plain, encoding: .utf8) else { throw CallFailure.signal }
        received += 1
        return text
    }

    func close() {
        lock.lock()
        defer { lock.unlock() }
        key = nil
    }
}
