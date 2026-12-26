// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Only the install-salted digest goes to the existing local App Lock item.
enum ProtectionTypingScope: Equatable, CustomStringConvertible, CustomDebugStringConvertible {
    case direct(String), group(String)
    var description: String { "Private chat" }
    var debugDescription: String { description }

    func material(salt: Data, user: String, device: String) -> Data? {
        let kind: String, room: String
        switch self {
        case .direct(let value): kind = "direct"; room = value
        case .group(let value): kind = "group"; room = value
        }
        guard salt.count == 32, !room.isEmpty, !user.isEmpty, !device.isEmpty else { return nil }
        var data = Data("Vellivex.ChatKeyboard.v1".utf8)
        data.append(salt)
        for value in [kind,user,device,room] {
            withUnsafeBytes(of:UInt64(value.utf8.count).bigEndian) { data.append(contentsOf:$0) }
            data.append(contentsOf:value.utf8)
        }
        return data
    }
}

extension ProtectionRecord {
    // Bound the size of the Keychain item. Never evict a user's prior opt-in.
    static let privateChatLimit = 64

    var validChatTyping: Bool {
        guard let keys = shuffledChats else { return true }
        return keys.count <= Self.privateChatLimit && keys.allSatisfy { $0.count == 32 } &&
            Set(keys).count == keys.count
    }

    func protectsTyping(key: Data?) -> Bool {
        if shuffleTyping { return true }
        guard let keys = shuffledChats, !keys.isEmpty else { return false }
        guard let key else { return true } // A missing owner cannot weaken protection.
        return keys.contains(key)
    }

    mutating func setChatTyping(key: Data, enabled: Bool) throws {
        guard key.count == 32, !shuffleTyping, protectsTyping(key:key) != enabled else {
            throw ProtectionFailure.blocked
        }
        var keys = shuffledChats ?? []
        if enabled {
            guard keys.count < Self.privateChatLimit else { throw ProtectionFailure.unavailable }
            keys.append(key)
        } else {
            keys.removeAll { $0 == key }
        }
        shuffledChats = keys.isEmpty ? nil : keys
    }
}
