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
    var offerReplacement: Any = false
    var rejectCode = false
    var markReplacement = true
    var expireDuringStatus = false
    let vault = ProtectionFixtureVault()

    func build() -> DeviceProtection {
        let protection = DeviceProtection(store: vault, derive: { pin, _ in
            Data(repeating: pin.utf8.first!, count: 32)
        }, cleanUp: {})
        protection.configureAccountActions(account: { self.user }, request: { method, path, data, authenticated in
            let route = String(path.dropFirst("/_synapse/client/vellivex/erasure/".count))
            XCTAssertEqual(method, "POST")
            XCTAssertEqual(path, "/_synapse/client/vellivex/erasure/" + route)
            XCTAssertEqual(authenticated, route != "execute" && route != "replace-v1/status")
            self.calls.append(route)
            let payload = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(data)) as? [String:String])
            let reply: [String: Any]
            switch route {
            case "replace-v1/request":
                XCTAssertEqual(payload, ["email": "fixture@example.test"])
                reply = ["challenge_id": "replacement-only"]
            case "replace-v1/confirm":
                XCTAssertEqual(Set(payload.keys), ["challenge_id", "code", "credential", "consent"])
                XCTAssertEqual(payload["consent"], "retire_profile_keep_email_and_billing_v1")
                XCTAssertEqual(payload["challenge_id"], "replacement-only")
                XCTAssertEqual(payload["code"], "01234567")
                XCTAssertEqual(payload["credential"], self.vault.saved?.credential)
                XCTAssertEqual(self.vault.saved?.submitted, true)
                if self.rejectCode { throw CallFailure.http(403) }
                if self.loseConfirmation { throw ProtectionFailure.operation }
                reply = self.markReplacement ? ["profile_replacement": 1, "state": self.result] : ["state": self.result]
            case "replace-v1/status":
                XCTAssertEqual(Set(payload.keys), ["credential"])
                XCTAssertEqual(payload["credential"], self.vault.saved?.credential)
                if self.offline { throw ProtectionFailure.operation }
                reply = self.markReplacement ? ["profile_replacement": 1, "state": self.result] : ["state": self.result]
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
            case "status":
                if self.expireDuringStatus { self.user = ("fixture", "simulated", false) }
                reply = payload.isEmpty ? ["state": self.status, "replace_profile_v1": self.offerReplacement]
                                        : ["state": self.status]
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
        XCTAssertTrue(vault.saved?.needsPurge == true)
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

    @MainActor func testSameEmailRequiresExplicitCapabilityAndNoEmergencyTicket() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        server.status = "unarmed"
        for unsupported in [false, 1, "true"] as [Any] {
            server.offerReplacement = unsupported
            do { try await server.submit(.replace, on: device); XCTFail("Unconfirmed feature") } catch {}
        }
        server.offerReplacement = true
        server.status = "armed"
        do { try await server.submit(.replace, on: device); XCTFail("Existing emergency grant") } catch {}
        XCTAssertNil(server.vault.saved)
        XCTAssertEqual(server.calls, Array(repeating: "status", count: 4))
        try await server.submit(.enroll, on: device)
        server.status = "unarmed"
        do { try await server.submit(.replace, on: device); XCTFail("Local emergency ticket") } catch {}
        XCTAssertEqual(server.vault.saved?.phase, .armed)
        XCTAssertEqual(server.purges, 0)
        XCTAssertFalse(server.calls.contains("replace-v1/request"))
    }

    @MainActor func testReplacementUsesDistinctConsentAndSurvivesLostResponse() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        server.status = "unarmed"
        server.offerReplacement = true
        try await device.requestAccountCode(.replace, email: "fixture@example.test")
        try await device.authorize(.differentAccount, pin: "123456")
        do { try await device.submitAccountCode(.replace, code: "01234567", confirmed: true); XCTFail() } catch {}
        try await device.authorize(.sameEmail, pin: "123456")
        do { try await device.submitAccountCode(.replace, code: "01234567", confirmed: false); XCTFail() } catch {}
        XCTAssertEqual(server.calls, ["status", "replace-v1/request"])
        server.loseConfirmation = true
        do { try await device.submitAccountCode(.replace, code: "01234567", confirmed: true); XCTFail() } catch {}
        XCTAssertTrue(server.vault.saved?.submitted == true)
        XCTAssertEqual(server.purges, 0)
        server.user = ("other", "different", true)
        await device.resumeAccountActions()
        XCTAssertEqual(server.calls.last, "replace-v1/confirm")
        server.user = ("fixture", "simulated", false)
        let restarted = server.build()
        await restarted.resumeAccountActions()
        XCTAssertEqual(server.purges, 1)
        XCTAssertEqual(server.vault.saved?.phase, .replacingPending)
        XCTAssertEqual(server.vault.saved?.userID, "")
        XCTAssertEqual(restarted.mode, .erasing)
        server.result = "complete"
        await restarted.resumeAccountActions()
        XCTAssertNil(server.vault.saved)
        XCTAssertTrue(restarted.isUnlocked)
        XCTAssertEqual(server.calls, ["status", "replace-v1/request", "replace-v1/confirm", "replace-v1/status",
                                      "replace-v1/status", "replace-v1/status"])
    }

    @MainActor func testReplacementRefusesUnmarkedStatusAndPermitsCorrectionAfterExplicitRefusal() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        server.status = "unarmed"
        server.offerReplacement = true
        server.rejectCode = true
        do { try await server.submit(.replace, on: device); XCTFail() } catch {}
        XCTAssertEqual(server.vault.saved?.submitted, false)
        try device.cancelAccountRequest()
        XCTAssertTrue(device.canSignOut)
        server.rejectCode = false
        server.markReplacement = false
        server.result = "complete"
        do { try await server.submit(.replace, on: device); XCTFail() } catch {}
        await device.resumeAccountActions()
        XCTAssertEqual(server.purges, 0)
        XCTAssertTrue(server.vault.saved?.submitted == true)
        server.markReplacement = true
        await device.resumeAccountActions()
        XCTAssertEqual(server.purges, 1)
        XCTAssertTrue(device.canSignOut)
        XCTAssertFalse(server.calls.contains("execute"))
    }

    @MainActor func testReplacementRechecksEntitlementBeforeIssuingOrConfirmingACode() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        server.status = "unarmed"
        server.offerReplacement = true
        server.expireDuringStatus = true
        do { try await server.submit(.replace, on: device); XCTFail() } catch {}
        XCTAssertEqual(server.calls, ["status"])
        XCTAssertNil(server.vault.saved)
        server.expireDuringStatus = false
        server.user = ("fixture", "simulated", true)
        try await device.requestAccountCode(.replace, email: "fixture@example.test")
        try await device.authorize(.sameEmail, pin: "123456")
        server.user = ("fixture", "simulated", false)
        do { try await device.submitAccountCode(.replace, code: "01234567", confirmed: true); XCTFail() } catch {}
        XCTAssertEqual(server.calls, ["status", "status", "replace-v1/request"])
        XCTAssertFalse(server.vault.saved?.submitted == true)
        XCTAssertEqual(server.purges, 0)
        try device.cancelAccountRequest()
        XCTAssertTrue(device.canSignOut)
    }
    @MainActor func testHoldToReadIsLocalIndependentAndStaysOnAfterExpiry() async throws {
        let name = "test.vellivex." + UUID().uuidString
        let settings = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { settings.removePersistentDomain(forName: name) }
        let remote = ProtectionFixtureRemote()
        let device = remote.build()
        XCTAssertFalse(device.isEnabled)
        try device.setHoldToRead(true, defaults: settings)
        let key = ProtectionReadPreference.key
        remote.user = ("fixture", "simulated", false)
        device.update(active: true, captured: false, hardened: false)
        XCTAssertTrue(settings.bool(forKey: key))
        try device.setHoldToRead(false, defaults: settings)
        XCTAssertThrowsError(try device.setHoldToRead(true, defaults: settings))
        device.update(active: true, captured: false, hardened: true)
        XCTAssertThrowsError(try device.setHoldToRead(true, defaults: settings))
        XCTAssertFalse(settings.bool(forKey: key))
        XCTAssertTrue(remote.calls.isEmpty)
        let visible = ProtectionReadPreference.visible
        XCTAssertTrue(visible(true, false, true, false))
        XCTAssertTrue(visible(false, true, true, false))
        XCTAssertFalse(visible(false, false, true, false))
        XCTAssertFalse(visible(true, true, false, false))
        XCTAssertFalse(visible(true, true, true, true))
    }

    @MainActor func testMaximumForcesHoldToReadWithoutChangingStandardChoice() async throws {
        let name = "test.vellivex." + UUID().uuidString
        let settings = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { settings.removePersistentDomain(forName: name) }
        let key = ProtectionReadPreference.key
        let choices: [Bool?] = [nil, false, true]
        for choice in choices {
            let remote = ProtectionFixtureRemote()
            let device = remote.build()
            try await remote.createPIN(device)
            XCTAssertTrue(device.canEnableHoldToRead)
            settings.removeObject(forKey: key)
            if let choice { try device.setHoldToRead(choice, defaults: settings) }

            device.maximumRequested = { true }
            XCTAssertFalse(device.canEnableHoldToRead)
            XCTAssertTrue(ProtectionReadPreference.required(standard: settings.bool(forKey: key),
                                                            maximum: device.maximumRequested()))
            XCTAssertThrowsError(try device.setHoldToRead(false, defaults: settings))
            XCTAssertThrowsError(try device.setHoldToRead(true, defaults: settings))
            XCTAssertEqual(settings.object(forKey: key) as? Bool, choice)

            remote.user = ("fixture", "simulated", false)
            device.update(active: true, captured: false, hardened: false)
            XCTAssertTrue(ProtectionReadPreference.required(standard: settings.bool(forKey: key),
                                                            maximum: device.maximumRequested()))
            XCTAssertThrowsError(try device.setHoldToRead(false, defaults: settings))
            device.maximumRequested = { false }
            XCTAssertEqual(settings.object(forKey: key) as? Bool, choice)
            XCTAssertEqual(ProtectionReadPreference.required(standard: settings.bool(forKey: key),
                                                             maximum: device.maximumRequested()), choice ?? false)
            XCTAssertTrue(remote.calls.isEmpty)
        }
    }

    func testHoldToReadConcealsTextOnReleaseFocusLossBackgroundOrCapture() {
        let text = "Synthetic message"
        let reveal = ProtectionReadPreference.revealedText
        XCTAssertNil(reveal(text, false, false, false, true, false))
        XCTAssertEqual(reveal(text, true, false, false, true, false), text)
        XCTAssertNil(reveal(text, false, false, false, true, false))
        XCTAssertEqual(reveal(text, false, true, true, true, false), text)
        XCTAssertNil(reveal(text, false, true, false, true, false))
        XCTAssertNil(reveal(text, false, false, true, true, false))
        XCTAssertNil(reveal(text, true, true, true, false, false))
        XCTAssertNil(reveal(text, true, true, true, true, true))
    }

    @MainActor func testHoldToReadCannotChangeDuringCaptureOrInBackground() async throws {
        let name = "test.vellivex." + UUID().uuidString
        let settings = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { settings.removePersistentDomain(forName: name) }
        let remote = ProtectionFixtureRemote()
        let device = remote.build()
        try device.setHoldToRead(true, defaults: settings)
        device.update(active: false, captured: false, hardened: true)
        XCTAssertThrowsError(try device.setHoldToRead(false, defaults: settings))
        device.update(active: true, captured: true, hardened: true)
        XCTAssertThrowsError(try device.setHoldToRead(false, defaults: settings))
        XCTAssertTrue(settings.bool(forKey: ProtectionReadPreference.key))
        XCTAssertTrue(remote.calls.isEmpty)
    }
}

