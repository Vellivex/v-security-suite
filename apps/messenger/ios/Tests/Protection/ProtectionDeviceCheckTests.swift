// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class ProtectionDeviceCheckTests: XCTestCase {
    func testMaximumAcceptsOnlyOneCurrentSignedInDevice() throws {
        typealias Outcome = VGuardLinkedDevice.Outcome
        func check(_ rows: Any) throws -> Outcome {
            let body = try vxData(["devices": rows])
            return Outcome.inspect(body, current: "LOCAL")
        }
        XCTAssertEqual(try check([["device_id": "LOCAL", "display_name": "fixture"]]), .onlyCurrent)
        XCTAssertEqual(try check([["device_id": "OTHER"]]), .unexpected)
        XCTAssertEqual(try check([["device_id": "LOCAL"], ["device_id": "OTHER"]]), .unexpected)
        XCTAssertEqual(try check([["device_id": "LOCAL"], ["device_id": "LOCAL"]]), .unexpected)
        XCTAssertEqual(try check([["device_id": 123]]), .unavailable)
        XCTAssertEqual(try check([["device_id": "*"]]), .unavailable)
        XCTAssertEqual(try check([]), .unavailable)
        XCTAssertEqual(try check("LOCAL"), .unavailable)
        for key in ["errcode", "next_batch"] {
            let malformed: VXJSON = [key: "fixture", "devices": [["device_id": "LOCAL"]]]
            XCTAssertEqual(try Outcome.inspect(vxData(malformed), current: "LOCAL"), .unavailable)
        }
        XCTAssertEqual(Outcome.inspect(nil, current: "LOCAL"), .unavailable)
        XCTAssertEqual(Outcome.inspect(Data("{}".utf8), current: "LOCAL"), .unavailable)
        XCTAssertEqual(Outcome.inspect(Data(repeating: 0, count: 262_145), current: "LOCAL"), .unavailable)
        let request = try VxHTTP.make("GET", "/_matrix/client/v3/devices", body: nil, token: "fixture")
        XCTAssertNil(request.httpBody)
        XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer fixture")
        XCTAssertEqual(request.url?.host, VxHTTP.host)
    }

    func testMaximumRechecksAtFourMinutesAndClosesAtFive() throws {
        var devices = VGuardLinkedDevice()
        XCTAssertNil(devices.begin(at: -.infinity))
        let request = try XCTUnwrap(devices.begin(at: 20))
        XCTAssertEqual(devices.status(at: 20), .checkingDevice)
        XCTAssertNil(devices.begin(at: 21))
        XCTAssertTrue(devices.finish(request, outcome: .onlyCurrent, at: 22))
        XCTAssertNil(devices.begin(at: 259.99))
        let refresh = try XCTUnwrap(devices.begin(at: 260))
        XCTAssertEqual(devices.status(at: 319.99), .text)
        XCTAssertEqual(devices.status(at: 320), .deviceUnavailable)
        XCTAssertTrue(devices.finish(refresh, outcome: .unexpected, at: 321))
        XCTAssertEqual(devices.status(at: 321), .otherDevice)
        XCTAssertFalse(devices.finish(request, outcome: .onlyCurrent, at: 325))
        XCTAssertEqual(devices.status(at: 325), .otherDevice)
        let retry = try XCTUnwrap(devices.begin(at: 326, retry: true))
        XCTAssertTrue(devices.finish(retry, outcome: .unavailable, at: 327))
        XCTAssertNil(devices.begin(at: 335, retry: true))
        XCTAssertEqual(devices.status(at: 336), .deviceUnavailable)
        let next = try XCTUnwrap(devices.begin(at: 336, retry: true))
        XCTAssertTrue(devices.finish(next, outcome: .onlyCurrent, at: 636))
        XCTAssertEqual(devices.status(at: 636), .checkingDevice)
    }

    func testMaximumDropsDeviceProofOnRouteChangeOrStaleReading() throws {
        let grant = try XCTUnwrap(VGuardScope(account: ("fixture", "device", true), visibleUser: "fixture",
            expiry: 200, now: 100, ready: true, foreground: true, unlocked: true, captured: false))
        var guardState = VGuardMaximum(grant: grant)
        let run = guardState.run
        guardState.update(path: .connected(.wireless, dns: true), proxy: .direct, time: 1, run: run, scope: grant)
        XCTAssertEqual(guardState.status(scope: grant, time: 1), .checkingDevice)
        let first = try XCTUnwrap(guardState.linked.begin(at: 1))
        guardState.linked.finish(first, outcome: .onlyCurrent, at: 2)
        XCTAssertEqual(guardState.status(scope: grant, time: 2), .text)
        XCTAssertEqual(guardState.status(scope: nil, time: 3), .unavailable)
        let old = try XCTUnwrap(guardState.linked.begin(at: 12, retry: true))
        guardState.update(path: .connected(.mobile, dns: true), proxy: .direct, time: 13, run: run, scope: grant)
        XCTAssertFalse(guardState.linked.finish(old, outcome: .onlyCurrent, at: 14))
        XCTAssertEqual(guardState.status(scope: grant, time: 14), .checkingDevice)
        let fresh = try XCTUnwrap(guardState.linked.begin(at: 14))
        guardState.linked.finish(fresh, outcome: .onlyCurrent, at: 15)
        XCTAssertEqual(guardState.status(scope: grant, time: 15), .text)
        XCTAssertEqual(guardState.status(scope: grant, time: 32), .stale)
        guardState.update(path: .connected(.mobile, dns: true), proxy: .direct, time: 33, run: run, scope: grant)
        XCTAssertEqual(guardState.status(scope: grant, time: 33), .checkingDevice)
        guardState.update(path: .connected(.mobile, dns: true), proxy: .configured, time: 34, run: run, scope: grant)
        XCTAssertEqual(guardState.status(scope: grant, time: 34), .proxy)
    }
}
