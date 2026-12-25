// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

typealias ProtectionAccount = (userID: String, deviceID: String, entitled: Bool)
typealias ProtectionRequest = @MainActor (String, String, Data?, Bool) async throws -> Data

enum ProtectionServerAction: String, Codable, Identifiable {
    case enroll, revoke, close
    var id: String { rawValue }
    var change: ProtectionChange {
        switch self {
        case .enroll: return .emergency
        case .revoke: return .removeEmergency
        case .close: return .differentAccount
        }
    }
    var title: String {
        switch self {
        case .enroll: return "Enable account closure"
        case .revoke: return "Revoke emergency access"
        case .close: return "Close account and start fresh"
        }
    }
}

/// Kept separately from account storage. No PIN, email address, one-time code,
/// sign-in token or recovery key is written into the deletion journal.
struct ProtectionTicket: Codable, Equatable {
    enum Phase: String, Codable { case preparing, armed, local, pending }
    var phase: Phase
    var credential: String
    var userID = ""
    var deviceID = ""
    var action: ProtectionServerAction?
    var challenge: String?
    var submitted = false

    func validate() throws {
        guard credential.utf8.count == 43, credential.utf8.allSatisfy({
            (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 45 || $0 == 95
        }) else { throw ProtectionFailure.storage }
        if phase == .pending {
            guard userID.isEmpty, deviceID.isEmpty else { throw ProtectionFailure.storage }
        } else {
            guard !userID.isEmpty, !deviceID.isEmpty else { throw ProtectionFailure.storage }
        }
        if phase == .preparing {
            guard action == .enroll || action == .close else { throw ProtectionFailure.storage }
        } else if phase == .armed {
            guard action == nil || action == .revoke else { throw ProtectionFailure.storage }
        } else {
            guard action == nil && challenge == nil && !submitted else { throw ProtectionFailure.storage }
        }
        if action != nil {
            guard let challenge, (1...256).contains(challenge.utf8.count) else { throw ProtectionFailure.storage }
        } else if challenge != nil || submitted { throw ProtectionFailure.storage }
    }
}

protocol ProtectionTicketStoring {
    func readTicket() throws -> ProtectionTicket?
    func writeTicket(_ ticket: ProtectionTicket?) throws
}

@MainActor
final class ProtectionAccountActions {
    private let store: ProtectionTicketStoring
    private let account: @MainActor () -> ProtectionAccount?
    private let request: ProtectionRequest
    let eraseLocal: ProtectionOperation
    private(set) var ticket: ProtectionTicket?
    private(set) var failed = false
    private(set) var busy = false
    var hasAccount: Bool { account() != nil }
    var closing: Bool { ticket?.phase == .local || ticket?.phase == .pending }
    var armed: Bool { ticket?.phase == .armed }
    var allowsEmergency: Bool {
        guard let ticket, let owner = account() else { return false }
        return !failed && armed && owner.entitled && same(owner, ticket) && !ticket.submitted
    }
    var canSignOut: Bool { !failed && !busy && ticket == nil }

    init(account: @escaping @MainActor () -> ProtectionAccount?, request: @escaping ProtectionRequest,
         eraseLocal: @escaping ProtectionOperation, store: ProtectionTicketStoring = ProtectionTicketKeychain()) {
        self.account = account
        self.request = request
        self.eraseLocal = eraseLocal
        self.store = store
        reload()
    }

    func reload() {
        guard !busy else { return }
        do {
            let saved = try store.readTicket()
            try saved?.validate()
            ticket = saved
            failed = false
        } catch { failed = true }
    }

    private func save(_ next: ProtectionTicket?) throws {
        do {
            try next?.validate()
            try store.writeTicket(next)
            ticket = next
        } catch {
            failed = true
            throw ProtectionFailure.storage
        }
    }

    private func same(_ live: ProtectionAccount, _ value: ProtectionTicket) -> Bool {
        live.userID == value.userID && live.deviceID == value.deviceID
    }

    private func owner(_ action: ProtectionServerAction, checking value: ProtectionTicket? = nil) throws -> ProtectionAccount {
        guard !failed, let live = account(), !live.userID.isEmpty, !live.deviceID.isEmpty,
              action == .revoke || live.entitled else { throw ProtectionFailure.unavailable }
        if let value, !same(live, value) { throw ProtectionFailure.blocked }
        return live
    }

    private func post(_ route: String, _ body: [String: String]) async throws -> [String: Any] {
        guard ["request", "confirm", "execute", "status"].contains(route) else { throw ProtectionFailure.operation }
        let data = try JSONSerialization.data(withJSONObject: body)
        let reply = try await request("POST", "/_synapse/client/vellivex/erasure/" + route, data, route != "execute")
        guard (2...4096).contains(reply.count),
              let object = try JSONSerialization.jsonObject(with: reply) as? [String: Any] else { throw ProtectionFailure.operation }
        return object
    }

