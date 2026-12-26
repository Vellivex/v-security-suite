// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class VGuardReportTests: XCTestCase {
    private func scope(user: String = "alice", device: String = "phone", signed: Bool = true,
                       now: Int64 = 100, expiry: Int64? = 101) -> VGuardScope? {
        VGuardScope(account: (user, device, signed), visibleUser: user, expiry: expiry, now: now,
                    ready: true, foreground: true, unlocked: true, captured: false)
    }

    private func phone(pin: Bool = true, auth: VGuardAuth = .available,
                       media: VGuardPermission = .denied, history: VGuardHistory = .observed) -> VGuardDevice {
        VGuardDevice(system: "17.1", authentication: auth, pin: pin, microphone: media, camera: media,
                     photos: media, history: history)
    }

    private func scan(_ device: VGuardDevice? = nil) throws -> VGuardReport {
        try XCTUnwrap(VGuardReport.start(scope: scope()) { device ?? self.phone() })
    }

    private func flags(_ report: VGuardReport, _ status: VGuardStatus) -> Set<String> {
        Set(report.findings.filter { $0.status == status }.map { $0.id })
    }

    func testVGuardRequiresCurrentHardenedAndVisibleUnlockedAccountBeforeReading() {
        var probes = 0
        for bits in 0..<256 {
            func enabled(_ n: Int) -> Bool { bits & (1 << n) != 0 }
            let current = VGuardScope(account: enabled(0) ? ("alice", "phone", enabled(1)) : nil,
                                      visibleUser: enabled(2) ? "alice" : "other",
                                      expiry: 101, now: enabled(3) ? 100 : 101, ready: enabled(4),
                                      foreground: enabled(5), unlocked: enabled(6), captured: !enabled(7))
            let report = VGuardReport.start(scope: current) { probes += 1; return self.phone() }
            XCTAssertEqual(report != nil, bits == 255)
        }
        XCTAssertEqual(probes, 1)
        XCTAssertNil(scope(user: ""))
        XCTAssertNil(scope(device: ""))
        XCTAssertNil(scope(expiry: nil))
        XCTAssertNil(scope(now: 0))
        XCTAssertNil(scope(now: 102))
        XCTAssertNil(scope(signed: false))
    }

    func testVGuardIgnoresStaleDeviceAccountRenewalExpiryAndReplacedScan() throws {
        var report = try scan()
        let original = report.findings
        for other in [scope(user: "bob"), scope(device: "other"), scope(expiry: 102),
                      scope(now: 101), scope(signed: false), nil] {
            XCTAssertFalse(report.accept(.previews(.always), run: report.id, current: other))
        }
        XCTAssertFalse(report.accept(.route(.offline, .configured), run: try scan().id, current: scope()))
        XCTAssertEqual(report.findings, original)
        XCTAssertTrue(report.accept(.previews(.always), run: report.id, current: scope()))
        XCTAssertTrue(flags(report, .review).contains("alerts"))
    }

    func testVGuardNoBlanketSafetyResultAndMissingDataIsNeverAPass() throws {
        let report = try scan(phone(auth: .unknown, media: .unknown, history: .unknown))
        XCTAssertEqual(flags(report, .notChecked),
                       ["auth", "keys", "mic", "camera", "photos", "route", "alerts",
                        "updates", "spyware", "management", "wifi", "enclave",
                        "integrity", "threats", "forensics", "privacy", "photoExport", "otherApps", "mobileData"])
        XCTAssertEqual(flags(report, .checked), ["pin", "capture"])
        XCTAssertTrue(VGuardReport.limit.contains("miss spyware"))
        var writing = report
        let access = VGuardAccess(microphone: .denied, camera: .denied, photos: .denied,
                                  history: .unknown, photoExport: .allowed)
        writing.accept(.access(access), run: report.id, current: report.scope)
        XCTAssertTrue(flags(writing, .information).contains("photoExport"))
        XCTAssertTrue(writing.findings.contains { $0.id == "photoExport" && $0.detail.contains("Exports") })
        XCTAssertTrue(writing.findings.contains { $0.id == "photos" && $0.detail.contains("denied") })
        XCTAssertTrue(report.findings.contains { $0.id == "updates" && $0.detail.contains("17.1") })
    }

    func testVGuardReviewOnlyForSpecificSignals() throws {
        var report = try scan(phone(pin: false, auth: .noPasscode, media: .allowed, history: .conflict))
        report.accept(.previews(.always), run: report.id, current: scope())
        report.accept(.route(.connected(.wireless, dns: true), .configured), run: report.id, current: scope())
        XCTAssertEqual(flags(report, .review), ["alerts", "auth", "pin", "proxy", "photos", "keys"])
        XCTAssertTrue(flags(report, .information).isSuperset(of: ["mic", "camera", "route", "dns"]))
        XCTAssertFalse(report.changed)
    }

    func testVGuardNoStaleNetworkResultAfterLosingConnectivity() throws {
        var report = try scan()
        let path = VGuardRoute.connected(.mobile, dns: true)
        report.accept(.route(path, .direct), run: report.id, current: scope())
        report.accept(.route(path, .direct), run: report.id, current: scope())
        XCTAssertFalse(report.changed)
        report.accept(.route(.offline, .configured), run: report.id, current: scope())
        XCTAssertTrue(report.changed)
        XCTAssertTrue(flags(report, .notChecked).contains("route"))
        XCTAssertFalse(report.findings.contains { ["dns", "proxy"].contains($0.id) })
        report.accept(.route(.connected(.wired, dns: false), .unknown), run: report.id, current: scope())
        XCTAssertTrue(flags(report, .notChecked).isSuperset(of: ["dns", "proxy"]))
        XCTAssertTrue(flags(report, .review).isEmpty)
        let fresh = try scan()
        XCTAssertFalse(fresh.changed)
        XCTAssertFalse(fresh.findings.contains { ["dns", "proxy", "change"].contains($0.id) })
    }

    func testVGuardProxyChangeAndNotificationVisibility() throws {
        var report = try scan(phone(media: .selected))
        let path = VGuardRoute.connected(.wireless, dns: true)
        report.accept(.route(path, .direct), run: report.id, current: scope())
        report.accept(.route(path, .configured), run: report.id, current: scope())
        XCTAssertTrue(report.changed)
        for setting in [VGuardPreview.hidden, .off] {
            report.accept(.previews(setting), run: report.id, current: scope())
            XCTAssertTrue(flags(report, .checked).contains("alerts"))
            XCTAssertEqual(flags(report, .review), ["proxy"])
        }
        report.accept(.previews(.unknown), run: report.id, current: scope())
        XCTAssertTrue(flags(report, .notChecked).contains("alerts"))
    }

    func testVGuardNetworkAndPermissionMatrixKeepsLimitsAndStableRowIDs() throws {
        for kind in [VGuardRoute.Kind.wireless, .mobile, .multiple, .wired, .other] {
            for permission in [VGuardPermission.unrequested, .allowed, .denied, .restricted, .selected, .unknown] {
                for proxy in [VGuardProxy.direct, .configured, .unknown] {
                    var report = try scan(phone(media: permission))
                    report.accept(.route(.connected(kind, dns: true), proxy), run: report.id, current: scope())
                    let ids = report.findings.map { $0.id }
                    XCTAssertEqual(Set(ids).count, ids.count)
                    XCTAssertTrue(flags(report, .notChecked).isSuperset(of: ["spyware", "management", "wifi", "updates"]))
                    XCTAssertTrue(report.findings.contains { $0.id == "route" && $0.detail.contains(kind.rawValue) })
                }
            }
        }
    }
}
