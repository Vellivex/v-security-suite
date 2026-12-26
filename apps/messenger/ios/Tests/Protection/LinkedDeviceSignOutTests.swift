// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

@MainActor
private final class LinkedDeviceFixture {
    let owner = LinkedDeviceOwner(session: UUID(), user: "fixture", device: "THIS", maximum: true)!
    lazy var active: LinkedDeviceOwner? = owner
    var now: TimeInterval = 1_000
    lazy var flow = LinkedDeviceSignOut(time: { [weak self] in self?.now ?? .infinity })
    var ids = ["OTHER", "THIS"]
    var paths = [String]()
    var onList: (() -> Void)?
    var onRequest: (() -> Void)?
    var unavailable = false
    var loseReply = false
    var remove = true
    var reported = "OTHER"
    var challenge = String(repeating: "a", count: 43)
    let endpoint = "/_synapse/client/vellivex/devices/"
    let list = "/_matrix/client/v3/devices"

    var current: LinkedDeviceSignOut.Current { { self.active } }
    var request: ProtectionRequest {
        { method, path, data, authenticated in
            XCTAssertTrue(authenticated)
            self.paths.append(path)
            switch path {
            case self.list:
                XCTAssertEqual(method, "GET")
                XCTAssertNil(data)
                self.onList?()
                return try vxData(["devices": self.ids.map { ["device_id": $0] }])
            case self.endpoint + "request":
                XCTAssertEqual(method, "POST")
                let body = try vxObject(XCTUnwrap(data))
                XCTAssertEqual(body as? [String: String], ["device_id": "OTHER", "email": "owner@example.test"])
                if self.unavailable { throw CallFailure.http(404) }
                self.onRequest?()
                return try vxData(["challenge_id": self.challenge])
            case self.endpoint + "confirm":
                XCTAssertEqual(method, "POST")
                let body = try vxObject(XCTUnwrap(data))
                XCTAssertEqual(body as? [String: String], ["device_id": "OTHER", "challenge_id": self.challenge, "code": "00123456"])
                if self.remove { self.ids.removeAll(where: { $0 == "OTHER" }) }
                if self.loseReply { throw CallFailure.http(502) }
                return try vxData(["removed": self.reported])
            default:
                XCTFail("Unexpected endpoint")
                throw VxFailure.invalid
            }
        }
    }

    func begin(_ target: String = "OTHER") async throws {
        try await flow.sendCode(target: target, email: " Owner@EXAMPLE.test ", owner: owner,
                                current: current, request: request)
    }

    @discardableResult
    func confirm(_ target: String = "OTHER", code: String = "00123456", consent: Bool = true) async throws -> [LinkedDeviceItem] {
        try await flow.confirm(target: target, code: code, confirmed: consent, owner: owner,
                               current: current, request: request)
    }
}

final class LinkedDeviceSignOutTests: XCTestCase {
    func testInventoryValidatesEveryIDAndSanitizesDisplayMetadata() throws {
        let fixture: [VXJSON] = [
            ["device_id": "OTHER", "display_name": "unsafe\u{202E}\nname", "last_seen_ts": 10_000, "last_seen_ip": "192.0.2.1"],
            ["device_id": "THIS", "display_name": String(repeating: "a", count: 100), "last_seen_ts": true]
        ]
        let result = try LinkedDeviceItem.read(vxData(["devices": fixture]), current: "THIS")
        XCTAssertEqual(result.map(\.id), ["THIS", "OTHER"])
        XCTAssertTrue(result[0].current)
        XCTAssertEqual(result[0].name.count, 60)
        XCTAssertNil(result[0].seen)
        XCTAssertEqual(result[1].name, "unsafename")
        XCTAssertEqual(result[1].seen, Date(timeIntervalSince1970: 10))
        XCTAssertFalse(result[1].current)
        for ids in [[], ["OTHER"], ["THIS", "THIS"], ["OTHER", "THIS", "OTHER"],
                    ["THIS", ""], ["THIS", "*"], ["THIS", "bad id"], ["THIS", "\u{202E}"],
                    ["THIS", String(repeating: "x", count: 257)]] {
            let payload = try vxData(["devices": ids.map { ["device_id": $0] }])
            XCTAssertThrowsError(try LinkedDeviceItem.read(payload, current: "THIS"))
        }
        for field in ["next_batch", "errcode"] {
            XCTAssertThrowsError(try LinkedDeviceItem.read(vxData(["devices": fixture, field: "x"]), current: "THIS"))
        }
        XCTAssertThrowsError(try LinkedDeviceItem.read(Data(repeating: 0, count: 131_073), current: "THIS"))
    }

    @MainActor func testRemovalRefetchesBeforeBothPostsAndChecksAfterwards() async throws {
        let f = LinkedDeviceFixture()
        let initial = try await f.flow.inventory(owner: f.owner, current: f.current, request: f.request)
        XCTAssertEqual(initial.map(\.id), ["THIS", "OTHER"])
        try await f.begin()
        XCTAssertEqual(f.flow.pendingTarget(for: f.owner), "OTHER")
        let remaining = try await f.confirm()
        XCTAssertEqual(remaining.map(\.id), ["THIS"])
        XCTAssertNil(f.flow.pendingTarget(for: f.owner))
        XCTAssertEqual(f.paths, [f.list, f.list, f.endpoint + "request", f.list, f.endpoint + "confirm", f.list])
        do { try await f.confirm(); XCTFail("Replayed a used code") } catch { }
        XCTAssertEqual(f.paths.count, 6)
    }

