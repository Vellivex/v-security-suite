// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

private final class ProtectionTestStore: ProtectionStoring {
    var item: ProtectionRecord?
    var broken = false
    func read() throws -> ProtectionRecord? {
        if broken { throw ProtectionFailure.storage }
        return item
    }
    func save(_ record: ProtectionRecord) throws {
        if broken { throw ProtectionFailure.storage }
        item = record
    }
    func remove() throws { item = nil }
}

final class DeviceProtectionTests: XCTestCase {
    @MainActor private func fixture(_ store: ProtectionTestStore,
                                    time: @escaping () -> TimeInterval = { 2_000 }) -> DeviceProtection {
        let device = DeviceProtection(store: store, derive: { pin, _ in
            Data(repeating: pin.utf8.first!, count: 32)
        }, time: time, cleanUp: {})
        device.update(active: true, captured: false, hardened: true)
        return device
    }

    @MainActor private func setup(_ device: DeviceProtection) async throws {
        try await device.authorize(.create, pin: "")
        try await device.apply(.create, pin: "123456", confirmation: "123456", confirmed: true)
        try await device.authorize(.emergency, pin: "123456")
        try await device.apply(.emergency, pin: "987654", confirmation: "987654", confirmed: true)
    }

    @MainActor func testCaptureRequiresExplicitReturnAndNormalPIN() async throws {
        let device = fixture(ProtectionTestStore())
        try await setup(device)
        XCTAssertTrue(device.isUnlocked)
        XCTAssertTrue(device.update(active: true, captured: true, hardened: true))
        XCTAssertFalse(device.update(active: true, captured: true, hardened: true))
        device.returnAfterCapture()
        XCTAssertEqual(device.mode, .capture)
        device.update(active: true, captured: false, hardened: true)
        XCTAssertEqual(device.mode, .capture)
        device.returnAfterCapture()
        XCTAssertEqual(device.mode, .locked)
        await device.unlock("123456") { XCTFail() }
        XCTAssertTrue(device.isUnlocked)
        device.update(active: false, captured: false, hardened: true)
        XCTAssertEqual(device.mode, .shielded)
        device.update(active: true, captured: false, hardened: true)
        XCTAssertEqual(device.mode, .locked)
    }

    @MainActor func testEmergencyOnlyAtLockWithHardenedAndPersistsFailure() async throws {
        let store = ProtectionTestStore()
        let device = fixture(store)
        try await setup(device)
        do {
            try await device.authorize(.disable, pin: "987654")
            XCTFail("Emergency must never authorize settings")
        } catch { XCTAssertEqual(error as? ProtectionFailure, .denied) }
        device.lock()
        device.update(active: true, captured: false, hardened: false)
        await device.unlock("987654") { XCTFail("Expired access must not erase") }
        XCTAssertEqual(device.mode, .locked)
        device.update(active: true, captured: false, hardened: true)
        var attempts = 0
        await device.unlock("987654") {
            attempts += 1
            XCTAssertEqual(store.item?.removing, true)
            throw ProtectionFailure.operation
        }
        XCTAssertEqual(device.mode, .erasing)
        let restarted = fixture(store)
        XCTAssertEqual(restarted.mode, .erasing)
        await restarted.unlock("123456") { XCTFail() }
        XCTAssertFalse(restarted.isUnlocked)
        await restarted.retryRemoval { attempts += 1 }
        XCTAssertNil(store.item)
        XCTAssertEqual(attempts, 2)
        XCTAssertTrue(restarted.isUnlocked)
    }

