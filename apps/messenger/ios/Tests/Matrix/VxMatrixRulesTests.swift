// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
import MatrixRustSDK
@testable import Vellivex

final class VxMatrixRulesTests: XCTestCase {
    private let pair = VxMatrixPair(roomID: "!fixture:fixture.test",
        owner: "@alpha:messenger.vellivex.com", peer: "@bravo:messenger.vellivex.com",
        ownerKey: Data(repeating: 1, count: 32).base64EncodedString(),
        peerKey: Data(repeating: 2, count: 32).base64EncodedString())

    func testIdentityContinuity() {
        XCTAssertTrue(VxMatrixRules.local(pair.owner))
        for other in ["@alpha:fixture.test", "@:messenger.vellivex.com", "@a:b:messenger.vellivex.com",
                      pair.owner + ".invalid", "@a b:messenger.vellivex.com"] {
            XCTAssertFalse(VxMatrixRules.local(other))
        }
        for device in ["", "*", "A\n", "a b", String(repeating: "x", count: 257)] {
            XCTAssertFalse(VxMatrixRules.device(device))
        }
        for previous in [true, false] {
            for verified in [true, false] {
                XCTAssertEqual(VxMatrixRules.acceptsIdentity(verified: verified, previous: previous,
                    violation: false, master: pair.ownerKey), verified || !previous)
                XCTAssertFalse(VxMatrixRules.acceptsIdentity(verified: verified, previous: previous,
                    violation: true, master: pair.ownerKey))
                XCTAssertFalse(VxMatrixRules.acceptsIdentity(verified: verified, previous: previous,
                    violation: false, master: Data(repeating: 0, count: 32).base64EncodedString()))
            }
        }
    }

    func testOnlyFirstContactGetsIdentityException() {
        XCTAssertTrue(VxMatrixRules.shields(normal: .none, strict: .none, first: false))
        XCTAssertTrue(VxMatrixRules.shields(normal: .none, strict: .red(code: .unverifiedIdentity), first: true))
        XCTAssertFalse(VxMatrixRules.shields(normal: .none, strict: .red(code: .unverifiedIdentity), first: false))
        for code in [TimelineEventShieldStateCode.unknownDevice, .unsignedDevice, .sentInClear,
                     .authenticityNotGuaranteed, .mismatchedSender, .verificationViolation] {
            XCTAssertFalse(VxMatrixRules.shields(normal: .none, strict: .red(code: code), first: true))
            XCTAssertFalse(VxMatrixRules.shields(normal: .grey(code: code), strict: .none, first: true))
        }
        var info = EventEncryptionInfo(senderId: pair.peer, senderDeviceId: "TEST", senderCurve25519Key: pair.peerKey,
                                       sessionId: "session", shieldState: .none, shieldStateStrict: .none)
        XCTAssertTrue(VxMatrixRules.origin(info, sender: pair.peer, first: false, room: true))
        XCTAssertFalse(VxMatrixRules.origin(nil, sender: pair.peer, first: false, room: true))
        XCTAssertFalse(VxMatrixRules.origin(info, sender: pair.owner, first: false, room: true))
        info.sessionId = nil
        XCTAssertFalse(VxMatrixRules.origin(info, sender: pair.peer, first: false, room: true))
        XCTAssertTrue(VxMatrixRules.origin(info, sender: pair.peer, first: false, room: false))
        info.senderDeviceId = "*"
        XCTAssertFalse(VxMatrixRules.origin(info, sender: pair.peer, first: false, room: false))
    }

    func testRejectsRawTextAndWrongAudience() throws {
        let packet = VxPacket(kind: "offer", sender: pair.peer, recipient: pair.owner, tag: pair.ownerKey,
                              data: Data([0, 1]).base64EncodedString())
        let wire = try packet.wire()
        let event = try VxMatrixRules.message(pair: pair, id: "$id", sender: pair.peer, timestamp: 8, content: wire)
        XCTAssertEqual(try VxPacket.parse(event.content), packet)
        XCTAssertThrowsError(try VxMatrixRules.message(pair: pair, id: "$id", sender: pair.peer,
                                                       timestamp: .max, content: wire))
        XCTAssertThrowsError(try VxMatrixRules.packet(wire, pair: pair, sender: pair.owner))
        for bad in [#"{"msgtype":"m.text","body":"cleartext"}"#,
                    wire.replacingOccurrences(of: pair.owner, with: pair.peer),
                    wire.replacingOccurrences(of: VxPacket.notice, with: "other") ] {
            XCTAssertThrowsError(try VxMatrixRules.packet(bad, pair: pair, sender: pair.peer))
        }
        let control = try vxData(["room": pair.roomID, "setup": vxObject(Data(wire.utf8))] as VXJSON)
        let value = String(decoding: control, as: UTF8.self)
        try VxMatrixRules.control(value, pair: pair, sender: pair.peer)
        for bad in [value.replacingOccurrences(of: pair.roomID, with: "!other:fixture.test"),
                    value.replacingOccurrences(of: "offer", with: "data")] {
            XCTAssertThrowsError(try VxMatrixRules.control(bad, pair: pair, sender: pair.peer))
        }
    }

    func testTimerReferencesRequireCurrentCreatorState() throws {
        let state: VXJSON = ["type": VxMatrixTimer.eventType, "room_id": pair.roomID,
                             "sender": pair.owner, "state_key": "", "content": ["reference": "$notice"]]
        func read(_ body: VXJSON, _ status: Int = 200) throws -> String? {
            try VxMatrixTimer.reference(status: status, data: vxData(body), roomID: pair.roomID, creator: pair.owner)
        }
        XCTAssertEqual(try read(state), "$notice")
        XCTAssertNil(try read(["errcode": "M_NOT_FOUND"], 404))
        XCTAssertThrowsError(try read(["errcode": "M_FORBIDDEN"], 404))
        XCTAssertThrowsError(try read(state, 500))
        for change: VXJSON in [["sender": pair.peer], ["room_id": "!other:fixture.test"], ["state_key": "other"],
                               ["content": ["reference": "not-event"]],
                               ["content": ["reference": "$ok", "com.vellivex.previous_state": 0]]] {
            XCTAssertThrowsError(try read(state.merging(change) { _, new in new }))
        }
    }

    func testRecoveryRequiresTheOriginalStoreAndBoundCutoff() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let first = try VxMatrixRules.prepareStore(directory, cutoff: 90)
        XCTAssertEqual(first.0, 90)
        XCTAssertFalse(first.1)
        let item = directory.appendingPathComponent("matrix-sdk-crypto.sqlite3")
        try Data([1]).write(to: item)
        XCTAssertTrue(try VxMatrixRules.prepareStore(directory, cutoff: nil).1)
        XCTAssertThrowsError(try VxMatrixRules.prepareStore(directory, cutoff: 89))
        try FileManager.default.removeItem(at: item)
        XCTAssertFalse(try VxMatrixRules.prepareStore(directory, cutoff: 90).1)
    }

    @MainActor func testServiceClientNeverAcceptsAnAlternateHomeserver() async throws {
        let client = VxMatrixTransport()
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        do {
            try await client.connect(homeserver: "http://127.0.0.1:39743", userID: pair.owner, deviceID: "TEST",
                accessToken: "fixture", directory: directory, storeKey: Data(repeating: 1, count: 32),
                recoveryConfirmed: true)
            XCTFail("Service accepted a disposable homeserver")
        } catch VxFailure.invalid {}
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path))
        XCTAssertFalse(client.synced)
    }
}
