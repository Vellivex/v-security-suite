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
