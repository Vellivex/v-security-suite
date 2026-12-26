// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class CallRouteTests: XCTestCase {
    private let udp = "turn:turn.vellivex.com:3478?transport=udp"
    private let tcp = "turn:turn.vellivex.com:3478?transport=tcp"

    private func grant(_ urls: [String]) throws -> Data {
        let reply: [String:Any] = ["uris":urls, "username":"\(CallInvitation.now / 1000 + 300):sample",
                                   "password":"synthetic-password", "ttl":300]
        return try JSONSerialization.data(withJSONObject:reply)
    }

    func testOnlyMostRecentCheckCanEnableARelayCall() {
        let first = UUID(), second = UUID()
        var review = CallRelayReadiness.checking(first)
        XCTAssertFalse(review.permits(.relay))
        XCTAssertTrue(review.permits(.direct))
        XCTAssertTrue(review.permits(.discover))
        XCTAssertFalse(review.permits(nil))
        review = .checking(second)
        review.complete(first,ok:true)
        XCTAssertFalse(review.permits(.relay))
        review.complete(second,ok:false)
        XCTAssertEqual(review,.unavailable)
        review.complete(second,ok:true)
        XCTAssertFalse(review.permits(.relay))
        let retry = UUID()
        review = .checking(retry)
        review.complete(retry,ok:true)
        XCTAssertTrue(review.permits(.relay))
        review = .idle
        review.complete(retry,ok:true)
        XCTAssertFalse(review.permits(.relay))
    }

    @MainActor func testSettingsCheckCannotIssueAnInvitationOrReplaceTheCallGrant() async throws {
        let good = try grant([udp,tcp]), bad = try grant(["turn:invalid.example:3478"])
        var count = 0
        let connection = CallConnection(request:{ method, path, body in
            XCTAssertEqual(method,"GET")
            XCTAssertEqual(path,"/_matrix/client/v3/voip/turnServer")
            XCTAssertNil(body)
            count += 1
            return count == 1 ? good : bad
        },verified:{ _,_ in true },send:{ _,_ in XCTFail("Unexpected invite") },hardened:{ true },requiresRelay:{ true })
        let invite = try CallInvitation.make(roomID:"!room:example.test",caller:"@a:example.test",
            callee:"@b:example.test",video:false)
        let channel = try CallRelay(invite,userID:invite.caller,connection:connection)
        defer { channel.close(notify:false) }
        _ = try await CallTurn.check(connection)
        do { try await channel.create(); XCTFail("Advisory result authorized an invitation") }
        catch CallFailure.relay {}
        do { _ = try await channel.turn(.relay); XCTFail("Unapproved relay accepted") }
        catch CallFailure.relay {}
        do { try await channel.create(); XCTFail("Issued after failed call grant") }
        catch CallFailure.relay {}
        XCTAssertEqual(count,2)
    }

    func testProbeSplitsOnlyAnAdvertisedPairAtOneEndpoint() throws {
        let turn = try CallTurn(grant([tcp,udp]))
        XCTAssertTrue(turn.paired)
        XCTAssertEqual(turn.probeRoutes.map { $0["urls"] as? [String] },[[udp],[tcp]])
        XCTAssertEqual(turn.credentials["urls"] as? [String],[tcp,udp])
        XCTAssertTrue(turn.probeRoutes.allSatisfy { $0["credential"] as? String == "synthetic-password" })
        let tls = "turns:turn.vellivex.com:3478?transport=tcp"
        for group in [[tcp], [udp], [udp,tls], [udp,"turn:turn.vellivex.com:443?transport=tcp"],
                      [udp,"turn:messenger.vellivex.com:3478?transport=tcp"], [udp,tcp,tls]] {
            let single = try CallTurn(grant(group))
            XCTAssertFalse(single.paired)
            XCTAssertEqual(single.probeRoutes.count,1)
            XCTAssertEqual(single.probeRoutes.first?["urls"] as? [String],group)
        }
    }

    func testRelayTransportHintExpiresAndNeverCrossesNetworkChanges() {
        let now = ContinuousClock.now
        var memory = CallRelayMemory()
        memory.heard(tcp:true,started:nil,now:now)
        XCTAssertFalse(memory.preferTCP(now:now))
        memory.changed(available:true)
        let first = memory.path
        memory.heard(tcp:true,started:first,now:now)
        XCTAssertFalse(memory.preferTCP(now:now.advanced(by:.milliseconds(-1))))
        XCTAssertTrue(memory.preferTCP(now:now.advanced(by:.milliseconds(599_999))))
        XCTAssertFalse(memory.preferTCP(now:now.advanced(by:.seconds(600))))
        memory.heard(tcp:false,started:first,now:now)
        XCTAssertFalse(memory.preferTCP(now:now))
        memory.heard(tcp:true,started:first,now:now)
        memory.changed(available:true)
        XCTAssertFalse(memory.preferTCP(now:now))
        memory.heard(tcp:true,started:first,now:now)
        XCTAssertFalse(memory.preferTCP(now:now))
        memory.heard(tcp:true,started:memory.path,now:now)
        XCTAssertTrue(memory.preferTCP(now:now))
        memory.changed(available:false)
        XCTAssertFalse(memory.preferTCP(now:now))
    }

    func testRouteHintsAreFixedAndCannotMislabelDirectCalls() {
        for value in ["", "connected", "tcp", "ip", "2001:db8::1", "sent\n", "unknown", "RELAY"] {
            XCTAssertNil(CallRouteHint(value,route:.relay))
            XCTAssertNil(CallRouteHint(value,route:.direct))
        }
        for hint in CallRouteHint.allCases {
            XCTAssertNil(CallRouteHint(hint.rawValue,route:nil))
            XCTAssertFalse(hint.progress.isEmpty)
            XCTAssertFalse(hint.recovery(.relay).isEmpty)
            XCTAssertEqual(CallRouteHint(hint.rawValue,route:.relay),hint == .local ? .pairing : hint)
            for route in [CallRoute.direct,.discover] {
                let parsed = CallRouteHint(hint.rawValue,route:route)
                if [.relay,.mixed,.secure,.busy].contains(hint) { XCTAssertNil(parsed) }
                else {
                    XCTAssertEqual(parsed,hint)
                    XCTAssertFalse(hint.recovery(route).contains("stayed off"))
                }
            }
        }
    }

    func testProbeProgressAndBackupRouteAreStrictlyBounded() {
        let statuses: [String:CallProbeStep] = ["starting":.settings, "ready":.settings, "allocating":.opening,
            "connecting":.connecting,"receiving":.receiving,"passed":.passed,"no-relay":.noRelay,
            "no-route":.noRoute,"no-audio":.noAudio,"cancelled":.stopped,"unavailable":.unavailable]
        for (raw,step) in statuses {
            XCTAssertEqual(CallProbeStep(status:raw),step)
            XCTAssertEqual(step.busy,["starting","ready","allocating","connecting","receiving"].contains(raw))
            XCTAssertEqual(step.retryPair,["no-audio","no-relay","no-route"].contains(raw))
        }
        for raw in ["Passed", "passed\n", "true", "connected", "duplicate", "address.example"] {
            let step = CallProbeStep(status:raw)
            XCTAssertEqual(step,.unavailable)
            XCTAssertFalse(step.retryPair)
            XCTAssertFalse(step.busy)
        }
    }

    @MainActor func testServiceRetryStartsAndClearsWithoutMediaOrSignallingChanges() async throws {
        var attempt = 0, retries = [Bool]()
        let connection = CallConnection(request:{ _,path,_ in
            XCTAssertTrue(path.hasSuffix("/poll"))
            attempt += 1
            if attempt == 1 { throw CallFailure.http(503) }
            return Data(#"{"events":[],"ended":false}"#.utf8)
        },verified:{ _,_ in true },send:{ _,_ in XCTFail("Unexpected invite") },hardened:{ false })
        let invite = try CallInvitation.make(roomID:"!room:example.test",caller:"@a:example.test",
            callee:"@b:example.test",video:false)
        let channel = try CallRelay(invite,userID:invite.callee,connection:connection)
        defer { channel.close(notify:false) }
        channel.retrying = { retries.append($0) }
        let batch = try await channel.read()
        XCTAssertTrue(batch.signals.isEmpty)
        XCTAssertFalse(batch.ended)
        XCTAssertEqual(attempt,2)
        XCTAssertEqual(retries,[true,false])
    }
}
