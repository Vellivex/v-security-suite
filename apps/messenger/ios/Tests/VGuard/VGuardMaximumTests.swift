// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class VGuardMaximumTests: XCTestCase {
    private func scope(_ user: String = "local", device: String = "test", expiry: Int64 = 101) throws -> VGuardScope {
        try XCTUnwrap(VGuardScope(account: (user, device, true), visibleUser: user, expiry: expiry, now: 100,
                                  ready: true, foreground: true, unlocked: true, captured: false))
    }

    private let wifi = VGuardRoute.connected(.wireless, dns: true)

    func testMaximumRequiresGrantPINNoConflictIdleAndNoAccountChange() throws {
        let grant = try scope()
        for bits in 0..<32 {
            let ok = VGuardMaximum.mayEnable(scope: bits & 1 == 0 ? grant : nil, expected: grant,
                pin: bits & 2 == 0, conflict: bits & 4 != 0, idle: bits & 8 == 0, replacement: bits & 16 != 0)
            XCTAssertEqual(ok, bits == 0)
        }
        XCTAssertFalse(VGuardMaximum.mayEnable(scope: nil, expected: nil, pin: true,
                                              conflict: false, idle: true, replacement: false))
        XCTAssertFalse(VGuardMaximum.mayEnable(scope: grant, expected: try scope(device: "new"), pin: true,
                                              conflict: false, idle: true, replacement: false))
    }

    func testMaximumRequiresComparedTrustedDirectChatForTextAndCalls() {
        for mode in [VGuardMaximum.Status.checking, .unavailable, .unknown, .offline, .dns, .proxy, .stale, .checkingDevice, .otherDevice, .deviceUnavailable, .text] {
            for action in VGuardMaximum.Action.allCases {
                for bits in 0..<8 {
                    let allowed = VGuardMaximum.allows(action, mode: mode, previouslyCompared: bits & 1 == 0,
                                                      trustedRoom: bits & 2 == 0, conflict: bits & 4 != 0)
                    XCTAssertEqual(allowed, mode == .text && (action == .text || action == .call) && bits == 0)
                }
                XCTAssertTrue(VGuardMaximum.allows(action, mode: .standard, previouslyCompared: false,
                                                   trustedRoom: false, conflict: false))
            }
        }
    }

    func testMaximumRejectsStaleSessionDeviceRenewalAndLateCallbacks() throws {
        let grant = try scope()
        var check = VGuardMaximum(grant: grant)
        XCTAssertEqual(check.routeStatus(scope: grant, time: 10), .checking)
        check.update(path: wifi, proxy: .direct, time: 10, run: UUID(), scope: grant)
        XCTAssertEqual(check.routeStatus(scope: grant, time: 10), .checking)
        let foreign: [VGuardScope?] = [nil, try scope("other"), try scope(device: "new"), try scope(expiry: 102)]
        for changed in foreign {
            check.update(path: wifi, proxy: .direct, time: 10, run: check.run, scope: changed)
            XCTAssertEqual(check.routeStatus(scope: grant, time: 10), .checking)
            XCTAssertEqual(check.routeStatus(scope: changed, time: 10), .unavailable)
        }
        check.update(path: wifi, proxy: .direct, time: 10, run: check.run, scope: grant)
        for changed in foreign { XCTAssertEqual(check.routeStatus(scope: changed, time: 10), .unavailable) }
    }

    func testMaximumBlocksUnknownDNSProxyAndOffline() throws {
        let grant = try scope()
        let cases: [(VGuardRoute, VGuardProxy, VGuardMaximum.Status)] = [
            (.unknown, .direct, .unknown), (.offline, .unknown, .offline),
            (.connected(.wired, dns: false), .direct, .dns), (wifi, .configured, .proxy),
            (wifi, .unknown, .unknown), (wifi, .direct, .text)
        ]
        var check = VGuardMaximum(grant: grant)
        for (path, proxy, expected) in cases {
            check.update(path: path, proxy: proxy, time: 10, run: check.run, scope: grant)
            XCTAssertEqual(check.routeStatus(scope: grant, time: 10), expected)
        }
    }

    func testMaximumStaleOrInvalidMonotonicSamplesHoldText() throws {
        let grant = try scope()
        var check = VGuardMaximum(grant: grant)
        for now in [Double.nan, .infinity, -1] {
            check.update(path: wifi, proxy: .direct, time: now, run: check.run, scope: grant)
            XCTAssertEqual(check.routeStatus(scope: grant, time: 10), .checking)
        }
        check.update(path: wifi, proxy: .direct, time: 10, run: check.run, scope: grant)
        XCTAssertEqual(check.routeStatus(scope: grant, time: 28), .text)
        for now in [Double.nan, .infinity, 9, 28.001] {
            XCTAssertEqual(check.routeStatus(scope: grant, time: now), .stale)
        }
    }

    func testMaximumInvalidSampleRevokesPreviousPermissionUntilFreshReading() throws {
        let grant = try scope()
        for badTime in [Double.nan, .infinity, -Double.infinity, -1, 9] {
            var check = VGuardMaximum(grant: grant)
            let run = check.run
            check.update(path: wifi, proxy: .direct, time: 10, run: run, scope: grant)
            XCTAssertEqual(check.routeStatus(scope: grant, time: 11), .text)
            XCTAssertFalse(check.update(path: wifi, proxy: .direct, time: badTime, run: UUID(), scope: grant))
            XCTAssertEqual(check.routeStatus(scope: grant, time: 11), .text)
            XCTAssertTrue(check.update(path: wifi, proxy: .direct, time: badTime, run: run, scope: grant))
            XCTAssertEqual(check.routeStatus(scope: grant, time: 11), .checking)
            check.update(path: wifi, proxy: .direct, time: 9.5, run: run, scope: grant)
            XCTAssertEqual(check.routeStatus(scope: grant, time: 11), .checking)
            check.update(path: wifi, proxy: .direct, time: 12, run: run, scope: grant)
            XCTAssertEqual(check.routeStatus(scope: grant, time: 12), .text)
        }
    }

    func testMaximumDetectsInterfaceProxyAndSamplingBreaks() throws {
        let grant = try scope()
        var check = VGuardMaximum(grant: grant)
        let run = check.run
        XCTAssertFalse(check.update(path: wifi, proxy: .direct, time: 10, run: run, scope: grant))
        XCTAssertFalse(check.update(path: wifi, proxy: .direct, time: 20, run: run, scope: grant))
        XCTAssertTrue(check.update(path: wifi, proxy: .direct, time: 50, run: run, scope: grant))
        XCTAssertTrue(check.update(path: wifi, proxy: .configured, time: 51, run: run, scope: grant))
        XCTAssertTrue(check.update(path: wifi, proxy: .direct, time: 52, run: run, scope: grant))
        XCTAssertTrue(check.update(path: .connected(.mobile, dns: true), proxy: .direct, time: 53, run: run, scope: grant))
        XCTAssertTrue(check.update(path: .offline, proxy: .unknown, time: 54, run: run, scope: grant))
        XCTAssertTrue(check.update(path: wifi, proxy: .direct, time: 55, run: run, scope: grant))
        XCTAssertEqual(check.routeStatus(scope: grant, time: 55), .text)
    }

    func testMaximumOnlyShowsBoundedPlainText() {
        XCTAssertFalse(VGuardMaximum.canDisplay(""))
        XCTAssertTrue(VGuardMaximum.canDisplay(String(repeating: "a", count: 4096)))
        XCTAssertFalse(VGuardMaximum.canDisplay(String(repeating: "a", count: 4097)))
        XCTAssertFalse(VGuardMaximum.canDisplay(String(repeating: "🔒", count: 1025)))
    }
}