final class VGuardMaximumEmergencyTests: XCTestCase {
    @MainActor func testMaximumAllowsArmedEmergencyButHoldsPendingAccountChanges() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.enable(device)
        let actions = try XCTUnwrap(device.accountActions)
        XCTAssertTrue(actions.allowsEmergency)
        XCTAssertFalse(actions.blocksMaximumActivation)
        server.user = ("fixture", "different", true)
        XCTAssertTrue(actions.blocksMaximumActivation)
        server.user = ("fixture", "simulated", true)
        try await device.requestAccountCode(.revoke, email: "fixture@example.test")
        XCTAssertTrue(actions.blocksMaximumActivation)
        try device.cancelAccountRequest()
        XCTAssertFalse(actions.blocksMaximumActivation)
        XCTAssertTrue(device.emergencyConfigured)
    }

    @MainActor func testMaximumDeniesRemoteStartFreshBeforeAnyRequest() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        device.maximumRequested = { true }
        for action in [ProtectionServerAction.close, .replace] {
            do {
                try await device.requestAccountCode(action, email: "fixture@example.test")
                XCTFail("Started an account replacement")
            } catch { }
        }
        XCTAssertTrue(server.calls.isEmpty)
        XCTAssertNil(server.vault.saved)
        XCTAssertTrue(device.isEnabled)
    }
}