    func begin(_ action: ProtectionServerAction, email: String) async throws {
        guard !busy, !closing else { throw ProtectionFailure.blocked }
        let address = email.trimmingCharacters(in: .whitespacesAndNewlines)
        let parts = address.split(separator: "@", omittingEmptySubsequences: false)
        guard parts.count == 2, !parts.contains(where: { $0.isEmpty }),
              address.utf8.count <= 254, !address.contains(where: { $0.isWhitespace }) else { throw ProtectionFailure.operation }
        let current = ticket
        let live = try owner(action, checking: current)
        if let current {
            guard !current.submitted, current.action == action || (current.phase == .armed && action == .revoke)
                else { throw ProtectionFailure.blocked }
        } else if action == .revoke { throw ProtectionFailure.unavailable }
        busy = true
        defer { busy = false }
        let response = try await post("request", ["action": action.rawValue, "email": address])
        let checked = try owner(action, checking: current)
        guard checked.userID == live.userID, checked.deviceID == live.deviceID, ticket == current,
              let challenge = response["challenge_id"] as? String, (1...256).contains(challenge.utf8.count)
            else { throw ProtectionFailure.blocked }
        var draft: ProtectionTicket
        if let current { draft = current }
        else {
            let credential = try ProtectionDerivation.salt().base64EncodedString()
                .replacingOccurrences(of: "=", with: "").replacingOccurrences(of: "+", with: "-")
                .replacingOccurrences(of: "/", with: "_")
            draft = ProtectionTicket(phase: .preparing, credential: credential, userID: live.userID, deviceID: live.deviceID)
        }
        draft.action = action
        draft.challenge = challenge
        try save(draft)
    }

    func cancelUnsubmitted() throws {
        guard var ticket, !busy, !closing, !ticket.submitted, ticket.action != nil else { throw ProtectionFailure.blocked }
        ticket.action = nil
        ticket.challenge = nil
        try save(armed ? ticket : nil)
    }

    /// Consent and the email code are sent only by an explicit user action.
    /// If the response is lost, recovery checks the same receipt, never the code.
    func confirm(_ action: ProtectionServerAction, code: String) async throws {
        guard !busy, !closing, var draft = ticket, draft.action == action, let id = draft.challenge,
              !draft.submitted, code.utf8.count == 8, code.utf8.allSatisfy({ (48...57).contains($0) })
              else { throw ProtectionFailure.operation }
        _ = try owner(action, checking: draft)
        busy = true
        defer { busy = false }
        draft.submitted = true
        try save(draft)
        var body = ["action": action.rawValue, "challenge_id": id, "code": code]
        if action != .revoke { body["credential"] = draft.credential }
        let response = try await post("confirm", body)
        guard ticket == draft, let state = response["state"] as? String else { throw ProtectionFailure.operation }
        try accept(draft, action: action, state: state)
    }

    private func accept(_ draft: ProtectionTicket, action: ProtectionServerAction, state: String) throws {
        guard ticket == draft, draft.submitted, draft.action == action else { throw ProtectionFailure.blocked }
        if let live = account(), !same(live, draft) { throw ProtectionFailure.blocked }
        let ticket = ProtectionTicket(phase: action == .close ? .local : .armed, credential: draft.credential,
                                      userID: draft.userID, deviceID: draft.deviceID)
        switch (action, state) {
        case (.enroll, "armed"): try save(ticket)
        case (.revoke, "unarmed"): try save(nil)
        case (.close, "pending"), (.close, "complete"): try save(ticket)
        default: throw ProtectionFailure.operation
        }
    }

    func reconcile() async throws {
        guard !failed, !busy, var draft = ticket, let action = draft.action, draft.submitted else { return }
        busy = true
        defer { busy = false }
        let body = ["credential": draft.credential]
        let state: String?
        if action == .close {
            // This separate, fresh receipt is only for a user-confirmed close.
            // Never probe an armed emergency token with the destructive endpoint.
            do { state = try await post("execute", body)["state"] as? String }
            catch {
                guard let live = account(), same(live, draft) else { throw ProtectionFailure.blocked }
                state = try await post("status", body)["state"] as? String
            }
        } else {
            guard let live = account(), same(live, draft) else { throw ProtectionFailure.blocked }
            state = try await post("status", body)["state"] as? String
        }
        guard ticket == draft, let state else { throw ProtectionFailure.operation }
        if (action == .revoke && state == "armed") || (action != .revoke && state == "unarmed") {
            draft.submitted = false
            try save(draft)
            return
        }
        try accept(draft, action: action, state: state)
    }

    /// Authorization is committed before local data is touched. Completion of
    /// an existing authorization is independent of subsequent billing changes.
    func stageEmergency() throws {
        guard !failed, let ticket, ticket.phase == .armed, !ticket.submitted,
              let live = account(), same(live, ticket) else { throw ProtectionFailure.blocked }
        try save(ProtectionTicket(phase: .local, credential: ticket.credential,
                                  userID: ticket.userID, deviceID: ticket.deviceID))
    }

    func purge(_ operation: ProtectionOperation) async throws {
        guard !busy, !failed, let value = ticket, value.phase == .local else { throw ProtectionFailure.blocked }
        busy = true
        defer { busy = false }
        if let live = account(), !same(live, value) { throw ProtectionFailure.blocked }
        // The host purge must be idempotent. A previous pass can have cleared
        // its in-memory session while leaving files which still need removal.
        try await operation()
        guard ticket == value, account() == nil else { throw ProtectionFailure.operation }
        try save(ProtectionTicket(phase: .pending, credential: value.credential))
    }

    func execute() async throws {
        guard !busy, !failed, let value = ticket, value.phase == .pending else { throw ProtectionFailure.blocked }
        busy = true
        defer { busy = false }
        let response = try await post("execute", ["credential": value.credential])
        guard value == ticket else { throw ProtectionFailure.blocked }
        switch response["state"] as? String {
        case "complete": try save(nil)
        case "pending": return
        default: throw ProtectionFailure.operation
        }
    }
}
