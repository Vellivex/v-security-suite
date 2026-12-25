// SPDX-License-Identifier: AGPL-3.0-only
import CFNetwork
import XCTest
@testable import Vellivex

final class VGuardWatchTests: XCTestCase {
    private func report(_ hardware: VGuardHardware = .unavailable) throws -> VGuardReport {
        let grant = VGuardScope(account: ("owner", "device", true), visibleUser: "owner", expiry: 101, now: 100,
                                ready: true, foreground: true, unlocked: true, captured: false)
        return try XCTUnwrap(VGuardReport.start(scope: grant) {
            VGuardDevice(system: "18.0", authentication: .available, pin: true, microphone: .denied,
                         camera: .denied, photos: .selected, history: .unknown, hardware: hardware)
        })
    }

    func testVGuardHardwareResultNeverCertifiesSystemIntegrity() throws {
        for state in [VGuardHardware.verifiedOperation, .unavailable, .inconclusive] {
            let findings = try report(state).findings
            let operation = try XCTUnwrap(findings.first { $0.id == "enclave" })
            XCTAssertEqual(operation.status, state == .verifiedOperation ? .checked : .notChecked)
            for id in ["integrity", "forensics", "privacy", "threats", "management", "spyware"] {
                XCTAssertEqual(findings.first { $0.id == id }?.status, .notChecked)
            }
        }
    }

    func testVGuardPermissionChangesRefreshRowsWithoutStaleOrRepeatedAlerts() throws {
        var scan = try report()
        let event = VGuardEvent.access(.init(microphone: .allowed, camera: .allowed, photos: .allowed,
                                             history: .conflict))
        XCTAssertFalse(scan.accept(event, run: scan.id, current: nil))
        XCTAssertFalse(scan.accept(event, run: UUID(), current: scan.scope))
        XCTAssertTrue(scan.notices.isEmpty)
        XCTAssertTrue(scan.accept(event, run: scan.id, current: scan.scope))
        XCTAssertEqual(Set(scan.notices), ["Microphone access expanded", "Camera access expanded",
                                          "Photos access expanded", "Contact key conflict"])
        XCTAssertEqual(Set(scan.findings.filter { $0.status == .review }.map(\.id)), ["photos", "keys"])
        scan.dismissNotices()
        scan.accept(event, run: scan.id, current: scan.scope)
        XCTAssertTrue(scan.notices.isEmpty)
        scan.accept(.access(.init(microphone: .denied, camera: .denied, photos: .selected, history: .observed)),
                    run: scan.id, current: scan.scope)
        XCTAssertEqual(scan.notices.count, 3)
        XCTAssertTrue(scan.findings.filter { $0.status == .review }.isEmpty)
    }

    func testVGuardProxyReplacementsAndLostRoutesClearHostnameResult() throws {
        var scan = try report()
        let wifi = VGuardRoute.connected(.wireless, dns: true)
        scan.accept(.route(wifi, .direct), run: scan.id, current: scan.scope)
        XCTAssertTrue(scan.notices.isEmpty)
        scan.accept(.route(wifi, .configured), run: scan.id, current: scan.scope)
        XCTAssertTrue(scan.notices.contains("A proxy appeared for Messenger"))
        scan.accept(.proxyHost(.match, replaced: true), run: scan.id, current: scan.scope)
        XCTAssertTrue(scan.notices.contains("Messenger’s proxy destination changed"))
        XCTAssertTrue(scan.findings.contains { $0.id == "proxyHost" && $0.status == .review })
        scan.accept(.route(.offline, .unknown), run: scan.id, current: scan.scope)
        XCTAssertFalse(scan.findings.contains { $0.id == "proxyHost" })
        XCTAssertFalse(scan.accept(.proxyHost(.match, replaced: true), run: scan.id, current: scan.scope))
        XCTAssertTrue(try report().notices.isEmpty)
    }

    func testVGuardPreviewAndNetworkChangesBoundedToForegroundReport() throws {
        var scan = try report()
        scan.accept(.previews(.hidden), run: scan.id, current: scan.scope)
        XCTAssertTrue(scan.notices.isEmpty)
        scan.accept(.previews(.always), run: scan.id, current: scan.scope)
        XCTAssertTrue(scan.notices.contains("Lock Screen previews now allowed"))
        for value in [true, false, true, false] {
            scan.accept(.route(.connected(.mobile, dns: value), .direct), run: scan.id, current: scan.scope)
        }
        XCTAssertEqual(scan.notices.count, 2)
        scan.dismissNotices()
        XCTAssertTrue(scan.notices.isEmpty)
        XCTAssertTrue(scan.changed)
    }

    @MainActor func testVGuardProxySnapshotHidesEndpointsAndDoesNotFetchScripts() async throws {
        func inspect(_ host: String, nonce: String = "first") -> VGuardPhone.ProxySnapshot {
            VGuardPhone.inspect([[kCFProxyTypeKey as String: kCFProxyTypeHTTPS as String,
                                   kCFProxyHostNameKey as String: host,
                                   kCFProxyPortNumberKey as String: 443]], nonce: nonce, list: nil)
        }
        let first = inspect("local.invalid")
        XCTAssertEqual(first.setting, .configured)
        XCTAssertEqual(first.result, .unavailable)
        XCTAssertEqual(first.token, inspect("LOCAL.INVALID").token)
        XCTAssertNotEqual(first.token, inspect("replacement.invalid").token)
        XCTAssertNotEqual(first.token, inspect("local.invalid", nonce: "other").token)
        XCTAssertEqual(first.token?.count, 64)
        let script = VGuardPhone.inspect([[kCFProxyTypeKey as String: kCFProxyTypeAutoConfigurationURL as String]],
                                         nonce: "one", list: nil)
        XCTAssertEqual(script.setting, .configured)
        XCTAssertEqual(script.result, .unavailable)
        XCTAssertEqual(VGuardPhone.inspect([[:]], nonce: "one", list: nil).setting, .unknown)
    }
}