extension ProtectionAccountTests {
    @MainActor func testDecoyNeverOpensAccountOrRunsEmergencyAndRelocksOnCapture() async throws {
        let remote = ProtectionFixtureRemote()
        let device = remote.build()
        try await remote.enable(device)
        let before = remote.calls
        let ticket = remote.vault.saved
        try await device.authorize(.decoy, pin: "123456")
        try await device.apply(.decoy, pin: "246810", confirmation: "246810", confirmed: true)
        XCTAssertTrue(device.decoyConfigured)
        for operation in [ProtectionChange.disable, .removeDecoy, .removeEmergency] {
            do {
                try await device.authorize(operation, pin: "246810")
                XCTFail("Decoy authorised a change")
            } catch { XCTAssertEqual(error as? ProtectionFailure, .denied) }
        }
        device.lock()
        await device.unlock("246810") { XCTFail("Decoy ran erasure") }
        XCTAssertEqual(device.mode, .decoy)
        XCTAssertFalse(device.isUnlocked)
        XCTAssertFalse(device.canSignOut)
        await device.unlock("123456") { XCTFail() }
        await device.resumeAccountActions()
        XCTAssertEqual(device.mode, .decoy)
        device.update(active: true, captured: true, hardened: true)
        XCTAssertEqual(device.mode, .capture)
        device.update(active: true, captured: false, hardened: true)
        device.returnAfterCapture()
        XCTAssertEqual(device.mode, .locked)
        await device.unlock("246810") { XCTFail() }
        XCTAssertEqual(device.mode, .decoy)
        device.update(active: false, captured: false, hardened: true)
        device.update(active: true, captured: false, hardened: true)
        XCTAssertEqual(device.mode, .locked)
        await device.unlock("123456") { XCTFail() }
        XCTAssertTrue(device.isUnlocked)
        XCTAssertTrue(device.emergencyConfigured)
        XCTAssertEqual(remote.calls, before)
        XCTAssertEqual(remote.purges, 0)
        XCTAssertEqual(remote.vault.saved, ticket)
    }

