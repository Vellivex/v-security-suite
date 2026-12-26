// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum ProtectionMode: Equatable {
    case checking, open, locked, decoy, shielded, capture, erasing, unavailable
}

enum ProtectionFailure: Error, Equatable {
    case storage, blocked, invalidPIN, mismatch, duplicate, denied, unavailable, operation, biometry

    var message: String {
        switch self {
        case .storage: return "Could not verify App Lock. Unlock your iPhone and try again."
        case .blocked: return "Reopen Messenger and try again."
        case .invalidPIN: return "Use 6 to 12 digits."
        case .mismatch: return "The two entries did not match. Start again."
        case .duplicate: return "Choose a different PIN."
        case .biometry: return "Biometric unlock is unavailable. Use your Messenger PIN."
        case .denied: return "Incorrect PIN."
        case .unavailable: return "This option is unavailable right now."
        case .operation: return "The change could not be confirmed. Check your account before trying again."
        }
    }
}

enum ProtectionChange: Equatable, Identifiable {
    case create, change, disable, emergency, removeEmergency, decoy, removeDecoy
    case shufflePIN(Bool), shuffleTyping(Bool), biometry(Bool)
    case differentAccount, sameEmail
    case chatTyping(ProtectionTypingScope, Data, Bool)

    var id: String { String(describing: self) }

    var needsNewPIN: Bool {
        switch self {
        case .create, .change, .emergency, .decoy: return true
        default: return false
        }
    }

    var needsHardened: Bool {
        switch self {
        case .emergency, .decoy, .differentAccount, .sameEmail, .shufflePIN(true), .shuffleTyping(true), .chatTyping(_, _, true): return true
        default: return false
        }
    }

    var needsFeatureOwner: Bool {
        switch self {
        case .decoy, .shufflePIN(true), .shuffleTyping(true), .chatTyping(_, _, true): return true
        default: return false
        }
    }

    var replacesAccount: Bool { self == .differentAccount || self == .sameEmail }
}

enum ProtectionEmailCode {
    static let length = 8
    static func valid(_ value: String) -> Bool {
        value.utf8.count == length && value.utf8.allSatisfy { (48...57).contains($0) }
    }
}

enum ProtectionMatch { case normal, emergency, decoy, rejected }

/// Version 1 stores only salted derivations and device preferences in one Keychain item.
/// Updating a PIN preserves the other verifier and its salt.
struct ProtectionRecord: Codable, Equatable {
    private(set) var version = 1
    let salt: Data
    var normal: Data
    var emergency: Data?
    var decoy: Data?
    var serverBound: Bool?
    var biometricTag: UUID?
    var shufflePIN = false
    var shuffleTyping = false
    var shuffledChats: [Data]?
    private(set) var failures = 0
    private(set) var retryAt: TimeInterval = 0
    var removing = false

    init(salt: Data, normal: Data) {
        self.salt = salt
        self.normal = normal
    }

    static func valid(_ pin: String) -> Bool {
        (6...12).contains(pin.utf8.count) && pin.utf8.allSatisfy { (48...57).contains($0) }
    }

    func checked() throws -> Self {
        guard version == 1, validChatTyping, salt.count == 32, normal.count == 32,
              emergency == nil || (emergency?.count == 32 && emergency != normal),
              decoy == nil || (decoy?.count == 32 && decoy != normal && decoy != emergency),
              !removing || emergency != nil,
              (0...12).contains(failures), retryAt.isFinite, retryAt >= 0 else {
            throw ProtectionFailure.storage
        }
        return self
    }

    func match(_ candidate: Data, permitEmergency: Bool, permitDecoy: Bool = false) -> ProtectionMatch {
        let regular = Self.same(candidate, normal)
        let alternate = Self.same(candidate, emergency ?? normal)
        let cover = Self.same(candidate, decoy ?? normal)
        if regular { return .normal }
        if permitEmergency && emergency != nil && alternate { return .emergency }
        if permitDecoy && decoy != nil && cover { return .decoy }
        return .rejected
    }

    // All alternatives have the same fixed size. Compare every byte.
    private static func same(_ left: Data, _ right: Data) -> Bool {
        guard left.count == 32, right.count == 32 else { return false }
        var different: UInt8 = 0
        for (a, b) in zip(left, right) { different |= a ^ b }
        return different == 0
    }

    mutating func reject(at now: TimeInterval) {
        failures = min(12, failures + 1)
        let wait = [0, 0, 0, 0, 5, 15, 30, 60, 120, 300, 600, 900, 1_800][failures]
        retryAt = wait == 0 ? 0 : now + TimeInterval(wait)
    }

    mutating func resetAttempts() {
        failures = 0
        retryAt = 0
    }

    func wait(at now: TimeInterval) -> TimeInterval {
        max(0, retryAt - now)
    }
}

struct ProtectionKeyLayout {
    static let digits = Array("1234567890")
    static let letters = Array("qwertyuiopasdfghjklzxcvbnm")
    static let symbols = Array("1234567890@#%&-+*=!?.,'()/")

    /// Never silently return the same arrangement for two successive shuffles.
    static func shuffle(_ keys: [Character], after old: [Character]) -> [Character] {
        var next = keys.shuffled()
        if keys.count > 1, next == old { next.swapAt(0, 1) }
        return next
    }
}
