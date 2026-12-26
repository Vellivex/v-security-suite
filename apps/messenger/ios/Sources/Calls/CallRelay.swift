// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

// Closures are bound by the app to one signed-in account and its HTTPS service.
// Only the encrypted room transport sees the invitation, including its keys.
struct CallConnection {
    let request: @MainActor (String, String, Data?) async throws -> Data
    let verified: @MainActor (String, String) async -> Bool
    let send: @MainActor (String, Data) async throws -> Void
    let hardened: @MainActor () -> Bool
    var localCheck: (@MainActor (String, String) -> Bool)? = nil
    var notifyEnd: (@MainActor (CallEndNotice) async -> Void)? = nil
    var requiresRelay: @MainActor () -> Bool = { false }
}

/// The one request permitted for teardown after the foreground session ends.
/// This file alone can construct it, from the validated invitation ID.
struct CallEndNotice {
    let body: Data
    fileprivate init(_ invite: CallInvitation) throws {
        body = try JSONSerialization.data(withJSONObject: ["id": invite.id])
    }
}

enum CallRoute: String, CaseIterable {
    case direct = "Direct"
    case discover = "Direct + discovery"
    case relay = "Relay only"
}

struct CallTurn: CustomStringConvertible, CustomDebugStringConvertible {
    private let urls: [String]
    private let name, secret: String
    var description: String { "CallTurn(redacted)" }
    var debugDescription: String { description }
    var credentials: [String: Any] { ["urls": urls, "username": name, "credential": secret] }

    static let settings = "/_matrix/client/v3/voip/turnServer"

    @MainActor static func check(_ connection: CallConnection) async throws -> Self {
        try Task.checkCancellation()
        let data = try await connection.request("GET", settings, nil)
        try Task.checkCancellation()
        return try Self(data)
    }

    // Split exactly the pair that the shared call client can try sequentially.
    // Keep TLS, unpaired or multi-server grants intact.
    private var pair: (udp: String, tcp: String)? {
        guard urls.count == 2, let udp = urls.first(where: {
            $0.hasPrefix("turn:") && $0.hasSuffix("?transport=udp")
        }) else { return nil }
        let tcp = String(udp.dropLast(3)) + "tcp"
        return urls.contains(tcp) ? (udp,tcp) : nil
    }
    var paired: Bool { pair != nil }
    var probeRoutes: [[String: Any]] {
        guard let pair else { return [credentials] }
        return [pair.udp,pair.tcp].map { ["urls": [$0], "username": name, "credential": secret] }
    }

    private struct Response: Decodable {
        let username, password: String
        let ttl: Int64
        let uris: [String]
    }

