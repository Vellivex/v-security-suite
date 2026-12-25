// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
import UserNotifications
@testable import Vellivex

final class ProtectionPlatformTests: XCTestCase {
    func testKeychainRoundTripUsesAnIsolatedService() throws {
        let vault = ProtectionKeychain(service: "com.vellivex.test." + UUID().uuidString)
        defer { try? vault.remove() }
        XCTAssertNil(try vault.read())
        let salt = try ProtectionDerivation.salt()
        let token = try ProtectionDerivation.token("186425", salt: salt)
        var record = ProtectionRecord(salt: salt, normal: token)
        XCTAssertEqual(record.match(try ProtectionDerivation.token("186425", salt: salt),
                                    permitEmergency: false), .normal)
        XCTAssertEqual(record.match(try ProtectionDerivation.token("186426", salt: salt),
                                    permitEmergency: false), .rejected)
        try vault.save(record)
        XCTAssertEqual(try vault.read(), record)
        record.shufflePIN = true
        record.biometricTag = UUID()
        try vault.save(record)
        XCTAssertEqual(try vault.read(), record)
        try vault.remove()
        XCTAssertNil(try vault.read())
    }

    func testNoticeContainsNoConversationOrInlineActions() {
        let notice = ProtectionNotices.message()
        XCTAssertEqual(notice.title, "Vellivex")
        XCTAssertTrue(notice.userInfo.isEmpty)
        XCTAssertTrue(notice.categoryIdentifier.isEmpty)
        XCTAssertTrue(notice.threadIdentifier.isEmpty)
        XCTAssertNil(notice.sound)
    }
}