    @MainActor func testDecoyPreservesTheNormalPINRetryLimitAcrossRelaunch() async throws {
        let remote = ProtectionFixtureRemote()
        let device = remote.build()
        try await remote.createPIN(device)
        try await device.authorize(.decoy, pin: "123456")
        try await device.apply(.decoy, pin: "246810", confirmation: "246810", confirmed: true)
        device.lock()
        for _ in 0..<3 { await device.unlock("555555") { XCTFail() } }
        XCTAssertEqual(remote.vault.lock?.failures, 3)
        await device.unlock("246810") { XCTFail() }
        XCTAssertEqual(device.mode, .decoy)
        XCTAssertEqual(remote.vault.lock?.failures, 3)
        let restarted = remote.build()
        await restarted.unlock("555555") { XCTFail() }
        XCTAssertEqual(remote.vault.lock?.failures, 4)
        XCTAssertGreaterThan(restarted.retryAt, 0)
        await restarted.unlock("246810") { XCTFail() }
        XCTAssertEqual(restarted.mode, .locked)
        XCTAssertEqual(remote.vault.lock?.failures, 4)
    }

    @MainActor func testDecoyNeedsStableEntitledOwnerToSetButStillWorksAfterExpiry() async throws {
        let remote = ProtectionFixtureRemote()
        let device = remote.build()
        try await remote.createPIN(device)
        let owner = remote.user
        remote.user = ("fixture", "simulated", false)
        do { try await device.authorize(.decoy, pin: "123456"); XCTFail("Expired access") }
        catch { XCTAssertEqual(error as? ProtectionFailure, .unavailable) }
        for replacement: ProtectionAccount? in [("other", "simulated", true), ("fixture", "other", true),
                                                ("fixture", "simulated", false), nil] {
            remote.user = owner
            try await device.authorize(.decoy, pin: "123456")
            remote.user = replacement
            do {
                try await device.apply(.decoy, pin: "246810", confirmation: "246810", confirmed: true)
                XCTFail("Reused an approval with a different account or expired receipt")
            } catch { XCTAssertEqual(error as? ProtectionFailure, .blocked) }
            XCTAssertFalse(device.decoyConfigured)
        }
        remote.user = owner
        try await device.authorize(.decoy, pin: "123456")
        try await device.apply(.decoy, pin: "246810", confirmation: "246810", confirmed: true)
        remote.user = ("fixture", "simulated", false)
        let restarted = remote.build()
        restarted.update(active: true, captured: false, hardened: false)
        await restarted.unlock("246810") { XCTFail() }
        XCTAssertEqual(restarted.mode, .decoy)
        restarted.lock()
        XCTAssertEqual(restarted.mode, .locked)
        await restarted.unlock("123456") { XCTFail() }
        try await restarted.authorize(.removeDecoy, pin: "123456")
        try await restarted.apply(.removeDecoy, confirmed: true)
        restarted.lock()
        await restarted.unlock("246810") { XCTFail() }
        XCTAssertEqual(restarted.mode, .locked)
        XCTAssertFalse(restarted.decoyConfigured)
        XCTAssertTrue(remote.calls.isEmpty)
    }

