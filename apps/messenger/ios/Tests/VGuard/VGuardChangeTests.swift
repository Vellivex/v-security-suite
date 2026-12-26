// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class VGuardChangeTests: XCTestCase {
    private func scan(_ location: VGuardLocation = .denied) throws -> VGuardReport {
        let scope = VGuardScope(account: ("demo", "phone", true), visibleUser: "demo", expiry: 2,
                                now: 1, ready: true, foreground: true, unlocked: true, captured: false)
        return try XCTUnwrap(VGuardReport.start(scope: scope) {
            VGuardDevice(system: "18", authentication: .available, pin: true,
                         microphone: .denied, camera: .denied, photos: .selected,
                         history: .observed, location: location)
        })
    }

    private func access(_ location: VGuardLocation) -> VGuardEvent {
        .access(VGuardAccess(microphone: .denied, camera: .denied, photos: .selected,
                             history: .observed, location: location))
    }

    func testVGuardLocationPermissionAndAccuracyReviewWithoutPositionData() throws {
        let states: [(VGuardLocation, VGuardStatus)] = [
            (.allowed(precise: true, always: true), .review),
            (.allowed(precise: false, always: true), .review),
            (.allowed(precise: true, always: false), .review),
            (.allowed(precise: false, always: false), .information),
            (.denied, .information), (.restricted, .information), (.unrequested, .information),
            (.unknown, .notChecked)
        ]
        for (level, status) in states {
            let report = try scan(level)
            let finding = try XCTUnwrap(report.findings.first { $0.id == "location" })
            XCTAssertEqual(finding.status, status)
            XCTAssertTrue(report.changes.isEmpty)
            if case .allowed(let precise, let always) = level {
                XCTAssertTrue(finding.detail.contains(precise ? "Precise" : "Approximate"))
                XCTAssertTrue(finding.detail.contains(always ? "Always" : "While Using"))
            }
        }
    }

    func testVGuardFiveSecondScanKeepsLocationReversalsAfterBannerDismissal() throws {
        XCTAssertEqual(VGuardReport.sampleSeconds, 5)
        var report = try scan()
        let low = access(.allowed(precise: false, always: false))
        let high = access(.allowed(precise: true, always: false))
        let background = access(.allowed(precise: false, always: true))
        for event in [low, low, high, background, low, access(.denied), low] {
            XCTAssertTrue(report.accept(event, run: report.id, current: report.scope))
        }
        XCTAssertEqual(report.changes.map(\.status), [.review, .information, .information, .review, .review, .review])
        XCTAssertEqual(Set(report.changes.map(\.id)).count, 6)
        XCTAssertEqual(report.notices.count, 2)
        report.dismissNotices()
        XCTAssertTrue(report.notices.isEmpty)
        XCTAssertEqual(report.changes.count, 6)
        report.clearChanges()
        XCTAssertTrue(report.changes.isEmpty)
        XCTAssertEqual(report.omitted, 0)
        XCTAssertTrue(report.findings.contains { $0.id == "location" && $0.detail.contains("Approximate") })
    }

    func testVGuardTwelveEventHistoryPrioritisesWarningsThenGapsAndCountsOmissions() throws {
        XCTAssertEqual(VGuardReport.historyLimit, 12)
        var report = try scan()
        let path = VGuardRoute.connected(.wireless, dns: true)
        report.accept(.route(path, .direct), run: report.id, current: report.scope)
        report.accept(access(.allowed(precise: true, always: false)), run: report.id, current: report.scope)
        report.accept(access(.unknown), run: report.id, current: report.scope)
        for index in 0..<27 {
            let path = VGuardRoute.connected(.wireless, dns: index % 2 != 0)
            report.accept(.route(path, .direct), run: report.id, current: report.scope)
        }
        XCTAssertEqual(report.changes.count, 12)
        XCTAssertEqual(report.omitted, 17)
        XCTAssertEqual(report.changes.suffix(2).map(\.status), [.notChecked, .review])
        for _ in 0..<11 {
            report.accept(access(.denied), run: report.id, current: report.scope)
            report.accept(access(.allowed(precise: true, always: false)), run: report.id, current: report.scope)
        }
        XCTAssertEqual(report.changes.count, 12)
        XCTAssertTrue(report.changes.allSatisfy { $0.status == .review })
        let oldest = report.changes.last?.id
        report.accept(.route(path, .configured), run: report.id, current: report.scope)
        XCTAssertFalse(report.changes.contains { $0.id == oldest })
        XCTAssertTrue(report.changes.first?.message.contains("proxy") == true)
        report.clearChanges()
        XCTAssertEqual(report.omitted, 0)
        XCTAssertTrue(report.notices.isEmpty)
    }

    func testVGuardUnknownLocationAndReplacedScanNeverGenerateFalseGrantAlerts() throws {
        var report = try scan(.unknown)
        let event = access(.allowed(precise: true, always: true))
        XCTAssertFalse(report.accept(event, run: UUID(), current: report.scope))
        XCTAssertFalse(report.accept(event, run: report.id, current: nil))
        XCTAssertTrue(report.changes.isEmpty)
        XCTAssertTrue(report.accept(event, run: report.id, current: report.scope))
        XCTAssertTrue(report.changes.isEmpty)
        XCTAssertTrue(report.findings.contains { $0.id == "location" && $0.status == .review })
        report.accept(access(.unknown), run: report.id, current: report.scope)
        XCTAssertEqual(report.changes.first?.status, .notChecked)
        XCTAssertTrue(try scan().changes.isEmpty)
    }

    func testVGuardLossOfPhoneAndMessengerLocksSupersedesEarlierChecks() throws {
        var report = try scan()
        func event(_ auth: VGuardAuth, _ pin: Bool) -> VGuardEvent {
            .access(VGuardAccess(microphone: .denied, camera: .denied, photos: .selected,
                                 history: .observed, authentication: auth, pin: pin))
        }
        let loss = event(.noPasscode, false)
        XCTAssertFalse(report.accept(loss, run: UUID(), current: report.scope))
        XCTAssertTrue(report.changes.isEmpty)
        for _ in 0..<2 { report.accept(loss, run: report.id, current: report.scope) }
        XCTAssertEqual(report.changes.map(\.status), [.review, .review])
        XCTAssertEqual(Set(report.findings.filter { $0.status == .review }.map(\.id)), ["auth", "pin"])
        report.accept(event(.unknown, false), run: report.id, current: report.scope)
        XCTAssertEqual(report.changes.first?.status, .notChecked)
        XCTAssertTrue(report.findings.contains { $0.id == "auth" && $0.status == .notChecked })
        report.accept(event(.available, true), run: report.id, current: report.scope)
        XCTAssertEqual(report.changes.count, 5)
        XCTAssertTrue(report.findings.filter { $0.status == .review }.isEmpty)
        XCTAssertEqual(report.changes.suffix(2).map(\.status), [.review, .review])
    }
}