    init(_ data: Data, now: Int64 = CallInvitation.now / 1000) throws {
        guard data.count < 16_384, now > 0, now <= Int64.max - 4096 else { throw CallFailure.relay }
        let reply = try JSONDecoder().decode(Response.self, from: data)
        guard (60...3600).contains(reply.ttl), (1...8).contains(reply.uris.count),
              (3...256).contains(reply.username.utf8.count), (16...256).contains(reply.password.utf8.count),
              (reply.username + reply.password).utf8.allSatisfy({ (33...126).contains($0) }),
              let colon = reply.username.firstIndex(of: ":"), let expiry = Int64(reply.username[..<colon]),
              expiry >= now + 15, expiry <= now + reply.ttl + 90 else { throw CallFailure.relay }
        let pattern = try NSRegularExpression(
            pattern: #"^turns?:([a-z0-9.-]{1,253})(?::([0-9]{1,5}))?(?:\?transport=(?:udp|tcp))?\z"#)
        var approved = [String]()
        for uri in reply.uris {
            guard let parts = pattern.firstMatch(in: uri, range: NSRange(uri.startIndex..., in: uri)),
                  let range = Range(parts.range(at: 1), in: uri) else { throw CallFailure.relay }
            let host = String(uri[range])
            if let port = Range(parts.range(at: 2), in: uri),
               !(1...65535).contains(Int(uri[port]) ?? 0) { throw CallFailure.relay }
            if !["messenger.vellivex.com", "turn.vellivex.com"].contains(host) {
                // Match the Android allowlist and the approved, time-limited Stockholm grant.
                guard (1_797_897_600..<1_809_129_600).contains(now),
                      uri.range(of: #"^turn:ec2-[0-9-]{7,15}\.eu-north-1\.compute\.amazonaws\.com:3478\?transport=(udp|tcp)\z"#,
                                options: .regularExpression) != nil,
                      SHA256.hash(data: Data(host.utf8)).map({ String(format: "%02x", $0) }).joined() ==
                        "df0c6f26b374260a62b70623e35e23ba636fa5b17928d90c28db211e812c11c3"
                else { throw CallFailure.relay }
            }
            if !approved.contains(uri) { approved.append(uri) }
        }
        urls = approved
        name = reply.username
        secret = reply.password
    }
}

@MainActor final class CallRelay {
    struct Read {
        let ended: Bool
        let signals: [String]
    }
    private struct Batch: Decodable {
        struct Event: Decodable { let seq: Int; let data: String }
        let events: [Event]
        let ended: Bool
    }
    private let connection: CallConnection
    private let cipher: CallSignalCipher
    private let maximum: Bool
    private let relayOnly: Bool
    private var relayGranted = false
    let invite: CallInvitation
    let outgoing: Bool
    private var opened: Bool
    private var cursor = 0
    private var closed = false
    private var legacy = false
    private var priorPacket: String?
    private var sending = false
    private var polling = false
    var retrying: ((Bool) -> Void)?
    private var checkedAt: ContinuousClock.Instant?
    private var peer: String { outgoing ? invite.callee : invite.caller }

    init(_ invite: CallInvitation, userID: String, connection: CallConnection,
         alwaysRelay: Bool = false) throws {
        self.invite = invite
        self.connection = connection
        let protected = connection.requiresRelay()
        maximum = protected
        relayOnly = protected || alwaysRelay
        outgoing = userID == invite.caller
        opened = !outgoing
        cipher = try CallSignalCipher(invite, userID: userID)
    }

    private func current() throws {
        try Task.checkCancellation()
        guard !closed else { throw CallFailure.stale }
        // A policy change requires a new review, even if the change
        // would permit a more permissive route.
        guard maximum == connection.requiresRelay() else { throw CallFailure.denied }
        if connection.localCheck?(invite.roomID, peer) == false { throw CallFailure.identity }
    }

    func validate(always: Bool = true) async throws {
        try current()
        let now = ContinuousClock.now
        if !always, connection.localCheck != nil, let checkedAt, now < checkedAt.advanced(by:.seconds(12)) { return }
        guard await connection.verified(invite.roomID, peer) else { throw CallFailure.identity }
        try current()
        checkedAt = now
    }

    private static func temporary(_ error: Error) -> Bool {
        switch error {
        case CallFailure.http(502...504): return true
        case let transport as URLError:
            return [.timedOut, .networkConnectionLost, .cannotConnectToHost, .cannotFindHost,
                    .dnsLookupFailed, .notConnectedToInternet].contains(transport.code)
        default: return false
        }
    }

    private func post(_ route: String, _ extras: [String: Any] = [:]) async throws -> Data {
        try current()
        var object = extras
        object["id"] = invite.id
        let body = try JSONSerialization.data(withJSONObject: object)
        let data = try await connection.request("POST", "/_synapse/client/vellivex/call/" + route, body)
        try current()
        guard data.count <= 256_000, try JSONSerialization.jsonObject(with: data) is [String: Any]
        else { throw CallFailure.signal }
        return data
    }

    func create() async throws {
        guard outgoing, !opened, invite.expires > CallInvitation.now else { throw CallFailure.stale }
        guard !relayOnly || relayGranted else { throw CallFailure.relay }
        try await validate()
        opened = true
        _ = try await post("create", ["room": invite.roomID, "peer": invite.callee])
        try await validate()
        guard invite.expires > CallInvitation.now else { throw CallFailure.stale }
        try await connection.send(invite.roomID, invite.content())
        try current()
    }