    @MainActor func testDecoyMustDifferFromBothPinsAndDisablingAppLockRemovesIt() async throws {
        let remote = ProtectionFixtureRemote()
        let device = remote.build()
        try await remote.enable(device)
        for pin in ["123456", "951753"] {
            try await device.authorize(.decoy, pin: "123456")
            do {
                try await device.apply(.decoy, pin: pin, confirmation: pin, confirmed: true)
                XCTFail("Reused a protected PIN")
            } catch { XCTAssertEqual(error as? ProtectionFailure, .duplicate) }
        }
        try await device.authorize(.decoy, pin: "123456")
        try await device.apply(.decoy, pin: "246810", confirmation: "246810", confirmed: true)
        for change in [ProtectionChange.emergency, .change] {
            try await device.authorize(change, pin: "123456")
            do {
                try await device.apply(change, pin: "246810", confirmation: "246810", confirmed: true)
                XCTFail("Reused the decoy PIN")
            } catch { XCTAssertEqual(error as? ProtectionFailure, .duplicate) }
        }
        try await remote.submit(.revoke, on: device)
        XCTAssertTrue(device.decoyConfigured)
        try await device.authorize(.disable, pin: "123456")
        try await device.apply(.disable, confirmed: true)
        XCTAssertFalse(device.decoyConfigured)
        XCTAssertNil(remote.vault.lock)
    }

    func testLegacyLockAndInvalidDecoyRecords() throws {
        let saved = ProtectionRecord(salt: Data(repeating: 4, count: 32), normal: Data(repeating: 3, count: 32))
        let bytes = try JSONEncoder().encode(saved)
        XCTAssertFalse(String(decoding: bytes, as: UTF8.self).contains("decoy"))
        var record = try JSONDecoder().decode(ProtectionRecord.self, from: bytes).checked()
        XCTAssertNil(record.decoy)
        record.emergency = Data(repeating: 2, count: 32)
        for bad in [Data(), record.normal, try XCTUnwrap(record.emergency)] {
            record.decoy = bad
            XCTAssertThrowsError(try record.checked())
        }
    }
}

final class ProtectionReviewTests: XCTestCase {
    private func scope(_ device: String = "simulated") throws -> VGuardScope {
        let now = vxNow() / 1_000
        return try XCTUnwrap(VGuardScope(account: ("fixture", device, true), visibleUser: "fixture",
            expiry: now + 3_600, now: now, ready: true, foreground: true, unlocked: true, captured: false))
    }

