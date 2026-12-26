// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class VGuardToolRulesTests: XCTestCase {
    func testVGuardToolRulesMigrateAndRejectInvalidForeignOrDamagedSettings() throws {
        let owner = UUID()
        XCTAssertEqual(try VGuardToolRules.read(nil, account: owner), VGuardToolRules())
        let rules = VGuardToolRules(tools: Set(OnlineTool.allCases), destinations: VGuardToolRules.hosts,
                                    requireCurrent: true)
        let data = try rules.encoded(account: owner)
        XCTAssertLessThanOrEqual(data.count, 1024)
        XCTAssertEqual(try VGuardToolRules.read(data, account: owner), rules)
        XCTAssertThrowsError(try VGuardToolRules.read(data, account: UUID()))
        XCTAssertThrowsError(try VGuardToolRules.read(Data(repeating: 0, count: 1025), account: owner))
        XCTAssertThrowsError(try VGuardToolRules.read(data.dropLast(), account: owner))
        XCTAssertThrowsError(try VGuardToolRules(destinations: ["www.vellivex.com.invalid"]).encoded(account: owner))
        let record = String(decoding: data, as: UTF8.self)
        for (from, to) in [("\"version\":1", "\"version\":2"), ("VMail", "VUnknown"),
                           ("VMail", "VMail\",\"VMail"), ("vellivex.com", "unknown.invalid"),
                           ("\"account\":", "\"unreviewed\":true,\"account\":")] {
            let altered = record.replacingOccurrences(of: from, with: to)
            XCTAssertNotEqual(record, altered)
            XCTAssertThrowsError(try VGuardToolRules.read(Data(altered.utf8), account: owner))
        }
    }

    func testVGuardEveryToolAndDestinationSelectionIncludingSharedHosts() {
        let tools = OnlineTool.allCases
        let hosts = VGuardToolRules.hosts.sorted()
        XCTAssertEqual(tools.count, 7)
        XCTAssertEqual(hosts.count, 8)
        for mask in 0..<(1 << tools.count) {
            let chosen = Set(tools.indices.filter { mask & (1 << $0) != 0 }.map { tools[$0] })
            let rules = VGuardToolRules(tools: chosen)
            for tool in tools {
                XCTAssertEqual(rules.hold(tool, fresh: true) { _ in .absent }, chosen.contains(tool) ? .selected : nil)
            }
        }
        for mask in 0..<(1 << hosts.count) {
            let blocked = Set(hosts.indices.filter { mask & (1 << $0) != 0 }.map { hosts[$0] })
            let rules = VGuardToolRules(destinations: blocked)
            for tool in tools {
                let expected = blocked.contains(tool.host) || blocked.contains("call.vellivex.com") ||
                    blocked.contains("messenger.vellivex.com") ||
                    (tool == .mail && blocked.contains("challenges.cloudflare.com"))
                let hold = rules.hold(tool, fresh: true) { _ in .absent }
                XCTAssertEqual(hold != nil, expected)
            }
        }
    }

    func testVGuardWebResourcesLoginRedirectAndNativeApprovalUseReviewedHosts() throws {
        for tool in OnlineTool.allCases {
            let names = tool.guardHosts
            XCTAssertTrue(names.contains(VxHTTP.host))
            XCTAssertTrue(names.contains(OnlineTool.broker))
            XCTAssertTrue(names.contains(try XCTUnwrap(URL(string: tool.entry)?.host)))
            XCTAssertEqual(names.contains(OnlineTool.challenge), tool == .mail)
            // A new WebKit exception must not silently widen this policy.
            for pattern in tool.allowedResources {
                let covered = names.contains { host in
                    let root = "^https://" + host.replacingOccurrences(of: ".", with: "[.]")
                    return pattern.hasPrefix(root + "(:443)?/") || pattern.hasPrefix(root + "/")
                }
                XCTAssertTrue(covered, pattern)
            }
            for url in ["https://" + OnlineTool.broker + "/access", tool.entry,
                        "https://" + tool.host + "/__access/return"] {
                let parsed = try XCTUnwrap(URL(string: url))
                XCTAssertTrue(tool.permits(parsed, main: true))
                XCTAssertTrue(names.contains(try XCTUnwrap(parsed.host)))
            }
        }
    }

    func testVGuardIndicatorAndUnavailableResultsCloseEveryAffectedTool() {
        for tool in OnlineTool.allCases {
            let rules = VGuardToolRules()
            for name in tool.guardHosts {
                let hold = rules.hold(tool, fresh: false) { $0 == name ? .match : .absent }
                XCTAssertEqual(hold, .indicator(name))
                for error in [VGuardCatalogue.Finding.invalid, .unavailable] {
                    XCTAssertEqual(rules.hold(tool, fresh: true) { $0 == name ? error : .absent }, .unavailable)
                }
                let selected = VGuardToolRules(tools: [tool], destinations: [name], requireCurrent: true)
                XCTAssertEqual(selected.hold(tool, fresh: false) { _ in XCTFail("Read after explicit block"); return .absent },
                               .selected)
            }
            XCTAssertNil(rules.hold(tool, fresh: false) { _ in .absent })
            XCTAssertEqual(VGuardToolRules(requireCurrent: true).hold(tool, fresh: false) { _ in .absent }, .expired)
        }
    }

    private func list() throws -> VGuardCatalogue {
        let data = try XCTUnwrap(VGuardUpdates.bundled())
        let now = try XCTUnwrap(VGuardCatalogue.Rows.day("2026-12-25"))
        return try XCTUnwrap(VGuardCatalogue.verify(data, at: now))
    }

    func testVGuardSignedBundleAllowsDefaultRoutesAndHonoursBlockBeforeLaunch() throws {
        let list = try list()
        let account = UUID()
        let initial = try VGuardToolProfile(account: account, saved: nil)
        for tool in OnlineTool.allCases {
            for date in [list.issued, list.expires.addingTimeInterval(-1), list.expires] {
                XCTAssertNotNil(VGuardToolPass(tool: tool, profile: initial, list: list, at: date))
            }
            XCTAssertNil(VGuardToolPass(tool: tool, profile: initial, list: nil, at: list.issued))
            XCTAssertNil(VGuardToolPass(tool: tool, profile: initial, list: list, at: list.issued.addingTimeInterval(-1)))
            for host in tool.guardHosts {
                let blocked = try VGuardToolRules(destinations: [host]).encoded(account: account)
                let profile = try VGuardToolProfile(account: account, saved: blocked)
                XCTAssertNil(VGuardToolPass(tool: tool, profile: profile, list: list, at: list.issued))
            }
        }
    }

    func testVGuardRunningToolPassDoesNotSurviveRevisionAccountOrRequiredListExpiry() throws {
        let list = try list()
        let account = UUID()
        let saved = try VGuardToolRules(requireCurrent: true).encoded(account: account)
        let profile = try VGuardToolProfile(account: account, saved: saved)
        let pass = try XCTUnwrap(VGuardToolPass(tool: .mail, profile: profile, list: list, at: list.issued))
        XCTAssertNil(VGuardToolPass(tool: .mail, profile: profile, list: list, at: list.expires))
        XCTAssertTrue(pass.valid(for: .mail, account: account, saved: saved, now: list.issued))
        XCTAssertFalse(pass.valid(for: .number, account: account, saved: saved, now: list.issued))
        XCTAssertFalse(pass.valid(for: .mail, account: UUID(), saved: saved, now: list.issued))
        XCTAssertFalse(pass.valid(for: .mail, account: account, saved: nil, now: list.issued))
        let changed = try VGuardToolRules(tools: [.mail]).encoded(account: account)
        XCTAssertFalse(pass.valid(for: .mail, account: account, saved: changed, now: list.issued))
        XCTAssertFalse(pass.valid(for: .mail, account: account, saved: saved, now: list.expires))
        XCTAssertFalse(pass.valid(for: .mail, account: account, saved: saved, now: list.issued.addingTimeInterval(-1)))
    }
}

