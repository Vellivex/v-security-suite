// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class CallCompatibilityTests: XCTestCase {
    private let room = "!test:example.test", sender = "@android:example.test", user = "@iphone:example.test"
    private let now: Int64 = 2_000_000_000_000
    // Synthetic test vector exported by MessengerCallProtocol.kt via the JVM.
    private let android = Data(#"{"com.vellivex.call":{"expires_at":2000000090000,"v":2,"from":"@android:example.test","id":"AAECAwQFBgcICQoLDA0ODw","to":"@iphone:example.test","video":true,"secret":"EBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8","media":["MDEyMzQ1Njc4OTo7PD0-P0BBQkNERUZHSElKS0xNTk8","UFFSU1RVVldYWVpbXF1eX2BhYmNkZWZnaGlqa2xtbm8"],"room":"!test:example.test"},"body":"Video call invitation","msgtype":"m.text"}"#.utf8)
    private let first = "oecAC2AtpTZ0R_WdIoTDjoXYcBokHuX8WodLqHeR4erYXj0vpodspjY0K1RXJEtFZxFSraH2DI7hin7q"
    private let second = "4IR-tKiNoLUqS1EBYp903ALQ18wR30t0d7h--f7-KB2PnWGH2oaNfWqjAbCZPft3EkQxZJW9ti2y9XTq"

    private func read() throws -> CallInvitation {
        try CallInvitation.parse(content: android, roomID: room, sender: sender, userID: user, now: now)
    }

    func testAndroidSignalsRequireAuthenticatedOrderedDirection() throws {
        let invite = try read()
        let receive = try CallSignalCipher(invite, userID: user)
        let peer = try CallSignalCipher(invite, userID: sender)
        let offer = #"{"type":"offer","sdp":"v=0\r\n"}"#
        XCTAssertTrue(invite.video)
        XCTAssertEqual(try invite.mediaKeys(for: user), try Array(invite.mediaKeys(for: sender).reversed()))
        XCTAssertThrowsError(try invite.mediaKeys(for: "@unknown:example.test"))
        XCTAssertThrowsError(try peer.open(first, sequence: 1))
        XCTAssertThrowsError(try receive.open(second, sequence: 1))
        XCTAssertThrowsError(try receive.open(second, sequence: 2))
        XCTAssertEqual(try receive.open(first, sequence: 1), offer)
        XCTAssertThrowsError(try receive.open(first, sequence: 1))
        XCTAssertEqual(try receive.open(second, sequence: 2), offer)
        let reply = try receive.seal(#"{"type":"accept"}"#)
        XCTAssertEqual(try peer.open(reply, sequence: 1), #"{"type":"accept"}"#)
        receive.close()
        XCTAssertThrowsError(try receive.seal("hello"))
    }

    func testExpiredOrForwardedInviteIgnored() throws {
        for (r, from, to, time) in [(room, sender, user, now+90_000), (room, sender, user, now-11_000),
                                    ("!other:example.test", sender, user, now), (room, user, sender, now)] {
            XCTAssertThrowsError(try CallInvitation.parse(content: android, roomID: r, sender: from, userID: to, now: time))
        }
        var altered = try XCTUnwrap(try JSONSerialization.jsonObject(with: android) as? [String: Any])
        altered["m.relates_to"] = ["rel_type":"m.replace"]
        XCTAssertThrowsError(try CallInvitation.parse(content: JSONSerialization.data(withJSONObject: altered),
            roomID: room, sender: sender, userID: user, now: now))
        XCTAssertEqual(String(describing: try read()), "CallInvitation(redacted)")
    }

    func testTurnGrantRequiresShortLivedApprovedURIs() throws {
        let uri = "turn:turn.vellivex.com:3478?transport=udp"
        func turn(_ uris: [String], ttl: Int = 300, user: String = "2000000300:sample") throws -> CallTurn {
            let data = try JSONSerialization.data(withJSONObject: [
                "username":user, "password":"synthetic-password", "ttl":ttl, "uris":uris
            ] as [String: Any])
            return try CallTurn(data, now: now / 1000)
        }
        XCTAssertEqual(try turn([uri, uri]).credentials["urls"] as? [String], [uri])
        XCTAssertThrowsError(try turn([uri, "turn:unapproved.example:3478"]))
        XCTAssertThrowsError(try turn([uri], ttl: 7200))
        XCTAssertThrowsError(try turn([uri], user: "2000000000:sample"))
        XCTAssertThrowsError(try turn([uri], user: "static:secret"))
        XCTAssertThrowsError(try turn(["turns:turn.vellivex.com:65536"]))
        XCTAssertThrowsError(try turn([uri + "\n"]))
        XCTAssertThrowsError(try turn([]))
    }

    func testAnswerAndMediaSetupHaveIndependentBoundedClocks() throws {
        let origin = ContinuousClock.now
        let invite = try read()
        var call = CallContinuity(invitation: invite, wall: now, now: origin)
        let accepted = origin.advanced(by: .seconds(89))
        try call.accept(wall: now + 89_000, now: accepted)
        XCTAssertNil(call.timeout(wall: now + 91_000, now: accepted.advanced(by: .seconds(2))))
        XCTAssertEqual(call.timeout(now: accepted.advanced(by: .seconds(40))), .media)
        XCTAssertThrowsError(try call.accept(wall: now + 89_500, now: accepted))
        XCTAssertTrue(call.shouldSample(now: accepted))
        XCTAssertFalse(call.shouldSample(now: accepted.advanced(by: .seconds(3))))
        XCTAssertTrue(call.shouldSample(now: accepted.advanced(by: .seconds(4))))
        try call.media(connected: true, now: accepted.advanced(by: .seconds(35)))
        let interrupted = accepted.advanced(by: .seconds(88))
        try call.media(connected: false, now: interrupted)
        try call.media(connected: false, now: interrupted.advanced(by: .seconds(24)))
        XCTAssertEqual(call.timeout(now: interrupted.advanced(by: .seconds(25))), .media)
        try call.media(connected: true, now: interrupted.advanced(by: .seconds(24)))
        XCTAssertNil(call.timeout(now: origin.advanced(by: .seconds(3599))))
        XCTAssertEqual(call.timeout(now: origin.advanced(by: .seconds(3600))), .limit)
    }

    func testAnswerDeadlineSurvivesWallClockChanges() throws {
        let origin = ContinuousClock.now
        var call = CallContinuity(invitation: try read(), wall: now, now: origin)
        XCTAssertThrowsError(try call.accept(wall: now - 10_000, now: origin.advanced(by: .seconds(90))))
        XCTAssertThrowsError(try call.accept(wall: now + 90_000, now: origin))
        XCTAssertFalse(call.accepted)
        XCTAssertThrowsError(try call.media(connected: true, now: origin))
    }

    func testExplicitPermissionBeforePreviewOrCall() {
        let blocked = CallAccess(microphone: false, camera: false)
        let cameraOnly = CallAccess(microphone: false, camera: true)
        let voice = CallAccess(microphone: true, camera: false)
        XCTAssertFalse(blocked.permits(mic: true, video: false))
        XCTAssertFalse(blocked.permits(mic: false, video: true))
        XCTAssertTrue(cameraOnly.permits(mic: false, video: true))
        XCTAssertFalse(cameraOnly.permits(mic: true, video: true))
        XCTAssertTrue(voice.permits(mic: true, video: false))
        XCTAssertFalse(voice.permits(mic: true, video: true))
        XCTAssertTrue(CallAccess(microphone: true, camera: true).permits(mic: true, video: true))
    }

    @MainActor func testOnlyRelayCallsCanClaimNoDirectRouteWasAttempted() async {
        XCTAssertEqual(CallCoordinator.mediaFailure("route", route: .direct), .media)
        XCTAssertEqual(CallCoordinator.mediaFailure("route", route: .discover), .media)
        XCTAssertEqual(CallCoordinator.mediaFailure("route", route: nil), .media)
        XCTAssertEqual(CallCoordinator.mediaFailure("route", route: .relay), .relay)
        XCTAssertEqual(CallCoordinator.mediaFailure("protection", route: .direct), .unsupported)
    }

    func testPrecallConsentMatrix() {
        var settings = CallChoices()
        XCTAssertNil(settings.route)
        XCTAssertTrue(settings.valid(video: false, incoming: false, hardened: false))
        settings.voice = .lower
        XCTAssertFalse(settings.valid(video: true, incoming: false, hardened: false))
        settings.blur = true
        XCTAssertFalse(settings.valid(video: false, incoming: false, hardened: true))
        XCTAssertTrue(settings.valid(video: true, incoming: false, hardened: true))
        settings.withoutCamera = true
        XCTAssertFalse(settings.valid(video: true, incoming: true, hardened: true))
        settings.blur = false
        XCTAssertFalse(settings.valid(video: true, incoming: false, hardened: true))
        XCTAssertTrue(settings.valid(video: true, incoming: true, hardened: true))
    }

    func testPinnedPageIncludesWebKitTransformsAndNoRemoteScripts() throws {
        let page = try CallPage.render()
        XCTAssertTrue(page.contains("new RTCRtpScriptTransform(worker"))
        XCTAssertTrue(page.contains("typeof self.onrtctransform"))
        XCTAssertTrue(page.contains("rtp.transform !== transform"))
        XCTAssertTrue(page.contains("const endpoints = new Map()"))
        XCTAssertTrue(page.contains("rtp.transform !== endpoints.get(rtp)"))
        XCTAssertTrue(page.contains("endpoints.clear();"))
        XCTAssertTrue(page.contains("try { worker?.terminate(); } finally { URL.revokeObjectURL(url); }"))
        XCTAssertTrue(page.contains("waitingUntil = Math.min(setupLimit, now + 20000);"))
        XCTAssertTrue(page.contains("message.kind === 'enable' && (!initialized || !message.data)"))
        XCTAssertTrue(page.contains("window.vxProbeWorker = async budget"))
        XCTAssertTrue(page.contains("cancelProbe?.();"))
        XCTAssertTrue(page.contains("timer = setTimeout(fault, 18000);"))
        XCTAssertFalse(page.contains("timer = setTimeout(fault, 6000);"))
        XCTAssertTrue(page.contains("connect-src 'none'"))
        XCTAssertFalse(page.contains("<script src="))
        XCTAssertFalse(page.contains("rtp.createEncodedStreams()"))
        XCTAssertThrowsError(try CallPage.render(nil))
    }

    @MainActor func testCallUsesAuthenticatedSignalingAndEncryptedRoom() async throws {
        let first = try CallInvitation.make(roomID: room, caller: sender, callee: user, video: false)
        let broker = TestCallService()
        let caller = try CallRelay(first, userID: sender, connection: broker.endpoint(true))
        try await caller.create()
        let body = try XCTUnwrap(broker.content)
        let received = try CallInvitation.parse(content: body, roomID: room, sender: sender, userID: user)
        let receiver = try CallRelay(received, userID: user, connection: broker.endpoint(false))
        let ringing = try await receiver.read()
        XCTAssertTrue(ringing.signals.isEmpty)
        try await receiver.write("accept")
        let acceptance = try await caller.read()
        XCTAssertEqual(acceptance.signals, ["accept"])
        try await caller.write("offer")
        let offer = try await receiver.read()
        XCTAssertEqual(offer.signals, ["offer"])
        try await receiver.write("answer")
        let answer = try await caller.read()
        XCTAssertEqual(answer.signals, ["answer"])
        XCTAssertFalse(broker.queue.flatMap { $0 }.contains("accept"))
        broker.verified = false
        do { try await caller.write("restart"); XCTFail("Peer changed during call") } catch CallFailure.identity {}
        XCTAssertEqual(broker.queue[1].count, 1)
        broker.verified = true
        caller.close(notify: false)
        do { _ = try await caller.read(); XCTFail("Closed call read") } catch CallFailure.stale {}
        receiver.close(notify: false)
    }

    @MainActor func testCancellationDuringCreateNeverPostsAnInvitation() async throws {
        let invite = try CallInvitation.make(roomID: room, caller: sender, callee: user, video: false)
        let broker = TestCallService()
        let initial = broker.endpoint(true)
        let connection = CallConnection(request: { method, path, data in
            if path.hasSuffix("/create") {
                withUnsafeCurrentTask { $0?.cancel() }
            }
            return try await initial.request(method, path, data)
        }, verified: initial.verified, send: initial.send, hardened: initial.hardened)
        let relay = try CallRelay(invite, userID: sender, connection: connection)
        let work = Task { @MainActor in try await relay.create() }
        do { try await work.value; XCTFail("A cancelled setup started") } catch is CancellationError {}
        XCTAssertNil(broker.content)
        relay.close(notify: false)
    }

    @MainActor func testLostReceiptRetriesTheIdenticalSealedPacket() async throws {
        let invite = try CallInvitation.make(roomID: room, caller: sender, callee: user, video: true)
        let broker = TestCallService()
        let original = broker.endpoint(false)
        var missed: String?
        let connection = CallConnection(request: { method, path, data in
            if path.hasSuffix("/send") && missed == nil {
                let object = try XCTUnwrap(try JSONSerialization.jsonObject(with:XCTUnwrap(data)) as? [String:Any])
                missed = try XCTUnwrap(object["data"] as? String)
                throw CallFailure.http(503)
            }
            return try await original.request(method,path,data)
        }, verified: original.verified, send: original.send, hardened: original.hardened)
        let receiver = try CallRelay(invite, userID:user, connection:connection)
        try await receiver.write("accept")
        XCTAssertEqual(broker.queue[0], [try XCTUnwrap(missed)])
        receiver.close(notify:false)
    }

    @MainActor func testPollRetryKeepsPositionAndImmediateAccountChecks() async throws {
        let invite = try CallInvitation.make(roomID: room, caller: sender, callee: user, video: false)
        let service = TestCallService()
        let original = service.endpoint(false)
        var checked = 0
        var local = true
        var cursors = [Int]()
        let connection = CallConnection(request: { method, path, data in
            let object = try XCTUnwrap(try JSONSerialization.jsonObject(with:XCTUnwrap(data)) as? [String:Any])
            cursors.append(try XCTUnwrap(object["after"] as? Int))
            if cursors.count == 1 { throw URLError(.networkConnectionLost) }
            return try await original.request(method,path,data)
        }, verified: { _,_ in checked += 1; return true }, send: original.send, hardened: original.hardened,
        localCheck: { _,_ in local })
        let channel = try CallRelay(invite, userID:user, connection:connection)
        let result = try await channel.read()
        XCTAssertFalse(result.ended)
        XCTAssertTrue(result.signals.isEmpty)
        XCTAssertEqual(cursors, [0,0])
        XCTAssertEqual(checked, 1)
        local = false
        do { _ = try await channel.read(); XCTFail("Stale account was trusted") } catch CallFailure.identity {}
        XCTAssertEqual(cursors,[0,0])
        channel.close(notify:false)
    }

    @MainActor func testTurnRefreshRechecksContactAndNeverRetriesARefusal() async throws {
        let invite = try CallInvitation.make(roomID: room, caller: sender, callee: user, video: true)
        let service = TestCallService()
        let origin = service.endpoint(true)
        var checks = 0, requests = 0
        let endpoint = CallConnection(request: { method, path, _ in
            XCTAssertEqual(method, "GET")
            XCTAssertEqual(path, "/_matrix/client/v3/voip/turnServer")
            requests += 1
            if requests == 1 { throw URLError(.timedOut) }
            if requests >= 3 { throw CallFailure.http(403) }
            let data: [String: Any] = ["uris":["turn:turn.vellivex.com:3478?transport=udp"],
                "username":"\(CallInvitation.now/1000 + 300):fixture", "password":"synthetic-password", "ttl":300]
            return try JSONSerialization.data(withJSONObject: data)
        }, verified: { _,_ in checks += 1; return true }, send: origin.send, hardened: origin.hardened)
        let channel = try CallRelay(invite, userID: sender, connection: endpoint)
        defer { channel.close(notify: false) }
        let turn = try await channel.turn(.relay)
        XCTAssertNotNil(turn)
        XCTAssertEqual(requests, 2)
        XCTAssertEqual(checks, 2)
        do { _ = try await channel.turn(.relay); XCTFail("Refused relay grant") } catch CallFailure.http(403) {}
        XCTAssertEqual(requests, 3)
        XCTAssertNil(service.content)
    }

    @MainActor func testNoFallbackOrMediaInvitationAfterRelayRefusal() async throws {
        let invite = try CallInvitation.make(roomID: room, caller: sender, callee: user, video: true)
        let broker = TestCallService()
        let channel = try CallRelay(invite, userID: sender, connection: broker.endpoint(true))
        let direct = try await channel.turn(.direct)
        XCTAssertNil(direct)
        XCTAssertTrue(broker.routes.isEmpty)
        do { _ = try await channel.turn(.relay); XCTFail("Unavailable relay") } catch CallFailure.relay {}
        XCTAssertEqual(broker.routes, ["/_matrix/client/v3/voip/turnServer"])
        XCTAssertNil(broker.content)
        broker.verified = false
        do { try await channel.create(); XCTFail("Invalid contact") } catch CallFailure.identity {}
        XCTAssertNil(broker.content)
        channel.close(notify: false)
    }
    func testConnectedTimeExcludesRingingAndSurvivesReconnect() throws {
        let origin = ContinuousClock.now
        var call = CallContinuity(invitation: try read(), wall: now, now: origin)
        XCTAssertNil(call.elapsed(now: origin))
        try call.accept(wall: now + 10_000, now: origin.advanced(by: .seconds(10)))
        XCTAssertNil(call.elapsed(now: origin.advanced(by: .seconds(14))))
        let connected = origin.advanced(by: .seconds(15))
        try call.media(connected: true, now: connected)
        XCTAssertEqual(call.elapsed(now: connected), 0)
        try call.media(connected: false, now: connected.advanced(by: .seconds(20)))
        try call.media(connected: true, now: connected.advanced(by: .seconds(24)))
        XCTAssertEqual(call.elapsed(now: connected.advanced(by: .milliseconds(24_999))), 24)
        XCTAssertNil(call.elapsed(now: origin))
    }

    @MainActor func testAudioControlsOnlyActOnTheCurrentBuiltInRoute() async {
        let device = TestCallAudio()
        var route = CallAudioState()
        route.refresh(device.output)
        route.toggle(active: false, on: device)
        XCTAssertTrue(device.requests.isEmpty)
        device.output = .accessory
        route.toggle(active: true, on: device)
        route.toggle(active: true, on: device)
        XCTAssertTrue(device.requests.isEmpty)
        XCTAssertEqual(route.output, .accessory)
        device.output = .receiver
        route.refresh(device.output)
        route.toggle(active: true, on: device)
        XCTAssertEqual(route.output, .speaker)
        XCTAssertFalse(route.unchanged)
        device.permitted = false
        route.toggle(active: true, on: device)
        XCTAssertEqual(route.output, .speaker)
        XCTAssertTrue(route.unchanged)
        device.permitted = true
        route.toggle(active: true, on: device)
        XCTAssertEqual(device.requests, [true, false, false])
        XCTAssertEqual(route.output, .receiver)
        XCTAssertFalse(route.unchanged)
    }

    @MainActor func testCleanupRetiresOnlyTheExistingInvitationOnce() async throws {
        let invite = try CallInvitation.make(roomID: room, caller: sender, callee: user, video: false)
        let broker = TestCallService()
        var notices = [Data]()
        var connection = broker.endpoint(true)
        connection.notifyEnd = { notices.append($0.body) }
        let unopened = try CallRelay(invite, userID: sender, connection: connection)
        unopened.close(notify: true)
        let channel = try CallRelay(invite, userID: sender, connection: connection)
        try await channel.create()
        broker.verified = false
        channel.close(notify: true)
        channel.close(notify: true)
        for _ in 0..<50 where notices.isEmpty { await Task.yield() }
        XCTAssertEqual(notices.count, 1)
        let notice = try XCTUnwrap(notices.first)
        XCTAssertEqual(try JSONDecoder().decode([String: String].self, from: notice), ["id": invite.id])
        XCTAssertEqual(broker.routes, ["/_synapse/client/vellivex/call/create"])
    }
}

@MainActor private final class TestCallAudio: CallAudioDevice {
    var output = CallOutput.receiver
    var permitted = true
    var requests = [Bool]()
    func setSpeaker(_ enabled: Bool) throws {
        requests.append(enabled)
        guard permitted else { throw CallFailure.denied }
        output = enabled ? .speaker : .receiver
    }
    func releaseRoute() { output = .receiver }
}

@MainActor private final class TestCallService {
    var routes = [String]()
    var queue = [[String](), [String]()]
    var content: Data?
    var verified = true

    func endpoint(_ caller: Bool) -> CallConnection {
        let side = caller ? 0 : 1
        return CallConnection(request: { method, path, data in
            self.routes.append(path)
            if method == "GET" { return Data("{}".utf8) }
            guard method == "POST", let data, let payload = try JSONSerialization.jsonObject(with: data) as? [String: Any],
                  path.hasPrefix("/_synapse/client/vellivex/call/") else { throw CallFailure.signal }
            switch path.split(separator: "/").last {
            case "create": XCTAssertTrue(caller); XCTAssertEqual(Set(payload.keys), ["id","room","peer"])
            case "send":
                XCTAssertEqual(Set(payload.keys), ["id","data"])
                self.queue[1-side].append(try XCTUnwrap(payload["data"] as? String))
            case "poll":
                let after = try XCTUnwrap(payload["after"] as? Int)
                let events = self.queue[side].enumerated().dropFirst(after).map { index, data in
                    ["seq":index + 1, "data":data] as [String: Any]
                }
                return try JSONSerialization.data(withJSONObject: ["events":events, "ended":false] as [String: Any])
            default: throw CallFailure.signal
            }
            return Data("{}".utf8)
        }, verified: { _, _ in self.verified }, send: { _, data in self.content = data }, hardened: { false })
    }
}