    @MainActor func testReviewRoundTripsKeepChatsLockedUntilExplicitUnlock() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        let grant = try scope()
        XCTAssertFalse(device.beginVGuardReview(grant))
        try await server.createPIN(device)
        XCTAssertFalse(device.beginVGuardReview(try scope("different")))
        XCTAssertTrue(device.beginVGuardReview(grant))
        let id = try XCTUnwrap(device.currentReview?.id)
        for page in VGuardSettingsReview.Page.allCases {
            XCTAssertEqual(device.mode, .locked)
            device.update(active: false, captured: false, hardened: true)
            device.backgrounded()
            XCTAssertEqual(device.mode, .shielded)
            XCTAssertNil(device.currentReview)
            device.update(active: true, captured: false, hardened: true)
            XCTAssertEqual(device.mode, .locked)
            XCTAssertEqual(device.currentReview?.id, id)
            device.markReview(page, id: UUID())
            XCTAssertFalse(device.currentReview?.reviewed.contains(page) == true)
            device.markReview(page, id: id)
            XCTAssertTrue(device.currentReview?.reviewed.contains(page) == true)
        }
        device.finishReview(id: UUID(), returnToVGuard: true)
        XCTAssertEqual(device.currentReview?.id, id)
        device.finishReview(id: id, returnToVGuard: true)
        XCTAssertEqual(device.mode, .locked)
        XCTAssertNil(device.currentReview)
        XCTAssertTrue(device.settingsReview?.reviewed.isEmpty == true)
        await device.unlock("456789") { XCTFail("No erasure") }
        XCTAssertEqual(device.mode, .locked)
        await device.unlock("123456") { XCTFail("No erasure") }
        XCTAssertTrue(device.isUnlocked)
        XCTAssertFalse(device.consumeVGuardReturn(VxMessenger()), "No scan access for another session")
        XCTAssertNil(device.settingsReview)
        XCTAssertTrue(server.calls.isEmpty)
    }

    @MainActor func testReviewClearsOnCaptureLockRevocationAndAccountChanges() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        let grant = try scope()
        for event in 0..<7 {
            server.user = ("fixture", "simulated", true)
            device.update(active: true, captured: false, hardened: true)
            if !device.isUnlocked { await device.unlock("123456") { XCTFail() } }
            XCTAssertTrue(device.beginVGuardReview(grant))
            switch event {
            case 0: device.lock()
            case 1:
                device.update(active: true, captured: true, hardened: true)
                device.update(active: true, captured: false, hardened: true)
                device.returnAfterCapture()
            case 2: server.user = ("other", "simulated", true)
            case 3: server.user = ("fixture", "simulated", false)
            case 4: server.user = ("fixture", "other", true)
            case 5: device.update(active: true, captured: false, hardened: false)
            default: server.user = nil
            }
            device.retireStaleReview()
            XCTAssertNil(device.currentReview)
            XCTAssertNil(device.settingsReview)
            XCTAssertEqual(device.mode, .locked)
        }
        XCTAssertTrue(server.calls.isEmpty)
    }

    @MainActor func testReviewExpiresAfterTenMinutesAndLimitsSystemShortcuts() async throws {
        let grant = try scope()
        let start = ContinuousClock().now
        let review = VGuardSettingsReview(grant: grant, start: start)
        XCTAssertFalse(review.current(at: start.advanced(by: .seconds(-1))))
        XCTAssertTrue(review.current(at: start.advanced(by: .seconds(599))))
        XCTAssertFalse(review.current(at: start.advanced(by: .seconds(600))))
        XCTAssertFalse(grant.allowsReview(account: ("fixture", "simulated", true), now: Int64.max))
        XCTAssertFalse(grant.allowsReview(account: ("fixture", "simulated", true), now: 0))
        let shortcuts = VGuardSettingsReview.Page.allCases.filter { $0.shortcut != nil }
        XCTAssertEqual(shortcuts, [.permissions, .alerts])
    }

    @MainActor func testReviewCannotBypassDecoyOrNormalPINPolicy() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        try await device.authorize(.decoy, pin: "123456")
        try await device.apply(.decoy, pin: "222222", confirmation: "222222", confirmed: true)
        let grant = try scope()
        XCTAssertTrue(device.beginVGuardReview(grant))
        let id = try XCTUnwrap(device.currentReview?.id)
        device.finishReview(id: id, returnToVGuard: true)
        await device.unlock("222222") { XCTFail() }
        XCTAssertEqual(device.mode, .decoy)
        XCTAssertNil(device.settingsReview)
        XCTAssertFalse(device.beginVGuardReview(grant))
        device.lock()
        XCTAssertFalse(device.isUnlocked)
        XCTAssertTrue(server.calls.isEmpty)
    }
}