    @MainActor func testLockoutSurvivesRestartAndUnreadableKeychainStaysClosed() async throws {
        var now = 3_000.0
        let store = ProtectionTestStore()
        let first = fixture(store, time: { now })
        try await setup(first)
        first.lock()
        for _ in 0..<4 { await first.unlock("777777") { XCTFail() } }
        let device = fixture(store, time: { now })
        await device.unlock("123456") { XCTFail() }
        XCTAssertFalse(device.isUnlocked)
        now += 6
        await device.unlock("123456") { XCTFail() }
        XCTAssertTrue(device.isUnlocked)
        store.broken = true
        device.reload()
        XCTAssertEqual(device.mode, .unavailable)
        store.broken = false
        device.reload()
        XCTAssertEqual(device.mode, .locked)
    }

    @MainActor func testReplacementNeedsNamedAuthorizationAndConfirmation() async throws {
        let device = fixture(ProtectionTestStore())
        try await setup(device)
        try await device.authorize(.sameEmail, pin: "123456")
        do {
            try await device.apply(.differentAccount, confirmed: true) { XCTFail() }
            XCTFail("Wrong replacement option")
        } catch { XCTAssertEqual(error as? ProtectionFailure, .blocked) }
        do {
            try await device.apply(.sameEmail, confirmed: false) { XCTFail() }
            XCTFail("Missing confirmation")
        } catch { XCTAssertEqual(error as? ProtectionFailure, .blocked) }
        try await device.authorize(.sameEmail, pin: "123456")
        device.update(active: true, captured: false, hardened: false)
        do {
            try await device.apply(.sameEmail, confirmed: true) { XCTFail() }
            XCTFail("Expired permission")
        } catch { XCTAssertEqual(error as? ProtectionFailure, .blocked) }
        device.update(active: true, captured: false, hardened: true)
        try await device.authorize(.differentAccount, pin: "123456")
        var replaced = false
        try await device.apply(.differentAccount, confirmed: true) { replaced = true }
        XCTAssertTrue(replaced)
        XCTAssertEqual(device.mode, .locked)
        XCTAssertFalse(device.emergencyConfigured)
    }

    func testPINAndShuffleBounds() throws {
        for value in ["", "1", "12345", "٠١٢٣٤٥", "12345 ", "1234567891234"] {
            XCTAssertFalse(ProtectionRecord.valid(value))
        }
        XCTAssertTrue(ProtectionRecord.valid("000001"))
        for keys in [ProtectionKeyLayout.letters, ProtectionKeyLayout.digits, ProtectionKeyLayout.symbols] {
            let next = ProtectionKeyLayout.shuffle(keys, after: keys)
            XCTAssertEqual(Set(next), Set(keys))
            XCTAssertEqual(next.count, keys.count)
            XCTAssertNotEqual(next, keys)
        }
        XCTAssertThrowsError(try ProtectionRecord(salt: Data(), normal: Data()).checked())
    }
}

private final class MockBiometricAccess: ProtectionBiometricStoring {
    var available = true
    var tag: UUID?
    var readCount = 0
    var cancelled = false
    var accept = true
    var duringPrompt: (@MainActor () -> Void)?
    func enrol(_ tag: UUID) throws {
        guard available else { throw ProtectionFailure.biometry }
        XCTAssertNil(self.tag)
        self.tag = tag
    }
    @MainActor func read(_ tag: UUID) async -> Bool {
        readCount += 1
        XCTAssertEqual(self.tag,tag)
        duringPrompt?()
        // A late success must never override locking, capture or a stale grant.
        return accept
    }
    func remove(_ tag: UUID) {
        XCTAssertEqual(self.tag,tag)
        self.tag = nil
    }
    @MainActor func cancel() { cancelled = true }
}

extension DeviceProtectionTests {
    @MainActor private func withBiometry() async throws -> (DeviceProtection,ProtectionTestStore,MockBiometricAccess) {
        let store = ProtectionTestStore(), access = MockBiometricAccess()
        let device = DeviceProtection(store:store,biometric:access,derive:{ pin,_ in
            Data(repeating:pin.utf8.first!,count:32)
        },cleanUp:{})
        device.update(active:true,captured:false,hardened:true)
        try await setup(device)
        XCTAssertFalse(device.biometricEnabled)
        do {
            try await device.authorize(.biometry(true),pin:"987654")
            XCTFail("Emergency code was accepted in settings")
        } catch {}
        XCTAssertNil(access.tag)
        try await device.authorize(.biometry(true),pin:"123456")
        try await device.apply(.biometry(true),confirmed:true)
        XCTAssertEqual(access.tag,store.item?.biometricTag)
        XCTAssertTrue(device.biometricEnabled)
        device.lock()
        return (device,store,access)
    }

