// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

private final class ProtectionFixtureVault: ProtectionTicketStoring, ProtectionStoring {
    var saved: ProtectionTicket?
    var lock: ProtectionRecord?
    func readTicket() throws -> ProtectionTicket? { saved }
    func writeTicket(_ next: ProtectionTicket?) throws { saved = next }
    func read() throws -> ProtectionRecord? { lock }
    func save(_ record: ProtectionRecord) throws { lock = record }
    func remove() throws { lock = nil }
}

@MainActor private final class ProtectionFixtureRemote {
    var user: ProtectionAccount? = ("fixture", "simulated", true)
    var calls: [String] = []
    var purges = 0
    var offline = false
    var loseConfirmation = false
    var incomplete = false
    var result = "pending"
    var status = "armed"
    let vault = ProtectionFixtureVault()

    func build() -> DeviceProtection {
        let protection = DeviceProtection(store: vault, derive: { pin, _ in
            Data(repeating: pin.utf8.first!, count: 32)
        }, cleanUp: {})
        protection.configureAccountActions(account: { self.user }, request: { method, path, data, authenticated in
            let route = String(path.split(separator: "/").last ?? "")
            XCTAssertEqual(method, "POST")
            XCTAssertEqual(path, "/_synapse/client/vellivex/erasure/" + route)
            XCTAssertEqual(authenticated, route != "execute")
            self.calls.append(route)
            let payload = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(data)) as? [String:String])
            let reply: [String: String]
            switch route {
            case "request":
                XCTAssertEqual(Set(payload.keys), ["action", "email"])
                reply = ["challenge_id": "fixture-only"]
            case "confirm":
                XCTAssertEqual(payload["challenge_id"], "fixture-only")
                XCTAssertEqual(payload["code"], "01234567")
                XCTAssertEqual(self.vault.saved?.submitted, true)
                if self.loseConfirmation { throw ProtectionFailure.operation }
                switch payload["action"] {
                case "close": reply = ["state": "pending"]
                case "revoke": XCTAssertNil(payload["credential"]); reply = ["state": "unarmed"]
                case "enroll": XCTAssertEqual(payload["credential"]?.count, 43); reply = ["state": "armed"]
                default: throw ProtectionFailure.operation
                }
            case "status": reply = ["state": self.status]
            case "execute":
                XCTAssertEqual(Set(payload.keys), ["credential"])
                XCTAssertEqual(payload["credential"], self.vault.saved?.credential)
                if self.offline { throw ProtectionFailure.operation }
                reply = ["state": self.result]
            default: throw ProtectionFailure.operation
            }
            return try JSONSerialization.data(withJSONObject: reply)
        }, eraseLocal: { try self.purge() }, store: vault)
        protection.update(active: true, captured: false, hardened: true)
        return protection
    }

    func purge() throws {
        XCTAssertEqual(vault.saved?.phase, .local)
        purges += 1
        user = nil
        if incomplete { throw ProtectionFailure.operation }
    }

    func createPIN(_ device: DeviceProtection) async throws {
        try await device.authorize(.create, pin: "")
        try await device.apply(.create, pin: "123456", confirmation: "123456", confirmed: true)
    }

    func submit(_ action: ProtectionServerAction, on device: DeviceProtection) async throws {
        try await device.requestAccountCode(action, email: "fixture@example.test")
        try await device.authorize(action.change, pin: "123456")
        try await device.submitAccountCode(action, code: "01234567", confirmed: true)
    }

    func enable(_ device: DeviceProtection) async throws {
        try await createPIN(device)
        try await submit(.enroll, on: device)
        try await device.authorize(.emergency, pin: "123456")
        try await device.apply(.emergency, pin: "951753", confirmation: "951753", confirmed: true)
    }
}

final class ProtectionAccountTests: XCTestCase {
    @MainActor func testEmergencyCommitsBeforePurgeAndResumesWithoutAuth() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.enable(device)
        XCTAssertFalse(device.canSignOut)
        device.lock()
        server.user = ("fixture", "simulated", false)
        await device.unlock("951753") { XCTFail() }
        XCTAssertEqual(device.mode, .locked)
        server.user = ("fixture", "simulated", true)
        server.offline = true
        await device.unlock("951753") { try server.purge() }
        XCTAssertEqual(server.purges, 1)
        XCTAssertEqual(server.vault.saved?.phase, .pending)
        XCTAssertEqual(server.vault.saved?.userID, "")
        XCTAssertEqual(server.vault.saved?.deviceID, "")
        XCTAssertNil(server.vault.lock)
        XCTAssertEqual(device.mode, .erasing)
        server.offline = false
        let restarted = server.build()
        await restarted.resumeAccountActions()
        XCTAssertEqual(restarted.mode, .erasing)
        server.result = "complete"
        await restarted.resumeAccountActions()
        XCTAssertTrue(restarted.isUnlocked)
        XCTAssertEqual(server.purges, 1)
        XCTAssertNil(server.vault.saved)
        XCTAssertEqual(server.calls, ["request","confirm","execute","execute","execute"])
    }

    @MainActor func testRevocationAfterExpiryDoesNotTriggerErase() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.enable(device)
        server.user = ("fixture", "simulated", false)
        device.update(active: true, captured: false, hardened: false)
        try await server.submit(.revoke, on: device)
        XCTAssertTrue(device.canSignOut)
        XCTAssertFalse(device.emergencyConfigured)
        XCTAssertEqual(server.calls, ["request","confirm","request","confirm"])
        XCTAssertEqual(server.purges, 0)
    }

    @MainActor func testEnrollmentAmbiguityOnlyChecksStatus() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        server.loseConfirmation = true
        do { try await server.submit(.enroll, on: device); XCTFail() } catch {}
        XCTAssertFalse(device.canSignOut)
        await device.resumeAccountActions()
        XCTAssertEqual(server.calls, ["request","confirm","status"])
        XCTAssertEqual(server.vault.saved?.phase, .armed)
        XCTAssertFalse(device.emergencyConfigured)
        XCTAssertEqual(server.purges, 0)
    }

    @MainActor func testCloseRequiresConsentAndNeverReplaysACode() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        try await device.requestAccountCode(.close, email: "fixture@example.test")
        try await device.authorize(.differentAccount, pin: "123456")
        do { try await device.submitAccountCode(.close, code: "01234567", confirmed: false); XCTFail() } catch {}
        XCTAssertEqual(server.calls, ["request"])
        server.loseConfirmation = true
        do { try await device.submitAccountCode(.close, code: "01234567", confirmed: true); XCTFail() } catch {}
        server.user = ("other", "different", true)
        await device.resumeAccountActions()
        XCTAssertEqual(server.purges, 0)
        server.user = ("fixture", "simulated", true)
        server.result = "complete"
        await device.resumeAccountActions()
        XCTAssertEqual(server.purges, 1)
        XCTAssertNil(server.vault.saved)
        XCTAssertTrue(device.isUnlocked)
        XCTAssertEqual(server.calls.filter { $0 == "confirm" }.count, 1)
    }

    @MainActor func testIncompletePurgeRetainsReceiptAndSkipsExecuteUntilFinished() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        server.incomplete = true
        do { try await server.submit(.close, on: device); XCTFail() } catch {}
        XCTAssertEqual(server.calls, ["request","confirm"])
        XCTAssertEqual(server.vault.saved?.phase, .local)
        server.incomplete = false
        server.result = "complete"
        await device.resumeAccountActions()
        XCTAssertEqual(server.calls, ["request","confirm","execute"])
        XCTAssertEqual(server.purges, 2)
        XCTAssertEqual(device.mode, .open)
    }
}