extension ProtectionAccountTests {
    @MainActor func testKeyboardPreservesOptInAfterExpiryButRequiresSameLiveOwnerToEnable() async throws {
        let remote = ProtectionFixtureRemote()
        let device = remote.build()
        try await remote.createPIN(device)
        let owner = remote.user
        for change in [ProtectionChange.shuffleTyping(true), .shufflePIN(true)] {
            remote.user = ("fixture", "simulated", false)
            do {
                try await device.authorize(change, pin: "123456")
                XCTFail("Expired receipt")
            } catch { XCTAssertEqual(error as? ProtectionFailure, .unavailable) }
            remote.user = owner
            try await device.authorize(change, pin: "123456")
            remote.user = ("fixture", "changed", true)
            do {
                try await device.apply(change, confirmed: true)
                XCTFail("Another device reused the approval")
            } catch { XCTAssertEqual(error as? ProtectionFailure, .blocked) }
            remote.user = owner
            try await device.authorize(change, pin: "123456")
            try await device.apply(change, confirmed: true)
        }
        remote.user = ("fixture", "simulated", false)
        device.update(active: true, captured: false, hardened: false)
        XCTAssertTrue(device.shuffledTextEnabled)
        XCTAssertTrue(device.shuffledPINEnabled)
        let reopened = remote.build()
        reopened.update(active: true, captured: false, hardened: false)
        XCTAssertTrue(reopened.shuffledPINEnabled)
        await reopened.unlock("123456") { XCTFail() }
        XCTAssertTrue(reopened.shuffledTextEnabled)
        for change in [ProtectionChange.shuffleTyping(false), .shufflePIN(false)] {
            try await reopened.authorize(change, pin: "123456")
            try await reopened.apply(change, confirmed: true)
        }
        XCTAssertFalse(reopened.shuffledTextEnabled)
        XCTAssertFalse(reopened.shuffledPINEnabled)
        XCTAssertTrue(remote.calls.isEmpty)
    }

    @MainActor func testScreenshotLocksOpenSessionAndNeverActsOnLockedOrDecoyScreens() async throws {
        let remote = ProtectionFixtureRemote()
        let device = remote.build()
        XCTAssertFalse(device.screenshotTaken())
        try await remote.enable(device)
        try await device.authorize(.decoy, pin: "123456")
        try await device.apply(.decoy, pin: "246810", confirmation: "246810", confirmed: true)
        let before = remote.calls
        let ticket = remote.vault.saved
        try await device.authorize(.removeDecoy, pin: "123456")
        XCTAssertTrue(device.screenshotTaken())
        XCTAssertEqual(device.mode, .capture)
        XCTAssertTrue(device.screenshotNotice)
        XCTAssertFalse(device.screenshotTaken())
        device.update(active: true, captured: true, hardened: true)
        device.returnAfterCapture()
        XCTAssertEqual(device.mode, .capture)
        device.update(active: true, captured: false, hardened: true)
        device.returnAfterCapture()
        XCTAssertFalse(device.screenshotNotice)
        XCTAssertEqual(device.mode, .locked)
        XCTAssertFalse(device.screenshotTaken())
        await device.unlock("246810") { XCTFail() }
        XCTAssertEqual(device.mode, .decoy)
        XCTAssertFalse(device.screenshotTaken())
        XCTAssertEqual(device.mode, .decoy)
        device.lock()
        await device.unlock("123456") { XCTFail() }
        do {
            try await device.apply(.removeDecoy, confirmed: true)
            XCTFail("Approval survived a screenshot")
        } catch { XCTAssertEqual(error as? ProtectionFailure, .blocked) }
        XCTAssertTrue(device.decoyConfigured)
        XCTAssertEqual(before, remote.calls)
        XCTAssertEqual(ticket, remote.vault.saved)
    }
}

extension ProtectionAccountTests {
    @MainActor func testShuffledEmailCodeStillNeedsASeparateNormalPINAndConsent() async throws {
        XCTAssertTrue(ProtectionEmailCode.valid("00123456"))
        for bad in ["", "123456", "1234567", "123456789", "١٢٣٤٥٦٧٨", "1234 567", "1234567\n"] {
            XCTAssertFalse(ProtectionEmailCode.valid(bad))
        }
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        try await device.authorize(.shufflePIN(true), pin: "123456")
        try await device.apply(.shufflePIN(true), confirmed: true)
        XCTAssertTrue(device.shuffledPINEnabled)
        try await device.requestAccountCode(.enroll, email: "fixture@example.test")
        do {
            try await device.submitAccountCode(.enroll, code: "01234567", confirmed: true)
            XCTFail("Email code skipped the normal PIN")
        } catch { XCTAssertEqual(error as? ProtectionFailure, .blocked) }
        try await device.authorize(.emergency, pin: "123456")
        do {
            try await device.submitAccountCode(.enroll, code: "01234567", confirmed: false)
            XCTFail("No explicit consent")
        } catch { XCTAssertEqual(error as? ProtectionFailure, .blocked) }
        XCTAssertEqual(server.calls, ["request"])
        XCTAssertFalse(device.emergencyConfigured)
        try await device.submitAccountCode(.enroll, code: "01234567", confirmed: true)
        XCTAssertEqual(server.calls, ["request", "confirm"])
        XCTAssertTrue(device.shuffledPINEnabled)
        XCTAssertFalse(device.emergencyConfigured)
    }
}