    @MainActor func testBiometryRequiresPINForChangesAndInvalidatesOnNewPIN() async throws {
        let (device,store,access) = try await withBiometry()
        access.accept = false
        await device.unlockWithBiometry { true }
        XCTAssertEqual(device.mode,.locked)
        XCTAssertEqual(device.error,.biometry)
        access.accept = true
        await device.unlock("555555") { XCTFail() }
        let remaining = store.item?.failures
        XCTAssertEqual(remaining,1)
        await device.unlockWithBiometry { true }
        XCTAssertTrue(device.isUnlocked)
        XCTAssertEqual(store.item?.failures,remaining)
        do {
            try await device.apply(.biometry(false),confirmed:true)
            XCTFail("Biometric unlock approved a change")
        } catch {}
        try await device.authorize(.change,pin:"123456")
        try await device.apply(.change,pin:"456789",confirmation:"456789",confirmed:true)
        XCTAssertNil(store.item?.biometricTag)
        XCTAssertNil(access.tag)
        device.lock()
        await device.unlockWithBiometry { true }
        XCTAssertEqual(device.mode,.locked)
        XCTAssertEqual(access.readCount,2)
    }

    @MainActor func testBiometryBlocksStaleMatchesCaptureAndBackground() async throws {
        for event in 0..<5 {
            let (device,store,access) = try await withBiometry()
            access.duringPrompt = { [weak device] in
                guard let device else { return }
                switch event {
                case 0: device.lock()
                case 1: device.update(active:true,captured:true,hardened:true)
                case 2:
                    device.update(active:false,captured:false,hardened:true,inactivePrompt:true)
                    device.backgrounded()
                    device.update(active:true,captured:false,hardened:true)
                case 3: store.broken = true
                default: store.item?.biometricTag = UUID()
                }
            }
            await device.unlockWithBiometry { true }
            XCTAssertFalse(device.isUnlocked)
            if event < 3 { XCTAssertTrue(access.cancelled) }
        }
    }

    @MainActor func testBiometrySheetIsShieldedAndErasureRevokesGrant() async throws {
        let (device,store,access) = try await withBiometry()
        access.duringPrompt = { [weak device] in
            guard let device else { return }
            device.update(active:false,captured:false,hardened:true,inactivePrompt:true)
            XCTAssertEqual(device.mode,.shielded)
            device.update(active:true,captured:false,hardened:true)
            XCTAssertFalse(device.isUnlocked)
        }
        await device.unlockWithBiometry { true }
        XCTAssertTrue(device.isUnlocked)
        device.lock()
        var erased = false
        await device.unlock("987654") { erased = true }
        XCTAssertTrue(erased)
        XCTAssertNil(store.item)
        XCTAssertNil(access.tag)
    }

    @MainActor func testBiometryRespectsPINRetryHoldAndCanBeRevoked() async throws {
        let (device,store,access) = try await withBiometry()
        for _ in 0..<4 { await device.unlock("777777") { XCTFail() } }
        XCTAssertTrue(device.retryAt > 0)
        await device.unlockWithBiometry { true }
        XCTAssertEqual(access.readCount,0)
        XCTAssertEqual(device.mode,.locked)
        store.item?.resetAttempts()
        device.reload()
        await device.unlock("123456") { XCTFail() }
        try await device.authorize(.biometry(false),pin:"123456")
        try await device.apply(.biometry(false),confirmed:true)
        XCTAssertNil(access.tag)
        XCTAssertFalse(device.biometricEnabled)
    }
}

