// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import MatrixRustSDK

enum VxMatrixRecovery: Equatable {
    case checking, newKey, needKey, ready, unavailable
}

struct VxMatrixRoom: Equatable, Identifiable {
    let id, title, peer: String
    let invited, trusted: Bool
}

struct VxMatrixPair: Equatable {
    let roomID, owner, peer, ownerKey, peerKey: String
}

struct VxMatrixEvent: Equatable, Identifiable {
    let pair: VxMatrixPair
    let id, sender, content: String
    let timestamp: Int64
}

enum VxMatrixRules {
    static let setup = "com.vellivex.group.setup.v1"
    static let home = "https://messenger.vellivex.com"

    static func local(_ user: String) -> Bool {
        let suffix = ":messenger.vellivex.com"
        guard user.hasPrefix("@"), user.hasSuffix(suffix), user.utf8.count <= 255 else { return false }
        let value = user.dropFirst().dropLast(suffix.count)
        return !value.isEmpty && value.utf8.allSatisfy {
            (48...57).contains($0) || (65...90).contains($0) ||
            (97...122).contains($0) || [95, 46, 61, 43, 47, 45].contains($0)
        }
    }

    static func device(_ value: String?) -> Bool {
        guard let value, value != "*", (1...256).contains(value.utf8.count) else { return false }
        return value.utf8.allSatisfy { (33...126).contains($0) }
    }

    static func validRoom(_ room: String) -> Bool {
        room.first == "!" && (2...255).contains(room.utf8.count) &&
            room.utf8.allSatisfy { (33...126).contains($0) }
    }

    static func key(_ value: String?) -> Bool {
        guard let value, (43...44).contains(value.utf8.count) else { return false }
        return (try? VxDirectory.keyBytes(value)) != nil
    }

    static func acceptsIdentity(verified: Bool, previous: Bool, violation: Bool, master: String?) -> Bool {
        key(master) && !violation && (verified || !previous)
    }

    static func shields(normal: ShieldState, strict: ShieldState, first: Bool) -> Bool {
        normal == .none && (strict == .none || (first && strict == .red(code: .unverifiedIdentity)))
    }

    static func origin(_ info: EventEncryptionInfo?, sender: String, first: Bool, room: Bool) -> Bool {
        guard let info, sender == info.senderId, device(info.senderDeviceId), key(info.senderCurve25519Key),
              !room || info.sessionId?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false else { return false }
        return shields(normal: info.shieldState, strict: info.shieldStateStrict, first: first)
    }

    /// Transport only the protected envelope. Never send fallback text, an
    /// arbitrary raw Matrix command or a packet for a previous audience.
    static func packet(_ content: String, pair: VxMatrixPair, sender: String) throws -> VxPacket {
        guard content.utf8.count < 45_000, sender == pair.owner || sender == pair.peer else { throw VxFailure.invalid }
        let packet = try VxPacket.parse(content)
        guard packet.sender == sender, packet.recipient == (sender == pair.owner ? pair.peer : pair.owner),
              packet.tag.utf8.count == 44 else { throw VxFailure.invalid }
        _ = try vxDecode(packet.tag, size: 32)
        return packet
    }

    static func control(_ raw: String, pair: VxMatrixPair, sender: String) throws {
        let wrapper = try vxObject(Data(raw.utf8), limit: 40_999)
        guard wrapper.count == 2, wrapper["room"] as? String == pair.roomID,
              let setup = wrapper["setup"] as? VXJSON else { throw VxFailure.invalid }
        let value = try packet(String(decoding: vxData(setup), as: UTF8.self), pair: pair, sender: sender)
        guard value.kind != "data" else { throw VxFailure.invalid }
    }

    static func message(pair: VxMatrixPair, id: String, sender: String,
                        timestamp: UInt64, content: String) throws -> VxMatrixEvent {
        guard id.hasPrefix("$"), (2...255).contains(id.utf8.count),
              id.utf8.allSatisfy({ (33...126).contains($0) }), timestamp > 0,
              let sent = Int64(exactly: timestamp) else { throw VxFailure.invalid }
        _ = try packet(content, pair: pair, sender: sender)
        return VxMatrixEvent(pair: pair, id: id, sender: sender, content: content, timestamp: sent)
    }

    static func prepareStore(_ directory: URL, cutoff: Int64?) throws -> (Int64, Bool) {
        let files = FileManager.default
        guard directory.isFileURL, directory.path != "/" else { throw VxFailure.storage }
        try files.createDirectory(at: directory, withIntermediateDirectories: true)
        guard try directory.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink != true else {
            throw VxFailure.storage
        }
        var location = directory
        var flags = URLResourceValues()
        flags.isExcludedFromBackup = true
        try location.setResourceValues(flags)
        #if os(iOS)
        try files.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: directory.path)
        #endif
        let crypto = directory.appendingPathComponent("matrix-sdk-crypto.sqlite3")
        let prior = (try? crypto.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]))
        let restored = prior?.isRegularFile == true && prior?.isSymbolicLink != true && (prior?.fileSize ?? 0) > 0
        let file = directory.appendingPathComponent("conversation-start.v1")
        if files.fileExists(atPath: file.path) {
            guard let value = Int64(try String(contentsOf: file, encoding: .utf8)), value > 0,
                  cutoff == nil || cutoff == value else { throw VxFailure.storage }
            return (value, restored)
        }
        let value = cutoff ?? vxNow()
        guard value > 0 else { throw VxFailure.storage }
        try String(value).write(to: file, atomically: true, encoding: .utf8)
        return (value, restored)
    }
}
