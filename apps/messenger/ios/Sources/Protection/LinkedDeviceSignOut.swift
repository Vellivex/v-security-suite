// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// A device name is untrusted. Requests use only the exact device ID from
/// the authenticated list. No IP addresses or device metadata are persisted.
struct LinkedDeviceItem: Identifiable, Equatable {
    let id: String
    let current: Bool
    let name: String
    let seen: Date?

    static func read(_ data: Data, current: String) throws -> [Self] {
        let response = try vxObject(data, limit: 131_072)
        guard VxMatrixRules.device(current), response["errcode"] == nil, response["next_batch"] == nil,
              let values = response["devices"] as? [VXJSON], !values.isEmpty else { throw VxFailure.invalid }
        var seenIDs = Set<String>()
        var result = [Self]()
        for row in values {
            guard let id = row["device_id"] as? String, VxMatrixRules.device(id),
                  seenIDs.insert(id).inserted else { throw VxFailure.invalid }
            var clean = ""
            if let label = row["display_name"] as? String {
                for scalar in label.unicodeScalars {
                    switch scalar.properties.generalCategory {
                    case .control, .format, .lineSeparator, .paragraphSeparator: continue
                    default: clean.unicodeScalars.append(scalar)
                    }
                    if clean.unicodeScalars.count == 60 { break }
                }
            }
            let seen: Date?
            if let stamp = try? vxInt(row["last_seen_ts"]), (1...253_402_300_799_999).contains(stamp) {
                seen = Date(timeIntervalSince1970: Double(stamp) / 1_000)
            } else { seen = nil }
            result.append(Self(id: id, current: id == current, name: clean.trimmingCharacters(in: .whitespaces), seen: seen))
        }
        guard seenIDs.contains(current) else { throw VxFailure.invalid }
        return result.sorted {
            if $0.current != $1.current { return $0.current }
            return $0.id < $1.id
        }
    }
}

struct LinkedDeviceOwner: Equatable {
    let session: UUID
    let user: String
    let device: String
    let maximum: Bool

    init?(session: UUID?, user: String?, device: String, maximum: Bool) {
        guard let session, let user, !user.isEmpty, VxMatrixRules.device(device) else { return nil }
        self.session = session
        self.user = user
        self.device = device
        self.maximum = maximum
    }
}

/// The challenge can survive switching to Mail. Its owner, target and expiry
/// live only in memory. The email address and code are never stored here.
@MainActor
final class LinkedDeviceSignOut {
    typealias Current = @MainActor () -> LinkedDeviceOwner?
    enum Failure: Error, Equatable { case stale, target, input, unavailable, uncertain }

    private struct Challenge {
        let owner: LinkedDeviceOwner
        let target: String
        let id: String
        let issued: TimeInterval
    }

    private static let devices = "/_matrix/client/v3/devices"
    private static let endpoint = "/_synapse/client/vellivex/devices/"
    private let time: () -> TimeInterval
    private var pending: Challenge?
    private var expiry: Task<Void, Never>?
    private var operation: UUID?

