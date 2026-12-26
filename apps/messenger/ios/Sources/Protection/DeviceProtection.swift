// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import Combine

typealias ProtectionOperation = @MainActor () async throws -> Void

@MainActor
final class DeviceProtection: ObservableObject {
    let linkedDevices = LinkedDeviceSignOut()
    @Published private(set) var mode: ProtectionMode = .checking
    @Published private(set) var busy = false
    @Published private(set) var captured = false
    @Published private(set) var screenshotNotice = false
    @Published private(set) var error: ProtectionFailure?
    @Published private(set) var hardened = false
    @Published private var record: ProtectionRecord?
    @Published private(set) var accountActions: ProtectionAccountActions?
    @Published private(set) var settingsReview: VGuardSettingsReview?

    // Opening the public checklist discards the existing unlock. Returning
    // from Settings never authenticates, extends a grant or changes retries.
    @discardableResult
    func beginVGuardReview(_ grant: VGuardScope) -> Bool {
        guard isUnlocked, isEnabled, !busy, !captured, hardened,
              accountActions?.permitsReview(grant) == true else { return false }
        lock()
        guard mode == .locked else { return false }
        settingsReview = VGuardSettingsReview(grant: grant)
        return true
    }

    var currentReview: VGuardSettingsReview? {
        guard mode == .locked, hardened, isEnabled, !captured,
              let review = settingsReview, !review.returning, review.current(),
              accountActions?.permitsReview(review.grant) == true else { return nil }
        return review
    }

    func markReview(_ page: VGuardSettingsReview.Page, id: UUID) {
        guard var review = currentReview, review.id == id else { return }
        review.toggle(page)
        settingsReview = review
    }

    func finishReview(id: UUID, returnToVGuard: Bool) {
        guard var review = currentReview, review.id == id else { return }
        review.finish()
        settingsReview = returnToVGuard ? review : nil
    }

    func retireStaleReview() {
        guard let review = settingsReview else { return }
        if !review.current() || !hardened || accountActions?.permitsReview(review.grant) != true {
            settingsReview = nil
        }
    }

    func consumeVGuardReturn(_ model: VxMessenger) -> Bool {
        guard let review = settingsReview, isUnlocked else { return false }
        settingsReview = nil
        return review.returning && review.current() && hardened &&
            accountActions?.permitsReview(review.grant) == true &&
            VGuardPhone.scope(model, self) == review.grant
    }

    // Set by the host for the current local session, never stored as an entitlement.
    var maximumRequested: @MainActor () -> Bool = { false }

    func recheckMaximumPIN(_ pin: String) async throws {
        guard isUnlocked, isEnabled, !busy, !captured else { throw ProtectionFailure.unavailable }
        busy = true
        defer { busy = false }
        approval = nil
        let version = revision
        guard try await verify(pin, onLockScreen: false) == .normal, version == revision,
              isUnlocked, isEnabled, !Task.isCancelled else { throw ProtectionFailure.denied }
    }

    var canEnableHoldToRead: Bool {
        !maximumRequested() && isUnlocked && !captured && hardened && accountActions?.permitsHoldToRead == true
    }

    func setHoldToRead(_ enabled: Bool, defaults: UserDefaults = .standard) throws {
        guard !maximumRequested(), !busy, isUnlocked, !captured, !enabled || canEnableHoldToRead else {
            throw ProtectionFailure.unavailable
        }
        defaults.set(enabled, forKey: ProtectionReadPreference.key)
        guard defaults.bool(forKey: ProtectionReadPreference.key) == enabled else { throw ProtectionFailure.storage }
    }

    var canSignOut: Bool {
        isUnlocked && !busy && !emergencyConfigured && accountActions?.canSignOut != false
    }
    var serverClosing: Bool { accountActions?.ticket?.awaitingServer == true }
    var replacingProfile: Bool { accountActions?.ticket?.replacing == true }
    private var serviceEmergency: Bool {
        record?.serverBound == true || accountActions?.hasAccount == true || accountActions?.ticket != nil
    }