    func turn(_ route: CallRoute) async throws -> CallTurn? {
        try current()
        relayGranted = false
        guard route == .relay else {
            if relayOnly { throw CallFailure.relay }
            return nil
        }
        try await validate()
        let path = CallTurn.settings
        let data: Data
        do {
            data = try await connection.request("GET", path, nil)
        } catch {
            guard Self.temporary(error) else { throw error }
            try await Task.sleep(for: .milliseconds(300))
            try await validate()
            data = try await connection.request("GET", path, nil)
        }
        try current()
        guard let turn = try? CallTurn(data) else { throw CallFailure.relay }
        relayGranted = true
        return turn
    }

    func write(_ signal: String) async throws {
        guard opened, !sending else { throw CallFailure.sequence }
        // Polling can establish whether an invitation is still live before
        // answering. No offer, answer or acceptance may precede a relay grant.
        guard !relayOnly || relayGranted else { throw CallFailure.relay }
        sending = true
        defer { sending = false }
        try await validate()
        let packet = try cipher.seal(signal)
        do {
            _ = try await post("send", ["data": packet])
        } catch {
            guard Self.temporary(error) else { throw error }
            try await Task.sleep(for: .milliseconds(450))
            try await validate()
            _ = try await post("send", ["data": packet])
        }
    }

    func read() async throws -> Read {
        guard opened, !polling else { throw CallFailure.sequence }
        polling = true
        defer { polling = false }
        try await validate(always: false)
        let replay = legacy && cursor > 0
        let request = ["after": replay ? cursor - 1 : cursor]
        let data: Data
        do {
            data = try await readCursor(request)
        } catch CallFailure.http(500) where !replay {
            // Older broker versions fail on an empty long poll. An HTTP error never accepts.
            guard cursor > 0 || invite.expires > CallInvitation.now else { throw CallFailure.stale }
            legacy = true
            try await Task.sleep(for: .milliseconds(700))
            return Read(ended: false, signals: [])
        }
        let batch = try JSONDecoder().decode(Batch.self, from: data)
        if batch.ended { return Read(ended: true, signals: []) }
        guard batch.events.count <= 2 else { throw CallFailure.sequence }
        if replay {
            guard let first = batch.events.first, first.seq == cursor, first.data == priorPacket
            else { throw CallFailure.sequence }
        }
        var signals = [String]()
        for event in batch.events.dropFirst(replay ? 1 : 0) {
            signals.append(try cipher.open(event.data, sequence: event.seq))
            priorPacket = event.data
            cursor = event.seq
        }
        return Read(ended: false, signals: signals)
    }

    private func readCursor(_ request: [String: Int]) async throws -> Data {
        var transientFailures = 0
        var occupied = false
        defer { if occupied || transientFailures > 0 { retrying?(false) } }
        while true {
            do { return try await post("poll", request) }
            catch CallFailure.http(429) where !occupied {
                // A final unanswered read may briefly hold the active poll slot.
                occupied = true
                retrying?(true)
                try await Task.sleep(for: .milliseconds(2200))
            } catch {
                guard Self.temporary(error), transientFailures < 2 else { throw error }
                transientFailures += 1
                retrying?(true)
                try await Task.sleep(for: .milliseconds(transientFailures == 1 ? 400 : 1000))
            }
            try await validate(always:false)
        }
    }

    func close(notify: Bool) {
        guard !closed else { return }
        closed = true
        retrying = nil
        cipher.close()
        priorPacket = nil
        guard notify, opened, let notice = try? CallEndNotice(invite) else { return }
        Task { [connection] in
            if let finish = connection.notifyEnd {
                await finish(notice)
            } else {
                _ = try? await connection.request("POST", "/_synapse/client/vellivex/call/end", notice.body)
            }
        }
    }
}
