// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import Combine

typealias ProtectionOperation = @MainActor () async throws -> Void

@MainActor
final class DeviceProtection: ObservableObject {
    @Published private(set) var mode: ProtectionMode = .checking
    @Published private(set) var busy = false
    @Published private(set) var captured = false
    @Published private(set) var error: ProtectionFailure?
    @Published private(set) var hardened = false
    @Published private var record: ProtectionRecord?

    var isUnlocked: Bool { mode == .open }
    var isEnabled: Bool { record != nil }
    var shuffledTextEnabled: Bool { hardened && record?.shuffleTyping == true }
    var shuffledPINEnabled: Bool { hardened && record?.shufflePIN == true }
    var emergencyConfigured: Bool { record?.emergency != nil }
    var retryAt: TimeInterval { record?.retryAt ?? 0 }

    private let store: ProtectionStoring
    private let derive: @Sendable (String, Data) throws -> Data
    private let time: () -> TimeInterval
    private let cleanUp: @MainActor () -> Void
    private var foreground = false
    private var requiresReturn = false
    private var loaded = false
    private var authenticated = false
    private var revision: UInt64 = 0
    private var approval: (change: ProtectionChange, revision: UInt64, expiry: TimeInterval)?

    init(store: ProtectionStoring = ProtectionKeychain(),
         derive: @escaping @Sendable (String, Data) throws -> Data = { try ProtectionDerivation.token($0, salt: $1) },
         time: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 },
         cleanUp: @escaping @MainActor () -> Void = { ProtectionNotices.clearAll() }) {
        self.store = store
        self.derive = derive
        self.time = time
        self.cleanUp = cleanUp
    }

    private func invalidate() {
        revision &+= 1
        approval = nil
        authenticated = false
        error = nil
    }

    private func display() {
        let next: ProtectionMode
        if !foreground { next = .shielded }
        else if captured || requiresReturn { next = .capture }
        else if !loaded { next = .unavailable }
        else if record?.removing == true { next = .erasing }
        else if record != nil && !authenticated { next = .locked }
        else { next = .open }
        if mode != next { mode = next }
    }

    /// Returns true once per positive capture transition, including a cold start.
    @discardableResult
    func update(active: Bool, captured nowCaptured: Bool, hardened entitled: Bool) -> Bool {
        let beganCapture = !captured && nowCaptured
        let restarting = active && !foreground
        if beganCapture || (!active && foreground) { invalidate() }
        if captured != nowCaptured { captured = nowCaptured }
        if beganCapture { requiresReturn = true }
        if hardened != entitled {
            hardened = entitled
            revision &+= 1
            approval = nil
        }
        foreground = active
        if restarting && !busy { reload() }
        else { display() }
        return beganCapture
    }

    func reload() {
        guard foreground && !busy else { return }
        invalidate()
        do {
            let value = try store.read()?.checked()
            guard value != nil || record == nil else { throw ProtectionFailure.storage }
            record = value
            loaded = true
        } catch {
            loaded = false
            self.error = .storage
        }
        display()
    }

    func returnAfterCapture() {
        guard foreground, !captured, requiresReturn else { return }
        requiresReturn = false
        invalidate()
        display()
    }

    func lock() {
        invalidate()
        display()
    }

    func cancelChange() {
        approval = nil
        revision &+= 1
    }

    private func persist(_ next: ProtectionRecord?) throws {
        do {
            if let next { try store.save(next.checked()) }
            else { try store.remove() }
            record = next
        } catch {
            invalidate()
            loaded = false
            self.error = .storage
            display()
            throw ProtectionFailure.storage
        }
    }

    private func token(_ pin: String, salt: Data, at version: UInt64) async throws -> Data {
        guard ProtectionRecord.valid(pin) else { throw ProtectionFailure.invalidPIN }
        let function = derive
        let value = try await Task.detached(priority: .userInitiated) {
            try function(pin, salt)
        }.value
        guard version == revision, foreground, !captured, !requiresReturn,
              !Task.isCancelled else { throw ProtectionFailure.blocked }
        guard value.count == 32 else { throw ProtectionFailure.storage }
        return value
    }

    private func verify(_ pin: String, permitEmergency: Bool) async throws -> ProtectionMatch {
        guard var value = record, value.wait(at: time()) == 0 else { throw ProtectionFailure.denied }
        let derived = try await token(pin, salt: value.salt, at: revision)
        let match = value.match(derived, permitEmergency: permitEmergency && hardened)
        if match == .rejected {
            value.reject(at: time())
            try persist(value)
            throw ProtectionFailure.denied
        }
        if value.failures != 0 {
            value.resetAttempts()
            try persist(value)
        }
        return match
    }

    /// The emergency code is recognized only on this screen, never in settings.
    func unlock(_ pin: String, eraseLocal: ProtectionOperation) async {
        guard mode == .locked, !busy else { return }
        busy = true
        error = nil
        defer { busy = false }
        do {
            switch try await verify(pin, permitEmergency: true) {
            case .normal:
                authenticated = true
                display()
            case .emergency:
                guard hardened, var value = record else { return }
                value.removing = true
                try persist(value)
                invalidate()
                display()
                await completeRemoval(eraseLocal)
            case .rejected: break
            }
        } catch let failure as ProtectionFailure {
            if mode == .locked { error = failure }
        } catch { if mode == .locked { self.error = .storage } }
    }

    /// The durable marker is written before requesting deletion. A failed callback
    /// must never reveal partially erased data. Only retry the already approved job.
    func retryRemoval(_ eraseLocal: ProtectionOperation) async {
        guard mode == .erasing, record?.removing == true, !busy else { return }
        busy = true
        defer { busy = false }
        await completeRemoval(eraseLocal)
    }

    private func completeRemoval(_ eraseLocal: ProtectionOperation) async {
        error = nil
        cleanUp()
        do {
            try await eraseLocal()
            try persist(nil)
            invalidate()
            display()
        } catch {
            if loaded { self.error = .operation }
            display()
        }
    }

    /// Grant only one named action for a short foreground interval. The sheet
    /// need not keep the existing PIN while collecting a new one or confirmation.
    func authorize(_ change: ProtectionChange, pin: String) async throws {
        guard mode == .open, !busy, (!change.needsHardened || hardened),
              (record == nil) == (change == .create) else { throw ProtectionFailure.unavailable }
        busy = true
        defer { busy = false }
        approval = nil
        if change != .create {
            guard try await verify(pin, permitEmergency: false) == .normal else { throw ProtectionFailure.denied }
        }
        approval = (change, revision, ProcessInfo.processInfo.systemUptime + 90)
    }

    func apply(_ change: ProtectionChange, pin: String = "", confirmation: String = "",
               confirmed: Bool, replacement: ProtectionOperation? = nil) async throws {
        guard mode == .open, !busy, let grant = approval, grant.change == change,
              grant.revision == revision, ProcessInfo.processInfo.systemUptime < grant.expiry,
              !change.needsHardened || hardened else { throw ProtectionFailure.blocked }
        approval = nil
        guard confirmed else { throw ProtectionFailure.blocked }
        busy = true
        defer { busy = false }
        var next = record
        if change.needsNewPIN {
            guard ProtectionRecord.valid(pin) else { throw ProtectionFailure.invalidPIN }
            guard pin == confirmation else { throw ProtectionFailure.mismatch }
            let salt = try next?.salt ?? ProtectionDerivation.salt()
            let value = try await token(pin, salt: salt, at: grant.revision)
            guard value != next?.normal && value != next?.emergency else { throw ProtectionFailure.duplicate }
            if change == .create { next = ProtectionRecord(salt: salt, normal: value) }
            if change == .change { next?.normal = value }
            if change == .emergency { next?.emergency = value }
        } else {
            switch change {
            case .disable: next = nil
            case .removeEmergency: next?.emergency = nil
            case .shufflePIN(let on): next?.shufflePIN = on
            case .shuffleTyping(let on): next?.shuffleTyping = on
            case .differentAccount, .sameEmail:
                guard let replacement else { throw ProtectionFailure.unavailable }
                // The host revalidates its current account and server capabilities.
                do { try await replacement() }
                catch { lock(); throw ProtectionFailure.operation }
                next?.emergency = nil
                cleanUp()
            default: throw ProtectionFailure.unavailable
            }
        }
        try persist(next)
        if change.replacesAccount { lock() }
        else {
            authenticated = next != nil
            display()
        }
    }
}