final class VGuardMaximumDeviceTests: XCTestCase {
    @MainActor private func setup(_ store: ProtectionTestStore) async throws -> DeviceProtection {
        let device = DeviceProtection(store: store, derive: { pin, _ in
            Data(repeating: pin.utf8.first!, count: 32)
        }, time: { 2_000 }, cleanUp: {})
        device.update(active: true, captured: false, hardened: true)
        try await device.authorize(.create, pin: "")
        try await device.apply(.create, pin: "123456", confirmation: "123456", confirmed: true)
        try await device.authorize(.emergency, pin: "123456")
        try await device.apply(.emergency, pin: "987654", confirmation: "987654", confirmed: true)
        return device
    }

    @MainActor func testMaximumOnlyNormalPINAndNoCapture() async throws {
        let store = ProtectionTestStore()
        let device = try await setup(store)
        for value in ["777777", "987654"] {
            do {
                try await device.recheckMaximumPIN(value)
                XCTFail("Wrong or emergency PIN accepted")
            } catch { XCTAssertEqual(error as? ProtectionFailure, .denied) }
        }
        XCTAssertEqual(store.item?.failures, 2)
        try await device.recheckMaximumPIN("123456")
        XCTAssertEqual(store.item?.failures, 0)
        device.update(active: true, captured: true, hardened: true)
        do {
            try await device.recheckMaximumPIN("123456")
            XCTFail("Capture accepted")
        } catch { XCTAssertEqual(error as? ProtectionFailure, .unavailable) }
    }

    @MainActor func testMaximumBlocksLockRemovalAndAccountReplacement() async throws {
        let device = try await setup(ProtectionTestStore())
        device.maximumRequested = { true }
        for action in [ProtectionChange.disable, .sameEmail] {
            try await device.authorize(action, pin: "123456")
            do {
                try await device.apply(action, confirmed: true, replacement: { XCTFail("Replaced") })
                XCTFail("Protected action completed")
            } catch { XCTAssertEqual(error as? ProtectionFailure, .blocked) }
        }
        XCTAssertTrue(device.isEnabled)
        device.lock()
        var erased = false
        await device.unlock("987654") { erased = true }
        XCTAssertTrue(erased)
    }

    @MainActor func testMaximumRejectsUnstartedMessengerWithSyntheticGrant() async throws {
        let model = VxMessenger()
        let device = try await setup(ProtectionTestStore())
        model.bindMaximum(device)
        let other = try XCTUnwrap(VGuardScope(account: ("test", "fixture", true), visibleUser: "test",
                                             expiry: 110, now: 100, ready: true, foreground: true,
                                             unlocked: true, captured: false))
        XCTAssertFalse(model.mayEnableMaximum(device))
        do {
            try await model.changeMaximum(true, expected: other, protection: device, pin: "123456")
            XCTFail("Enabled without live account")
        } catch { }
        XCTAssertFalse(model.maximumRequested)
        XCTAssertEqual(model.maximumStatus, .standard)
        XCTAssertNil(model.maximumScope(device))
    }

    func testMaximumPreferencePersistsWithoutGrantingAccess() throws {
        let store = VxStore(service: "com.vellivex.iphone.xctest." + UUID().uuidString)
        var account = try VxSession(vxData(["user_id":"@vx_"+String(repeating:"a",count:32)+":messenger.vellivex.com",
                                           "device_id":"FIXTURE","access_token":"local-unit-test-only"]))
        defer { try? store.erase(account) }
        try store.save(account, fresh: true)
        XCTAssertNil(try store.read()?.maximumProtection)
        account.maximumProtection = true
        try store.save(account)
        let restored = try XCTUnwrap(try store.read())
        XCTAssertEqual(restored.maximumProtection, true)
        XCTAssertNil(restored.expiry())
        try store.erase(account)
        XCTAssertNil(try store.read())
    }
}
