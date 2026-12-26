// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CryptoKit
import CoreFoundation

typealias ProtectionAccount = (userID: String, deviceID: String, entitled: Bool)
typealias ProtectionRequest = @MainActor (String, String, Data?, Bool) async throws -> Data

enum ProtectionServerAction: String, Codable, Identifiable {
    case enroll, revoke, close, replace
    var id: String { rawValue }
    var change: ProtectionChange {
        switch self {
        case .enroll: return .emergency
        case .revoke: return .removeEmergency
        case .close: return .differentAccount
        case .replace: return .sameEmail
        }
    }
    var title: String {
        switch self {
        case .enroll: return "Enable account closure"
        case .revoke: return "Revoke emergency access"
        case .close: return "Close account and start fresh"
        case .replace: return "Replace profile and keep email"
        }
    }
}

/// Kept separately from account storage. No PIN, email address, one-time code,
/// sign-in token or recovery key is written into the deletion journal.
struct ProtectionTicket: Codable, Equatable {
    // Keep replacement receipts in distinct phases. A replacement must never
    // enter the billing cancellation or account closure endpoint, even on retry.
    enum Phase: String, Codable { case preparing, armed, local, pending, replacingLocal, replacingPending }
    var needsPurge: Bool { phase == .local || phase == .replacingLocal }
    var awaitingServer: Bool { phase == .pending || phase == .replacingPending }
    var replacing: Bool { action == .replace || phase == .replacingLocal || phase == .replacingPending }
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
        if awaitingServer {
            guard userID.isEmpty, deviceID.isEmpty else { throw ProtectionFailure.storage }
        } else {
            guard !userID.isEmpty, !deviceID.isEmpty else { throw ProtectionFailure.storage }
        }
        if phase == .preparing {
            guard action == .enroll || action == .close || action == .replace else { throw ProtectionFailure.storage }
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

/// Pins a local approval to the device and user whose signed receipt was
/// current when the normal PIN was checked. Never persisted or sent.
struct ProtectionFeatureOwner: Equatable {
    fileprivate let user: String
    fileprivate let device: String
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
    func typingKey(_ scope: ProtectionTypingScope, salt: Data) -> Data? {
        guard !failed, !closing, let live = account(),
              let bytes = scope.material(salt:salt,user:live.userID,device:live.deviceID) else { return nil }
        return Data(SHA256.hash(data:bytes))
    }
    var featureOwner: ProtectionFeatureOwner? {
        guard !failed, !busy, !closing, ticket?.submitted != true,
              let live = account(), live.entitled, !live.userID.isEmpty, !live.deviceID.isEmpty else { return nil }
        if let ticket, !same(live, ticket) { return nil }
        return ProtectionFeatureOwner(user: live.userID, device: live.deviceID)
    }
    var closing: Bool { ticket?.needsPurge == true || ticket?.awaitingServer == true }
    var armed: Bool { ticket?.phase == .armed }
    var allowsEmergency: Bool {
        guard let ticket, let owner = account() else { return false }
        return !failed && armed && owner.entitled && same(owner, ticket) && !ticket.submitted
    }
    // A completed emergency enrollment is not an outstanding account change.
    var blocksMaximumActivation: Bool {
        guard !failed, !busy else { return true }
        guard let ticket else { return false }
        return !allowsEmergency || ticket.action != nil
    }
    func permitsReview(_ grant: VGuardScope) -> Bool {
        !blocksMaximumActivation && grant.allowsReview(account: account(), now: vxNow() / 1_000)
    }
    var permitsHoldToRead: Bool {
        guard !blocksMaximumActivation, !closing, let live = account(),
              !live.userID.isEmpty, !live.deviceID.isEmpty else { return false }
        return live.entitled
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
        guard ["request", "confirm", "execute", "status", "replace-v1/request", "replace-v1/confirm",
               "replace-v1/status"].contains(route) else { throw ProtectionFailure.operation }
        let authenticated = route != "execute" && route != "replace-v1/status"
        let data = try JSONSerialization.data(withJSONObject: body)
        let reply = try await request("POST", "/_synapse/client/vellivex/erasure/" + route, data, authenticated)
        guard (2...4096).contains(reply.count),
              let object = try JSONSerialization.jsonObject(with: reply) as? [String: Any] else { throw ProtectionFailure.operation }
        return object
    }

    /// Consult the authenticated account each time. No email, confirmation
    /// code, receipt or authority to retire a profile is sent by this check.
    func canReplace() async -> Bool {
        guard !busy, ticket == nil, let live = try? owner(.replace),
              let reply = try? await post("status", [:]),
              let current = try? owner(.replace), live.userID == current.userID, live.deviceID == current.deviceID,
              ticket == nil, !busy, !Task.isCancelled, reply["state"] as? String == "unarmed",
              let offered = reply["replace_profile_v1"] as? NSNumber,
              CFGetTypeID(offered) == CFBooleanGetTypeID() else { return false }
        return offered.boolValue
    }

    private func replacementState(_ reply: [String: Any]) throws -> String {
        guard let marker = reply["profile_replacement"] as? NSNumber,
              CFGetTypeID(marker) != CFBooleanGetTypeID(), marker == 1,
              let state = reply["state"] as? String, state == "pending" || state == "complete"
        else { throw ProtectionFailure.operation }
        return state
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
        if action == .replace {
            guard !busy, current == nil || current?.action == .replace else { throw ProtectionFailure.blocked }
            if current == nil {
                guard await canReplace(), !busy, ticket == current, let checked = try? owner(.replace),
                      checked.userID == live.userID, checked.deviceID == live.deviceID else {
                    throw ProtectionFailure.unavailable
                }
            }
        }
        busy = true
        defer { busy = false }
        let response = try await post(action == .replace ? "replace-v1/request" : "request",
                                      action == .replace ? ["email": address] : ["action": action.rawValue, "email": address])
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
              !draft.submitted, ProtectionEmailCode.valid(code)
              else { throw ProtectionFailure.operation }
        _ = try owner(action, checking: draft)
        busy = true
        defer { busy = false }
        draft.submitted = true
        try save(draft)
        var body = ["action": action.rawValue, "challenge_id": id, "code": code]
        if action != .revoke { body["credential"] = draft.credential }
        if action == .replace {
            body.removeValue(forKey: "action")
            body["consent"] = "retire_profile_keep_email_and_billing_v1"
        }
        let response: [String: Any]
        do {
            response = try await post(action == .replace ? "replace-v1/confirm" : "confirm", body)
        } catch CallFailure.http(let status) where [400, 401, 403, 429].contains(status) {
            // Explicit refusal leaves the challenge available for correction.
            // A dropped reply or 5xx must retain its receipt for reconciliation.
            guard ticket == draft else { throw ProtectionFailure.blocked }
            draft.submitted = false
            try save(draft)
            throw ProtectionFailure.operation
        }
        guard ticket == draft, let state = response["state"] as? String else { throw ProtectionFailure.operation }
        if action == .replace { _ = try replacementState(response) }
        try accept(draft, action: action, state: state)
    }

    private func accept(_ draft: ProtectionTicket, action: ProtectionServerAction, state: String) throws {
        guard ticket == draft, draft.submitted, draft.action == action else { throw ProtectionFailure.blocked }
        if let live = account(), !same(live, draft) { throw ProtectionFailure.blocked }
        let phase: ProtectionTicket.Phase = action == .replace ? .replacingLocal : (action == .close ? .local : .armed)
        let ticket = ProtectionTicket(phase: phase, credential: draft.credential,
                                      userID: draft.userID, deviceID: draft.deviceID)
        switch (action, state) {
        case (.enroll, "armed"): try save(ticket)
        case (.revoke, "unarmed"): try save(nil)
        case (.close, "pending"), (.close, "complete"), (.replace, "pending"), (.replace, "complete"):
            try save(ticket)
        default: throw ProtectionFailure.operation
        }
    }

    func reconcile() async throws {
        guard !failed, !busy, var draft = ticket, let action = draft.action, draft.submitted else { return }
        busy = true
        defer { busy = false }
        let body = ["credential": draft.credential]
        let state: String?
        if let live = account(), !same(live, draft) { throw ProtectionFailure.blocked }
        if action == .replace {
            // Read-only receipt lookup. No old session, consent or OTP is replayed.
            let response = try await post("replace-v1/status", body)
            state = try replacementState(response)
        } else if action == .close {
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
        guard !busy, !failed, let value = ticket, value.needsPurge else { throw ProtectionFailure.blocked }
        busy = true
        defer { busy = false }
        if let live = account(), !same(live, value) { throw ProtectionFailure.blocked }
        // The host purge must be idempotent. A previous pass can have cleared
        // its in-memory session while leaving files which still need removal.
        try await operation()
        guard ticket == value, account() == nil else { throw ProtectionFailure.operation }
        try save(ProtectionTicket(phase: value.replacing ? .replacingPending : .pending, credential: value.credential))
    }

    func execute() async throws {
        guard !busy, !failed, let value = ticket, value.awaitingServer, account() == nil else { throw ProtectionFailure.blocked }
        busy = true
        defer { busy = false }
        let response = try await post(value.replacing ? "replace-v1/status" : "execute", ["credential": value.credential])
        if value.replacing { _ = try replacementState(response) }
        guard value == ticket else { throw ProtectionFailure.blocked }
        switch response["state"] as? String {
        case "complete": try save(nil)
        case "pending": return
        default: throw ProtectionFailure.operation
        }
    }
}
