// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

extension Data {
    var sealedBase64URL: String {
        base64EncodedString().replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "=", with: "")
    }

    init(sealed value: String, size: ClosedRange<Int>) throws {
        guard value.utf8.count <= (size.upperBound * 4 + 2) / 3 else { throw VxFailure.invalid }
        let standard = value.replacingOccurrences(of: "_", with: "/").replacingOccurrences(of: "-", with: "+")
        let raw = standard + String(repeating: "=", count: (4 - value.utf8.count % 4) % 4)
        guard let bytes = Data(base64Encoded: raw), size.contains(bytes.count), bytes.sealedBase64URL == value
        else { throw VxFailure.invalid }
        self = bytes
    }
}

enum VxSealedRoute {
    static let control = "com.vellivex.sealed_mailbox.v1"
    static let mode = "com.vellivex.sealed_payload.v1"
    static let lifetime: Int64 = 604_800_000
    static let skew: Int64 = 300_000
    static let timed = "com.vellivex.timed_text"

    // Android accepts a whole number of seconds, including custom timers.
    // Composer presets are a UI choice, not a restriction on incoming text.
    static func validTimer(_ duration: Int64) -> Bool {
        (1_000...2_419_200_000).contains(duration) && duration % 1_000 == 0
    }

    static func random(_ bits: SymmetricKeySize) -> String {
        SymmetricKey(size: bits).withUnsafeBytes { Data($0).sealedBase64URL }
    }

    static func mailbox(_ read: String) throws -> String {
        var secret = try Data(sealed: read, size: 32...32)
        defer { secret.resetBytes(in: 0..<secret.count) }
        return Data(SHA256.hash(data: secret)).sealedBase64URL
    }

    static func roster(_ roster: String) throws {
        if !roster.isEmpty { _ = try vxDecode(roster, size: 32) }
    }

    static func nonblank(_ value: String, limit: Int = 4096) throws {
        guard (1...limit).contains(value.utf8.count), !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        else { throw VxFailure.invalid }
    }

    static func eventID(room: String, sender: String, reference: String) throws -> String {
        try nonblank(reference, limit: 512)
        let value = try vxArray(["com.vellivex.sealed.event.v1", room, sender, reference])
        return "$sealed-" + Data(SHA256.hash(data: Data(value.utf8))).sealedBase64URL
    }

    // Enforce this immediately before transport. A deposit includes neither
    // the account credential nor the read capability, even when retried.
    static func check(_ path: String, body: Data, authenticated: Bool) throws {
        let fields: Set<String>
        switch path {
        case "send": fields = ["id", "mailbox", "access", "data"]
        case "provision": fields = ["mailbox", "read", "access"]
        case "poll", "revoke": fields = ["mailbox", "read"]
        case "ack": fields = ["mailbox", "read", "ids"]
        default: throw VxFailure.invalid
        }
        let content = try vxObject(body, limit: 90_000)
        guard authenticated == (path != "send"), Set(content.keys) == fields else { throw VxFailure.invalid }
        let target = try vxText(content, "mailbox")
        _ = try Data(sealed: target, size: 32...32)
        if authenticated {
            guard try mailbox(vxText(content, "read")) == target else { throw VxFailure.invalid }
        }
        if fields.contains("access") {
            let access = try vxText(content, "access")
            guard access != target, access != content["read"] as? String else { throw VxFailure.invalid }
            _ = try Data(sealed: access, size: 32...32)
        }
        if path == "send" {
            _ = try Data(sealed: vxText(content, "id"), size: 16...16)
            _ = try Data(sealed: vxText(content, "data", limit: 87_382), size: 32...65_536)
        }
        if path == "ack" {
            guard let ids = content["ids"] as? [String], (1...8).contains(ids.count), Set(ids).count == ids.count
            else { throw VxFailure.invalid }
            for id in ids { _ = try Data(sealed: id, size: 16...16) }
        }
    }

    static func request(_ path: String, _ fields: VXJSON) throws -> Data {
        let bytes = try vxData(fields)
        try check(path, body: bytes, authenticated: path != "send")
        return bytes
    }

    static func expiry(_ data: Data, at: Int64, owner: String) throws -> Int64 {
        let object = try vxObject(data, limit: 24_576)
        guard at > 0, at <= Int64.max - lifetime - skew, let body = object["body"] as? String else {
            throw VxFailure.invalid
        }
        // The private group envelope travels only in a verified direct
        // mailbox. Its own absolute expiry stays inside the sealed packet.
        if object[VxRosterBook.field] != nil {
            return try VxRosterBook.expiry(data,now:at)
        }
        // Invitations and authenticated room controls require the parent event.
        let excluded: Set<String> = [
            control, mode, "com.vellivex.automatic.v1", "com.vellivex.protected.v1",
            "com.vellivex.group_label.v1", "com.vellivex.group_profile.v1", "com.vellivex.text_timer.v1",
            "com.vellivex.call", "com.vellivex.group_call", "com.vellivex.private_thread", "com.vellivex.roster.v2"
        ]
        guard excluded.isDisjoint(with: object.keys) else { throw VxFailure.unsupported }
        if let card = try VxLocationPoint.decode(object,at:at) { return card.expires }
        if StudioAttachment.recognizes(data) {
            guard let colon = owner.firstIndex(of: ":") else { throw VxFailure.unsupported }
            let server = String(owner[owner.index(after: colon)...])
            if object[StudioOnce.field] != nil {
                _ = try StudioOnce.info(data, server: server)
                return .max
            }
            return try StudioTimed.deadline(data, sentAt: at, server: server)
        }
        guard object["msgtype"] as? String == "m.text" else { throw VxFailure.unsupported }
        if object[timed] != nil {
            guard let timer = object[timed] as? VXJSON, timer.count == 3,
                  try vxInt(timer["version"]) == 1, body == "Disappearing message · open in an updated Vellivex Messenger"
            else { throw VxFailure.invalid }
            try nonblank(vxText(timer, "text", limit: 4096))
            let duration = try vxInt(timer["duration_ms"])
            guard validTimer(duration),
                  at < Int64.max - duration else { throw VxFailure.invalid }
            return at + duration
        }
        try nonblank(body, limit: 24_576)
        return .max
    }
}