final class VGuardToolSessionTests: XCTestCase {
    func testVGuardToolSettingsMigrateWithDeviceSessionWithoutChangingMaximum() throws {
        // Decode a synthetic older account without reading or writing the real Keychain.
        let owner = UUID()
        let key = Data(repeating: 7, count: 32).base64EncodedString()
        let object: [String: Any] = [
            "id": owner.uuidString, "userID": "demo", "deviceID": "phone", "token": "fixture",
            "matrixKey": key, "storageKey": key, "start": 1, "recoveryConfirmed": true,
            "conflict": false, "maximumProtection": true
        ]
        let data = try JSONSerialization.data(withJSONObject: object)
        var session = try JSONDecoder().decode(VxSession.self, from: data)
        XCTAssertNil(session.vguardToolRules)
        let selected = VGuardToolRules(tools: [.number], destinations: [OnlineTool.challenge], requireCurrent: true)
        session.vguardToolRules = try selected.encoded(account: session.id)
        let copy = try JSONDecoder().decode(VxSession.self, from: JSONEncoder().encode(session))
        XCTAssertEqual(copy.maximumProtection, true)
        XCTAssertEqual(copy.id, owner)
        XCTAssertEqual(try VGuardToolRules.read(copy.vguardToolRules, account: owner), selected)
        XCTAssertThrowsError(try VGuardToolRules.read(copy.vguardToolRules, account: UUID()))
    }

    @MainActor func testVGuardUnstartedSessionCannotReadWriteOrOpenOnlineTool() async throws {
        let model = VxMessenger()
        let protection = DeviceProtection()
        let grant = try XCTUnwrap(VGuardScope(account: ("demo", "phone", true), visibleUser: "demo", expiry: 2,
                                               now: 1, ready: true, foreground: true, unlocked: true, captured: false))
        let profile = try VGuardToolProfile(account: UUID(), saved: nil)
        XCTAssertThrowsError(try model.vguardToolProfile(grant, protection: protection))
        XCTAssertThrowsError(try model.saveVGuardTools(VGuardToolRules(tools: [.mail]), replacing: profile,
                                                       expected: grant, protection: protection))
        let now = try XCTUnwrap(VGuardCatalogue.Rows.day("2026-12-25"))
        let list = try VGuardCatalogue.verify(XCTUnwrap(VGuardUpdates.bundled()), at: now)
        let pass = try XCTUnwrap(VGuardToolPass(tool: .mail, profile: profile, list: list, at: now))
        XCTAssertFalse(model.permitsTool(.mail, pass: pass, protection: protection))
        let browser = ToolBrowser()
        await browser.start(pass, allowMic: true) { model.permitsTool(.mail, pass: pass, protection: protection) }
        XCTAssertNil(browser.view)
        XCTAssertFalse(browser.loading)
        XCTAssertNil(browser.offer)
        XCTAssertFalse(browser.signingIn)
        XCTAssertTrue(browser.origin.isEmpty)
    }
}