    @MainActor func testCurrentDeviceAndInvalidInputsCannotSubmit() async throws {
        let f = LinkedDeviceFixture()
        for bad in ["", "*", "THIS", "bad\nID"] {
            do { try await f.begin(bad); XCTFail("Bad target") } catch { }
        }
        XCTAssertTrue(f.paths.isEmpty)
        for invalid in ["a", "foo @example.test", "foo\n@example.test", "a@@example.test", ".a@example.test", "a..b@example.test"] {
            XCTAssertNil(LinkedDeviceSignOut.email(invalid))
        }
        try await f.begin()
        let paths = f.paths
        do { try await f.confirm(consent: false); XCTFail("Consent missing") } catch { }
        do { try await f.confirm("THIS"); XCTFail("Current device") } catch { }
        do { try await f.confirm("ANOTHER"); XCTFail("Changed target") } catch { }
        for bad in ["", "1234567", "123456789", "1234567 ", "١٢٣٤٥٦٧٨"] {
            do { try await f.confirm(code: bad); XCTFail("Invalid code") } catch { }
        }
        XCTAssertEqual(f.paths, paths)
    }

    @MainActor func testAccountAndSessionChangesOrExpiryDiscardChallenge() async throws {
        let f = LinkedDeviceFixture()
        for owner in [
            LinkedDeviceOwner(session: UUID(), user: "fixture", device: "THIS", maximum: true),
            LinkedDeviceOwner(session: f.owner.session, user: "changed", device: "THIS", maximum: true),
            LinkedDeviceOwner(session: f.owner.session, user: "fixture", device: "changed", maximum: true),
            LinkedDeviceOwner(session: f.owner.session, user: "fixture", device: "THIS", maximum: false)
        ] {
            try await f.begin()
            XCTAssertNil(f.flow.pendingTarget(for: try XCTUnwrap(owner)))
            XCTAssertNil(f.flow.pendingTarget(for: f.owner))
        }
        for delta in [-1.0, 600.0] {
            try await f.begin()
            f.now += delta
            do { try await f.confirm(); XCTFail("Used expired code") } catch { }
        }
        XCTAssertFalse(f.paths.contains(f.endpoint + "confirm"))
    }

    @MainActor func testMissingTargetChangedOwnerOrCancelledRequestCannotAdvance() async throws {
        let f = LinkedDeviceFixture()
        f.ids = ["THIS"]
        do { try await f.begin(); XCTFail("Absent target") } catch { }
        XCTAssertEqual(f.paths, [f.list])
        f.ids = ["OTHER", "THIS"]
        f.onList = { [weak f] in f?.active = nil }
        do { try await f.begin(); XCTFail("Owner changed mid-list") } catch { }
        XCTAssertEqual(f.paths, [f.list, f.list])
        f.active = f.owner
        f.onList = nil
        f.onRequest = { [weak f] in f?.flow.cancelRequest() }
        do { try await f.begin(); XCTFail("Cancelled request") } catch { }
        XCTAssertNil(f.flow.pendingTarget(for: f.owner))
        f.onRequest = nil
        try await f.begin()
        f.ids.removeFirst()
        do { try await f.confirm(); XCTFail("Target disappeared") } catch { }
        XCTAssertFalse(f.paths.contains(f.endpoint + "confirm"))
    }

    @MainActor func testNoFalseSuccessOrReplayAfterLostOrConflictingResponse() async throws {
        for variant in 0...2 {
            let f = LinkedDeviceFixture()
            try await f.begin()
            if variant == 0 { f.loseReply = true }
            if variant == 1 { f.remove = false }
            if variant == 2 { f.reported = "OTHER2" }
            do { try await f.confirm(); XCTFail("Confirmed unverified sign-out") }
            catch { XCTAssertEqual(error as? LinkedDeviceSignOut.Failure, .uncertain) }
            do { try await f.confirm(); XCTFail("Replayed ambiguous sign-out") } catch { }
            XCTAssertEqual(f.paths.filter { $0 == f.endpoint + "confirm" }.count, 1)
        }
    }

    @MainActor func testUnsupportedServerOrMalformedChallengeLeavesNoRemovalAuthority() async throws {
        let f = LinkedDeviceFixture()
        f.unavailable = true
        do { try await f.begin(); XCTFail("Server unavailable") }
        catch { XCTAssertEqual(error as? LinkedDeviceSignOut.Failure, .unavailable) }
        f.unavailable = false
        for bad in ["", "short", String(repeating: "a", count: 42) + "\n"] {
            f.challenge = bad
            do { try await f.begin(); XCTFail("Malformed response") } catch { }
            XCTAssertNil(f.flow.pendingTarget(for: f.owner))
        }
        XCTAssertFalse(f.paths.contains(f.endpoint + "confirm"))
    }
}