    var isUnlocked: Bool { mode == .open }
    var isEnabled: Bool { record != nil }
    // A receipt is required to opt in. Expiry must never move a draft to
    // the system keyboard, or expose a previously shuffled PIN layout.
    var shuffledTextEnabled: Bool { record?.shuffleTyping == true }
    func protectedTyping(in scope: ProtectionTypingScope) -> Bool {
        guard let record else { return false }
        return record.protectsTyping(key:accountActions?.typingKey(scope,salt:record.salt))
    }

    func typingChange(for scope: ProtectionTypingScope, enabled: Bool) -> ProtectionChange? {
        guard let record, isUnlocked, !captured, !record.shuffleTyping,
              let key = accountActions?.typingKey(scope,salt:record.salt),
              record.protectsTyping(key:key) != enabled,
              !enabled || (canEnableCover && (record.shuffledChats?.count ?? 0) < ProtectionRecord.privateChatLimit)
        else { return nil }
        return .chatTyping(scope,key,enabled)
    }

    private func currentTypingChange(_ change: ProtectionChange) -> Bool {
        guard case .chatTyping(let scope,_,let enabled) = change else { return true }
        return typingChange(for:scope,enabled:enabled) == change
    }

    var shuffledPINEnabled: Bool { record?.shufflePIN == true }
    var emergencyConfigured: Bool { record?.emergency != nil }
    var biometricEnabled: Bool { record?.biometricTag != nil }
    var canOfferBiometry: Bool { biometricEnabled || biometric.available }
    var decoyConfigured: Bool { record?.decoy != nil }
    private var featureOwner: ProtectionFeatureOwner? { hardened ? accountActions?.featureOwner : nil }
    var canEnableCover: Bool { isUnlocked && featureOwner != nil }
    var retryAt: TimeInterval { record?.retryAt ?? 0 }

    private let store: ProtectionStoring
    private let biometric: ProtectionBiometricStoring
    private var biometricPrompt = false
    private let derive: @Sendable (String, Data) throws -> Data
    private let time: () -> TimeInterval
    private let cleanUp: @MainActor () -> Void
    private var foreground = false
    private var requiresReturn = false
    private var loaded = false
    private var authenticated = false
    private var showingDecoy = false
    private var revision: UInt64 = 0
    private var approval: (change: ProtectionChange, revision: UInt64, expiry: TimeInterval, owner: ProtectionFeatureOwner?)?