extension ProtectionAccountTests {
    @MainActor func testPrivateChatNeedsTheSameAccountForBothPINAndConfirmation() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        let target = ProtectionTypingScope.direct("private-room")
        XCTAssertNil(device.typingChange(for:target,enabled:true))
        try await server.createPIN(device)
        let requested = try XCTUnwrap(device.typingChange(for:target,enabled:true))
        XCTAssertFalse(requested.id.contains("private-room"))
        try await device.authorize(requested,pin:"123456")
        server.user = ("fixture","other",true)
        do {
            try await device.apply(requested,confirmed:true)
            XCTFail("An approval cannot follow the identity to a different device")
        } catch { XCTAssertEqual(error as? ProtectionFailure,.blocked) }
        XCTAssertFalse(device.protectedTyping(in:target))
        server.user = ("fixture","simulated",true)
        try await device.authorize(requested,pin:"123456")
        try await device.apply(requested,confirmed:true)
        XCTAssertTrue(device.protectedTyping(in:target))
        XCTAssertFalse(device.protectedTyping(in:.group("private-room")))
        XCTAssertFalse(device.protectedTyping(in:.direct("different")))
        let encoded = try JSONEncoder().encode(XCTUnwrap(server.vault.lock))
        XCTAssertFalse(String(decoding:encoded,as:UTF8.self).contains("private-room"))
        server.user = ("another","simulated",true)
        XCTAssertFalse(device.protectedTyping(in:target))
        server.user = nil
        XCTAssertTrue(device.protectedTyping(in:target))
        XCTAssertNil(device.typingChange(for:target,enabled:false))
        XCTAssertTrue(server.calls.isEmpty)
    }

    @MainActor func testPrivateGroupSurvivesExpiryAndCannotOverrideGlobalSettings() async throws {
        let server = ProtectionFixtureRemote()
        let device = server.build()
        try await server.createPIN(device)
        let room = ProtectionTypingScope.group("group-one")
        let protect = try XCTUnwrap(device.typingChange(for:room,enabled:true))
        try await device.authorize(protect,pin:"123456")
        try await device.apply(protect,confirmed:true)
        try await device.authorize(.shuffleTyping(true),pin:"123456")
        try await device.apply(.shuffleTyping(true),confirmed:true)
        XCTAssertNil(device.typingChange(for:room,enabled:false))
        XCTAssertTrue(device.protectedTyping(in:.group("group-two")))
        try await device.authorize(.shuffleTyping(false),pin:"123456")
        try await device.apply(.shuffleTyping(false),confirmed:true)
        server.user = ("fixture","simulated",false)
        let reopened = server.build()
        reopened.update(active:true,captured:false,hardened:false)
        await reopened.unlock("123456") { XCTFail() }
        XCTAssertTrue(reopened.protectedTyping(in:room))
        XCTAssertFalse(reopened.protectedTyping(in:.group("group-two")))
        XCTAssertNil(reopened.typingChange(for:.group("group-two"),enabled:true))
        let restore = try XCTUnwrap(reopened.typingChange(for:room,enabled:false))
        try await reopened.authorize(restore,pin:"123456")
        server.user = ("new-user","simulated",false)
        do {
            try await reopened.apply(restore,confirmed:true)
            XCTFail("Cannot remove another account’s protection")
        } catch { XCTAssertEqual(error as? ProtectionFailure,.blocked) }
        server.user = ("fixture","simulated",false)
        try await reopened.authorize(restore,pin:"123456")
        try await reopened.apply(restore,confirmed:true)
        XCTAssertFalse(reopened.protectedTyping(in:room))
        XCTAssertTrue(server.calls.isEmpty)
    }
}