    init(time: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }) {
        self.time = time
    }

    private func clearChallenge() {
        expiry?.cancel()
        expiry = nil
        pending = nil
    }

    func cancelRequest() { operation = nil }

    func discard() {
        cancelRequest()
        clearChallenge()
    }

    private func valid(_ issued: TimeInterval) -> Bool {
        let now = time()
        return issued.isFinite && issued >= 0 && now >= issued && now - issued < 600
    }

    func pendingTarget(for owner: LinkedDeviceOwner) -> String? {
        guard let pending else { return nil }
        guard pending.owner == owner, valid(pending.issued) else { clearChallenge(); return nil }
        return pending.target
    }

    static func email(_ value: String) -> String? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.utf8.count <= 254, trimmed.utf8.allSatisfy({ (33...126).contains($0) }) else { return nil }
        let address = trimmed.lowercased()
        guard let local = address.split(separator: "@").first, !local.hasPrefix("."), !local.hasSuffix("."),
              !local.contains(".."), address.range(
                  of: #"^[a-z0-9.!#$%&'*+/=?^_{}|~-]{1,64}@(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$"#,
                  options: .regularExpression) != nil else { return nil }
        return address
    }

    static func validCode(_ value: String) -> Bool {
        value.utf8.count == 8 && value.utf8.allSatisfy { (48...57).contains($0) }
    }

    private func start(_ owner: LinkedDeviceOwner, _ current: Current) throws -> UUID {
        guard operation == nil, !Task.isCancelled, current() == owner else { throw Failure.stale }
        let id = UUID()
        operation = id
        return id
    }

    private func end(_ id: UUID) {
        if operation == id { operation = nil }
    }

    private func check(_ id: UUID, owner: LinkedDeviceOwner, current: Current) throws {
        guard operation == id, !Task.isCancelled, current() == owner else { throw Failure.stale }
    }

    private func list(_ id: UUID, owner: LinkedDeviceOwner, current: Current,
                      request: ProtectionRequest) async throws -> [LinkedDeviceItem] {
        try check(id, owner: owner, current: current)
        let data = try await request("GET", Self.devices, nil, true)
        try check(id, owner: owner, current: current)
        return try LinkedDeviceItem.read(data, current: owner.device)
    }

    func inventory(owner: LinkedDeviceOwner, current: Current,
                   request: ProtectionRequest) async throws -> [LinkedDeviceItem] {
        let id = try start(owner, current)
        defer { end(id) }
        let rows = try await list(id, owner: owner, current: current, request: request)
        if let target = pendingTarget(for: owner), !rows.contains(where: { $0.id == target }) {
            clearChallenge()
        }
        return rows
    }

    /// Re-fetch before each sensitive step. Never accept a target from another
    /// session, a deleted target, a duplicate or this iPhone's own device ID.
    private func verify(_ target: String, id: UUID, owner: LinkedDeviceOwner,
                        current: Current, request: ProtectionRequest) async throws {
        guard VxMatrixRules.device(target), target != owner.device else { throw Failure.target }
        let rows = try await list(id, owner: owner, current: current, request: request)
        guard rows.contains(where: { $0.id == target && !$0.current }) else { throw Failure.target }
    }

    func sendCode(target: String, email: String, owner: LinkedDeviceOwner, current: Current,
                  request: ProtectionRequest) async throws {
        guard let address = Self.email(email) else { throw Failure.input }
        let id = try start(owner, current)
        defer { end(id) }
        clearChallenge()
        try await verify(target, id: id, owner: owner, current: current, request: request)
        try check(id, owner: owner, current: current)
        let issued = time()
        let response: Data
        do {
            response = try await request("POST", Self.endpoint + "request",
                                         vxData(["device_id": target, "email": address]), true)
        } catch CallFailure.http(404) { throw Failure.unavailable }
        try check(id, owner: owner, current: current)
        let body = try vxObject(response, limit: 1_024)
        guard valid(issued), body.count == 1, let value = body["challenge_id"] as? String,
              value.utf8.count == 43, value.utf8.allSatisfy({
                  (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 45 || $0 == 95
              }) else { throw Failure.stale }
        pending = Challenge(owner: owner, target: target, id: value, issued: issued)
        expiry = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(600)) } catch { return }
            if !Task.isCancelled && self?.pending?.id == value { self?.clearChallenge() }
        }
    }

    func confirm(target: String, code: String, confirmed: Bool, owner: LinkedDeviceOwner,
                 current: Current, request: ProtectionRequest) async throws -> [LinkedDeviceItem] {
        guard confirmed, Self.validCode(code) else { throw Failure.input }
        let id = try start(owner, current)
        defer { end(id) }
        guard let pending, pendingTarget(for: owner) == target else { throw Failure.stale }
        try await verify(target, id: id, owner: owner, current: current, request: request)
        try check(id, owner: owner, current: current)
        guard pendingTarget(for: owner) == target, self.pending?.id == pending.id else { throw Failure.stale }
        // Consume before submitting. A lost reply cannot replay a sign-out.
        clearChallenge()
        let payload = try vxData(["device_id": target, "challenge_id": pending.id, "code": code])
        do {
            let data = try await request("POST", Self.endpoint + "confirm", payload, true)
            try check(id, owner: owner, current: current)
            let response = try vxObject(data, limit: 1_024)
            guard response.count == 1, response["removed"] as? String == target else { throw Failure.uncertain }
            let remaining = try await list(id, owner: owner, current: current, request: request)
            guard !remaining.contains(where: { $0.id == target }) else { throw Failure.uncertain }
            return remaining
        } catch CallFailure.http(403) { throw Failure.input }
        catch CallFailure.http(429) { throw CallFailure.http(429) }
        catch { throw Failure.uncertain }
    }
}