    init(store: ProtectionStoring = ProtectionKeychain(),
         biometric: ProtectionBiometricStoring = ProtectionBiometricKeychain(),
         derive: @escaping @Sendable (String, Data) throws -> Data = { try ProtectionDerivation.token($0, salt: $1) },
         time: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 },
         cleanUp: @escaping @MainActor () -> Void = { ProtectionNotices.clearAll() }) {
        self.store = store
        self.biometric = biometric
        self.derive = derive
        self.time = time
        self.cleanUp = cleanUp
    }

    private func invalidate() {
        if biometricPrompt {
            biometricPrompt = false
            biometric.cancel()
        }
        revision &+= 1
        approval = nil
        authenticated = false
        showingDecoy = false
        error = nil
    }

    private func display() {
        let next: ProtectionMode
        if !foreground { next = .shielded }
        else if captured || requiresReturn { next = .capture }
        else if !loaded || accountActions?.failed == true { next = .unavailable }
        else if record?.removing == true || accountActions?.closing == true { next = .erasing }
        else if record != nil && !authenticated { next = showingDecoy && decoyConfigured ? .decoy : .locked }
        else { next = .open }
        if settingsReview != nil {
            switch next {
            case .locked, .shielded: break
            case .open where settingsReview?.returning == true: break
            default: settingsReview = nil
            }
        }
        if mode != next { mode = next }
    }

    /// Returns true once per positive capture transition, including a cold start.
    @discardableResult
    func update(active: Bool, captured nowCaptured: Bool, hardened entitled: Bool,
                inactivePrompt: Bool = false) -> Bool {
        let beganCapture = !captured && nowCaptured
        let restarting = active && !foreground
        // A biometric system sheet may briefly make this scene inactive.
        // The shield remains in place. Backgrounding always revokes the grant.
        if beganCapture || (!active && (foreground || biometricPrompt) && !(biometricPrompt && inactivePrompt)) {
            invalidate()
        }
        if captured != nowCaptured { captured = nowCaptured }
        if beganCapture { requiresReturn = true; linkedDevices.discard() }
        if settingsReview != nil && (nowCaptured || !entitled) { settingsReview = nil }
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
        accountActions?.reload()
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

    /// iOS reports a screenshot only after taking it. No PIN is evaluated
    /// here. A screenshot over the lock screen cannot trigger an operation.
    @discardableResult
    func screenshotTaken() -> Bool {
        guard foreground, !captured, isUnlocked, isEnabled else { return false }
        invalidate()
        settingsReview = nil
        linkedDevices.discard()
        screenshotNotice = true
        requiresReturn = true
        display()
        return true
    }

    func returnAfterCapture() {
        guard foreground, !captured, requiresReturn else { return }
        requiresReturn = false
        screenshotNotice = false
        invalidate()
        display()
    }

    func lock() {
        linkedDevices.discard()
        if settingsReview != nil { settingsReview = nil }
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
            let old = record?.biometricTag
            record = next
            if let old, old != next?.biometricTag { biometric.remove(old) }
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

    private func verify(_ pin: String, onLockScreen: Bool) async throws -> ProtectionMatch {
        guard var value = record, value.wait(at: time()) == 0 else { throw ProtectionFailure.denied }
        let derived = try await token(pin, salt: value.salt, at: revision)
        let permit = onLockScreen && hardened && (!serviceEmergency ||
            (value.serverBound == true && accountActions?.allowsEmergency == true))
        let match = value.match(derived, permitEmergency: permit, permitDecoy: onLockScreen)
        if match == .rejected {
            value.reject(at: time())
            try persist(value)
            throw ProtectionFailure.denied
        }
        // The decoy is a cover screen only. It must not reset the retry
        // budget protecting the real PIN.
        if match != .decoy, value.failures != 0 {
            value.resetAttempts()
            try persist(value)
        }
        return match
    }

    func backgrounded() {
        if biometricPrompt { invalidate() }
        display()
    }

    func unlockWithBiometry(visible: @escaping @MainActor () -> Bool) async {
        guard mode == .locked, !busy, visible(), let original = record, let tag = original.biometricTag,
              original.wait(at:time()) == 0, !original.removing else { return }
        busy = true
        error = nil
        biometricPrompt = true
        let stamp = revision
        defer {
            biometricPrompt = false
            busy = false
            display()
        }
        let matched = await biometric.read(tag)
        // On some devices the system callback arrives just before activation.
        if matched {
            for _ in 0..<20 where biometricPrompt && (!foreground || !visible()) {
                do { try await Task.sleep(for:.milliseconds(50)) } catch { return }
            }
        }
        guard matched, biometricPrompt, revision == stamp, foreground, visible(), mode == .locked,
              !captured, !requiresReturn, !Task.isCancelled, loaded, record == original,
              accountActions?.closing != true, accountActions?.failed != true,
              (try? store.read()?.checked()) == original else {
            if mode == .locked && stamp == revision { error = .biometry }
            return
        }
        // This grants no settings approval and does not reset PIN retries.
        authenticated = true
    }

    /// The emergency code is recognized only on this screen, never in settings.
    func unlock(_ pin: String, eraseLocal: ProtectionOperation) async {
        guard mode == .locked, !busy else { return }
        busy = true
        error = nil
        defer { busy = false }
        do {
            switch try await verify(pin, onLockScreen: true) {
            case .normal:
                authenticated = true
                display()
            case .decoy:
                // Keep the real session locked. Do not touch deletion tickets,
                // call the account service or run the local removal callback.
                invalidate()
                linkedDevices.discard()
                showingDecoy = true
                display()
            case .emergency:
                guard hardened, var value = record else { return }
                linkedDevices.discard()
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
        guard mode == .erasing, !busy else { return }
        if accountActions?.closing == true {
            await resumeAccountActions()
            return
        }
        guard record?.removing == true else { return }
        busy = true
        defer { busy = false }
        await completeRemoval(eraseLocal)
    }

    private func completeRemoval(_ eraseLocal: ProtectionOperation) async {
        error = nil
        do {
            if record?.serverBound == true {
                guard let actions = accountActions else { throw ProtectionFailure.blocked }
                if actions.armed { try actions.stageEmergency() }
                try await drain(actions, erase: eraseLocal)
            } else {
                cleanUp()
                try await eraseLocal()
                try persist(nil)
                invalidate()
            }
        } catch {
            if loaded { self.error = .operation }
        }
        display()
    }

    /// Grant only one named action for a short foreground interval. The sheet
    /// need not keep the existing PIN while collecting a new one or confirmation.
    func authorize(_ change: ProtectionChange, pin: String) async throws {
        guard mode == .open, !busy, currentTypingChange(change), (!change.needsHardened || hardened),
              (record == nil) == (change == .create) else { throw ProtectionFailure.unavailable }
        busy = true
        defer { busy = false }
        approval = nil
        let owner = change.needsFeatureOwner ? featureOwner : nil
        guard !change.needsFeatureOwner || owner != nil else { throw ProtectionFailure.unavailable }
        if change != .create {
            guard try await verify(pin, onLockScreen: false) == .normal else { throw ProtectionFailure.denied }
        }
        guard currentTypingChange(change), !change.needsFeatureOwner || owner == featureOwner else { throw ProtectionFailure.blocked }
        approval = (change, revision, ProcessInfo.processInfo.systemUptime + 90, owner)
    }

    func apply(_ change: ProtectionChange, pin: String = "", confirmation: String = "",
               confirmed: Bool, replacement: ProtectionOperation? = nil) async throws {
        guard mode == .open, !busy, let grant = approval, grant.change == change,
              grant.revision == revision, ProcessInfo.processInfo.systemUptime < grant.expiry,
              !change.needsHardened || hardened else { throw ProtectionFailure.blocked }
        approval = nil
        guard confirmed, currentTypingChange(change) else { throw ProtectionFailure.blocked }
        if change.needsFeatureOwner {
            guard let owner = grant.owner, owner == featureOwner else { throw ProtectionFailure.blocked }
        }
        if maximumRequested() && (change == .disable || change.replacesAccount) {
            throw ProtectionFailure.blocked
        }
        if change == .emergency && serviceEmergency && accountActions?.allowsEmergency != true {
            throw ProtectionFailure.unavailable
        }
        if (change == .disable || change == .removeEmergency || change.replacesAccount) &&
            accountActions?.ticket != nil { throw ProtectionFailure.blocked }
        if change.replacesAccount && accountActions?.hasAccount == true { throw ProtectionFailure.blocked }
        busy = true
        defer { busy = false }
        var next = record
        if change.needsNewPIN {
            guard ProtectionRecord.valid(pin) else { throw ProtectionFailure.invalidPIN }
            guard pin == confirmation else { throw ProtectionFailure.mismatch }
            let salt = try next?.salt ?? ProtectionDerivation.salt()
            let value = try await token(pin, salt: salt, at: grant.revision)
            guard value != next?.normal && value != next?.emergency && value != next?.decoy
            else { throw ProtectionFailure.duplicate }
            if change == .decoy {
                guard let owner = grant.owner, owner == featureOwner else { throw ProtectionFailure.blocked }
                next?.decoy = value
            }
            if change == .create { next = ProtectionRecord(salt: salt, normal: value) }
            if change == .change {
                next?.normal = value
                next?.biometricTag = nil
            }
            if change == .emergency {
                guard !serviceEmergency || accountActions?.allowsEmergency == true else { throw ProtectionFailure.blocked }
                next?.emergency = value
                next?.serverBound = serviceEmergency
            }
        } else {
            switch change {
            case .biometry(let enabled):
                guard let saved = next, (saved.biometricTag != nil) != enabled else { throw ProtectionFailure.blocked }
                if enabled {
                    let tag = UUID()
                    try biometric.enrol(tag)
                    next?.biometricTag = tag
                } else { next?.biometricTag = nil }
            case .disable: next = nil
            case .removeDecoy: next?.decoy = nil
            case .removeEmergency: next?.emergency = nil; next?.serverBound = nil
            case .shufflePIN(let on): next?.shufflePIN = on
            case .shuffleTyping(let on): next?.shuffleTyping = on
            case .chatTyping(_,let key,let on): try next?.setChatTyping(key:key,enabled:on)
            case .differentAccount, .sameEmail:
                guard let replacement else { throw ProtectionFailure.unavailable }
                // The host revalidates its current account and server capabilities.
                do { try await replacement() }
                catch { lock(); throw ProtectionFailure.operation }
                next?.emergency = nil
                next?.decoy = nil
                next?.biometricTag = nil
                next?.serverBound = nil
                next?.shuffledChats = nil
                cleanUp()
            default: throw ProtectionFailure.unavailable
            }
        }
        do { try persist(next) }
        catch {
            if change == .biometry(true), let tag = next?.biometricTag { biometric.remove(tag) }
            throw error
        }
        if change.replacesAccount { lock() }
        else {
            authenticated = next != nil
            display()
        }
    }
}

@MainActor
extension DeviceProtection {
    func configureAccountActions(account: @escaping @MainActor () -> ProtectionAccount?,
                                 request: @escaping ProtectionRequest,
                                 eraseLocal: @escaping ProtectionOperation,
                                 store: ProtectionTicketStoring = ProtectionTicketKeychain()) {
        guard accountActions == nil else { return }
        accountActions = ProtectionAccountActions(account: account, request: request, eraseLocal: eraseLocal, store: store)
        if loaded { display() }
    }

    func requestAccountCode(_ action: ProtectionServerAction, email: String) async throws {
        guard !(maximumRequested() && action.change.replacesAccount),
              !busy, isUnlocked, isEnabled, action == .revoke || hardened,
              action != .replace || !emergencyConfigured,
              let actions = accountActions else { throw ProtectionFailure.blocked }
        busy = true
        defer { busy = false; display() }
        try await actions.begin(action, email: email)
    }

    func cancelAccountRequest() throws {
        guard !busy, isUnlocked, let actions = accountActions else { throw ProtectionFailure.blocked }
        defer { objectWillChange.send(); display() }
        try actions.cancelUnsubmitted()
    }

    func submitAccountCode(_ action: ProtectionServerAction, code: String, confirmed: Bool) async throws {
        guard !(maximumRequested() && action.change.replacesAccount),
              confirmed, !busy, let actions = accountActions, isUnlocked,
              action != .replace || !emergencyConfigured,
              let grant = approval, grant.change == action.change, grant.revision == revision,
              ProcessInfo.processInfo.systemUptime < grant.expiry,
              action == .revoke || hardened else { throw ProtectionFailure.blocked }
        approval = nil
        busy = true
        defer { busy = false; display() }
        try await actions.confirm(action, code: code)
        if action == .revoke { try removeLocalEmergency() }
        if actions.closing { try await drain(actions, erase: actions.eraseLocal) }
    }

    private func removeLocalEmergency() throws {
        if var saved = record, saved.emergency != nil {
            saved.emergency = nil
            saved.serverBound = nil
            try persist(saved)
        }
    }

    func resumeAccountActions() async {
        guard mode != .decoy, !busy, let actions = accountActions else { return }
        actions.reload()
        guard !actions.failed else { display(); return }
        guard actions.closing || actions.ticket?.submitted == true ||
                (record?.removing == true && record?.serverBound == true && actions.armed) else { return }
        busy = true
        defer { busy = false; display() }
        do {
            let revoking = actions.ticket?.action == .revoke
            try await actions.reconcile()
            if revoking && actions.ticket == nil { try removeLocalEmergency() }
            if actions.armed && record?.removing == true && record?.serverBound == true {
                try actions.stageEmergency()
            }
            if actions.closing { try await drain(actions, erase: actions.eraseLocal) }
        } catch {
            self.error = .operation
        }
    }

    private func drain(_ actions: ProtectionAccountActions, erase: ProtectionOperation) async throws {
        invalidate()
        display()
        if actions.ticket?.needsPurge == true {
            cleanUp()
            try await actions.purge(erase)
        }
        guard actions.ticket?.awaitingServer == true else { throw ProtectionFailure.operation }
        // No deletion credential is removed alongside the local account.
        if record != nil { try persist(nil) }
        try await actions.execute()
        display()
    }
}
