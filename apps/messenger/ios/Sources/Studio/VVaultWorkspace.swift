// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Short-lived tool state. A result belongs to one signed-in session, tool,
/// input revision and foreground interval. It never goes to account storage.
struct VVaultWorkspace {
    enum Mode: Sendable { case encrypt, decrypt, relay }
    enum Result: Sendable { case encrypted(VVaultPackage), plaintext(String) }

    struct Job: Sendable, CustomStringConvertible {
        fileprivate let owner: UUID
        fileprivate let id: UUID
        fileprivate let mode: Mode
        fileprivate let input: String
        fileprivate let passphrase: String
        var description: String { "Pending VVault operation" }

        func run() throws -> Result {
            try Task.checkCancellation()
            switch mode {
            case .encrypt:
                return .encrypted(try VVaultCrypto.encrypt(input, passphrase: passphrase))
            case .decrypt:
                return .plaintext(try VVaultCrypto.decrypt(VVaultPackage(input), passphrase: passphrase))
            case .relay:
                guard passphrase.isEmpty else { throw VVaultPackage.Failure.invalid }
                return .encrypted(try VVaultPackage(input))
            }
        }
    }

    static let timeout: TimeInterval = 120
    let relay: Bool
    private(set) var owner: UUID?
    private(set) var mode: Mode
    private(set) var input = ""
    private(set) var passphrase = ""
    private(set) var result: Result?
    private(set) var generation = UUID()
    private(set) var busy = false
    private(set) var notice: String?
    private var last: TimeInterval?

    init(relay: Bool) {
        self.relay = relay
        mode = relay ? .relay : .encrypt
    }

    var ready: Bool {
        guard owner != nil, !busy, !input.isEmpty, result == nil else { return false }
        switch mode {
        case .encrypt: return !relay && (14...1024).contains(passphrase.utf16.count)
        case .decrypt: return !relay && passphrase.utf16.count <= 1024
        case .relay: return relay && passphrase.isEmpty
        }
    }

    func current(_ session: UUID?, now: TimeInterval) -> Bool {
        guard session != nil, session == owner, now.isFinite, now >= 0 else { return false }
        guard let last else { return true }
        return now >= last && now - last < Self.timeout
    }

    mutating func start(_ session: UUID?, initial: VVaultPackage? = nil, now: TimeInterval) {
        self = Self(relay: relay)
        guard let session, now.isFinite, now >= 0 else { return }
        owner = session
        if let initial { load(initial, now: now) }
    }

    mutating func clear(_ message: String? = nil) {
        generation = UUID()
        busy = false
        input = ""
        passphrase = ""
        result = nil
        last = nil
        notice = message
    }

    /// Clock reversal and stale ownership both invalidate work in progress.
    @discardableResult
    mutating func check(_ session: UUID?, now: TimeInterval) -> Bool {
        if current(session, now: now) { return true }
        if session == nil || session != owner { self = Self(relay: relay) }
        else { clear("Cleared after two minutes of inactivity.") }
        return false
    }

    mutating func select(_ choice: Mode) {
        guard !relay, choice != .relay, choice != mode else { return }
        clear()
        mode = choice
    }

    private mutating func edit(_ now: TimeInterval) -> Bool {
        guard check(owner, now: now) else { return false }
        generation = UUID()
        result = nil
        notice = nil
        busy = false
        last = now
        return true
    }

    mutating func setInput(_ text: String, now: TimeInterval) {
        guard edit(now) else { return }
        let limit = mode == .encrypt ? VVaultPackage.plaintextLimit : VVaultPackage.inputLimit
        guard text.utf8.count <= limit else { clear("Input too large. Choose a smaller message or file."); return }
        input = text
    }

    mutating func setPassphrase(_ text: String, now: TimeInterval) {
        guard !relay, edit(now) else { return }
        guard text.utf16.count <= 1024 else {
            passphrase = ""
            notice = "Passphrase too long. Enter up to 1,024 characters."
            return
        }
        passphrase = text
    }

    mutating func load(_ package: VVaultPackage, now: TimeInterval) {
        guard edit(now) else { return }
        if !relay { mode = .decrypt }
        passphrase = ""
        input = package.text
    }

    mutating func beginFile(now: TimeInterval) -> UUID? {
        guard !busy, mode != .encrypt, edit(now) else { return nil }
        input = ""
        passphrase = ""
        busy = true
        return generation
    }

    mutating func finishFile(_ token: UUID, package: VVaultPackage?, session: UUID?, now: TimeInterval) {
        guard token == generation, busy, check(session, now: now) else { return }
        guard let package else { clear("Choose a valid encrypted VVault file."); return }
        load(package, now: now)
    }

    mutating func begin(session: UUID?, now: TimeInterval) -> Job? {
        guard check(session, now: now), let session, ready, edit(now) else { return nil }
        let job = Job(owner: session, id: generation, mode: mode, input: input, passphrase: passphrase)
        passphrase = ""
        busy = true
        return job
    }

    mutating func finish(_ job: Job, result completed: Result?, session: UUID?, now: TimeInterval) {
        guard job.id == generation, job.mode == mode, job.owner == owner, busy,
              check(session, now: now) else { return }
        busy = false
        generation = UUID()
        last = now
        switch (mode, completed) {
        case (.encrypt, .encrypted), (.relay, .encrypted), (.decrypt, .plaintext):
            input = ""
            result = completed
        default:
            result = nil
            switch mode {
            case .encrypt: notice = "Couldn’t encrypt. Check the message and passphrase."
            case .decrypt: notice = "Couldn’t open this message. Check the passphrase and encrypted package."
            case .relay: notice = "Invalid VVault package. Choose another file or paste an encrypted package."
            }
        }
    }

    func package(session: UUID?, now: TimeInterval) -> VVaultPackage? {
        guard current(session, now: now), !busy, mode != .decrypt, case .encrypted(let package) = result
        else { return nil }
        return package
    }
}

/// The file exporter may request contents on another queue. A dismissed or
/// expired sheet must not obtain a fresh copy after its authorisation ended.
final class VVaultExport: @unchecked Sendable {
    private let lock = NSLock()
    private var package: VVaultPackage?
    private let started: TimeInterval
    private let lifetime: TimeInterval

    init?(workspace: VVaultWorkspace, session: UUID?, now: TimeInterval, accessRemaining: TimeInterval) {
        guard let package = workspace.package(session: session, now: now), let last = workspace.lastInput,
              accessRemaining.isFinite, accessRemaining > 0 else { return nil }
        self.package = package
        started = now
        lifetime = min(accessRemaining, VVaultWorkspace.timeout - (now - last))
    }

    func invalidate() {
        lock.lock()
        defer { lock.unlock() }
        package = nil
    }

    func contents(now: TimeInterval) throws -> Data {
        lock.lock()
        defer { lock.unlock() }
        guard let package, now >= started, now - started < lifetime else {
            self.package = nil
            throw VVaultPackage.Failure.unavailable
        }
        return Data(package.text.utf8)
    }
}

private extension VVaultWorkspace {
    var lastInput: TimeInterval? { last }
}
