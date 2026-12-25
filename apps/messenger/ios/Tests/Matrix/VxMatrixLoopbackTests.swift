// SPDX-License-Identifier: AGPL-3.0-only
#if DEBUG && targetEnvironment(simulator)
import XCTest
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
@testable import Vellivex

/// Two disposable clients, each with its own encrypted SQLite store and
/// cross-signing identity. Requires Scripts/matrix_fixture.py on the same Mac.
final class VxMatrixLoopbackTests: XCTestCase {
    private static let home = "http://127.0.0.1:39743"
    private final class NoRedirect: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                        completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private struct Account {
        let user, device, token: String
    }

    private func request(_ path: String, token: String? = nil, payload: VXJSON? = nil) async throws -> Data {
        let url = try XCTUnwrap(URL(string: Self.home + "/_matrix/client/v3/" + path))
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.connectionProxyDictionary = [:]
        config.timeoutIntervalForResource = 12
        let session = URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        var request = URLRequest(url: url)
        if let token { request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization") }
        if let payload {
            request.httpMethod = "POST"
            request.httpBody = try vxData(payload)
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let (body, response) = try await session.data(for: request)
        guard response.url == url, (response as? HTTPURLResponse)?.statusCode == 200 else { throw VxFailure.offline }
        return body
    }

    private func register(_ prefix: String) async throws -> Account {
        let name = prefix + UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        let response = try vxObject(await request("register", payload: [
            "username": name, "password": UUID().uuidString, "auth": ["type": "m.login.dummy"]]))
        let user = try vxText(response, "user_id")
        guard user == "@" + name + ":ios-fixture.invalid" else { throw VxFailure.invalid }
        return try Account(user: user, device: vxText(response, "device_id"), token: vxText(response, "access_token"))
    }

    @MainActor private func eventually(_ check: () async throws -> Bool) async throws {
        let deadline = ContinuousClock.now.advanced(by: .seconds(45))
        while ContinuousClock.now < deadline {
            if try await check() { return }
            try await Task.sleep(nanoseconds: 250_000_000)
        }
        throw VxFailure.waiting
    }

    @MainActor private func connect(_ client: VxMatrixTransport, _ account: Account, _ base: URL) async throws {
        try await client.connect(homeserver: Self.home, userID: account.user, deviceID: account.device,
            accessToken: account.token, directory: base.appendingPathComponent(UUID().uuidString),
            storeKey: Data((0..<32).map { _ in UInt8.random(in: 0...255) }), recoveryConfirmed: false)
        try await eventually {
            try await client.refresh()
            return client.synced && client.recovery == .newKey
        }
        let key = try await client.prepareRecoveryKey()
        try await client.confirmRecoveryKey(lastFour: String(key.filter { !$0.isWhitespace }.suffix(4)))
        XCTAssertEqual(client.recovery, .ready)
    }

    private func identity(_ pair: VxMatrixPair, _ account: Account) async throws -> VxPair {
        let keys = try await request("keys/query", token: account.token,
            payload: ["device_keys": [pair.owner: [String](), pair.peer: [String]()], "timeout": 10000])
        return try VxDirectory.bind(owner: pair.owner, device: account.device, ownerKey: pair.ownerKey,
                                    peer: pair.peer, peerKey: pair.peerKey, room: pair.roomID, reply: keys)
    }

    @MainActor private final class Inbox {
        var events = [String: VxMatrixEvent]()
    }

    @MainActor private func exchange(_ packet: VxPacket, _ client: VxMatrixTransport,
                                     _ source: VxMatrixPair, _ receiver: Account, _ inbox: Inbox) async throws -> VxPacket {
        let eventID = try await client.send(pair: source, content: packet.wire())
        try await eventually { inbox.events[eventID] != nil }
        let event = try XCTUnwrap(inbox.events.removeValue(forKey: eventID))
        guard event.sender == source.owner, event.pair.peer == source.owner, event.pair.owner == receiver.user,
              event.pair.roomID == source.roomID, let room = source.roomID.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
              let id = eventID.addingPercentEncoding(withAllowedCharacters: .alphanumerics) else { throw VxFailure.changed }
        let raw = try vxObject(await request("rooms/" + room + "/event/" + id, token: receiver.token))
        guard raw["type"] as? String == "m.room.encrypted", let content = raw["content"] as? VXJSON,
              content["ciphertext"] is String, content["body"] == nil, content[VxPacket.field] == nil else {
            throw VxFailure.invalid
        }
        let result = try VxPacket.parse(event.content)
        guard result == packet else { throw VxFailure.invalid }
        return result
    }

    @MainActor func testDirectEncryptedExchange() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let a = VxMatrixTransport.loopbackForTests(), b = VxMatrixTransport.loopbackForTests()
        var stage = "registration"
        do {
            let alice = try await register("a"), bob = try await register("b")
            stage = "fresh verified identities and encrypted backups"
            try await connect(a, alice, directory)
            try await connect(b, bob, directory)
            stage = "direct invitation"
            let room = try await a.createDirect(peer: bob.user)
            try await eventually {
                try await b.refresh()
                return b.rooms.contains { $0.id == room && $0.invited && $0.peer == alice.user }
            }
            stage = "join and verify roster"
            try await b.join(roomID: room)
            try await eventually {
                try await a.refresh()
                try await b.refresh()
                return [a, b].allSatisfy { $0.rooms.contains { $0.id == room && !$0.invited && $0.trusted } }
            }
            stage = "check signed device keys"
            let left = try await a.open(roomID: room), right = try await b.open(roomID: room)
            guard left.ownerKey == right.peerKey, right.ownerKey == left.peerKey else { throw VxFailure.changed }
            var first = try VxRatchet(pair: await identity(left, alice))
            var second = try VxRatchet(pair: await identity(right, bob))
            guard first.pair.tag == second.pair.tag, first.pair.initiator else { throw VxFailure.changed }
            let inboxA = Inbox(), inboxB = Inbox()
            a.onMessage = { inboxA.events[$0.id] = $0 }
            b.onMessage = { inboxB.events[$0.id] = $0 }
            for (index, kind) in ["offer", "offer", "start", "ack", "data", "data"].enumerated() {
                stage = "encrypted " + kind + " " + String(index)
                let forward = index.isMultiple(of: 2)
                var source = forward ? first : second
                var target = forward ? second : first
                let body = try vxData(["body": "fixture-" + String(index)])
                let packet = try kind == "data" ? source.seal(body) : XCTUnwrap(source.next())
                guard packet.kind == kind else { throw VxFailure.invalid }
                let received = try await exchange(packet, forward ? a : b, forward ? left : right,
                                                  forward ? bob : alice, forward ? inboxB : inboxA)
                let clear = try target.receive(received, from: source.pair.owner)
                guard clear == (kind == "data" ? body : nil) else { throw VxFailure.invalid }
                source.delivered(packet)
                first = forward ? source : target
                second = forward ? target : source
            }
            XCTAssertTrue(first.ready && second.ready)
        } catch {
            // Never log credentials, identity keys, recovery material or event contents.
            XCTFail("Disposable encrypted exchange stopped during " + stage)
        }
        await a.disconnect()
        await b.disconnect()
        if FileManager.default.fileExists(atPath: directory.path) { try FileManager.default.removeItem(at: directory) }
    }
}
#endif
