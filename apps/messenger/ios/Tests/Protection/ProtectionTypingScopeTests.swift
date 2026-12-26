// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class ProtectionTypingScopeTests: XCTestCase {
    private func fixture() -> ProtectionRecord {
        ProtectionRecord(salt:Data(repeating:1,count:32),normal:Data(repeating:2,count:32))
    }

    func testOldAppLockRecordRoundTripsWithoutAChatPreference() throws {
        let original = fixture()
        let encoded = try JSONEncoder().encode(original)
        XCTAssertFalse(String(decoding:encoded,as:UTF8.self).contains("shuffledChats"))
        var restored = try JSONDecoder().decode(ProtectionRecord.self,from:encoded).checked()
        XCTAssertEqual(restored,original)
        let key = Data(repeating:7,count:32)
        XCTAssertFalse(restored.protectsTyping(key:key))
        try restored.setChatTyping(key:key,enabled:true)
        let saved = try JSONEncoder().encode(restored)
        let loaded = try JSONDecoder().decode(ProtectionRecord.self,from:saved).checked()
        XCTAssertTrue(loaded.protectsTyping(key:key))
        XCTAssertTrue(loaded.protectsTyping(key:nil))
        XCTAssertFalse(loaded.protectsTyping(key:Data(repeating:8,count:32)))
        try restored.setChatTyping(key:key,enabled:false)
        XCTAssertEqual(restored,original)
    }

    func testGlobalOptionDominatesEveryRoomAndPreservesExistingOptIns() throws {
        let a = Data(repeating:8,count:32), b = Data(repeating:9,count:32)
        var record = fixture()
        try record.setChatTyping(key:a,enabled:true)
        record.shuffleTyping = true
        XCTAssertTrue(record.protectsTyping(key:nil))
        XCTAssertTrue(record.protectsTyping(key:a))
        XCTAssertTrue(record.protectsTyping(key:b))
        XCTAssertThrowsError(try record.setChatTyping(key:a,enabled:false))
        record.shuffleTyping = false
        XCTAssertTrue(record.protectsTyping(key:a))
        XCTAssertFalse(record.protectsTyping(key:b))
    }

    func testMalformedKeysFailClosedAndLimitDoesNotRemoveAnotherPreference() throws {
        var record = fixture()
        let key = Data(repeating:0,count:32)
        let invalid = Data(repeating:1,count:31)
        XCTAssertThrowsError(try record.setChatTyping(key:invalid,enabled:true))
        record.shuffledChats = [invalid]
        XCTAssertThrowsError(try record.checked())
        record.shuffledChats = [key,key]
        XCTAssertThrowsError(try record.checked())
        record.shuffledChats = nil
        for index in 0..<ProtectionRecord.privateChatLimit {
            try record.setChatTyping(key:Data(repeating:UInt8(index),count:32),enabled:true)
        }
        XCTAssertThrowsError(try record.setChatTyping(key:Data(repeating:255,count:32),enabled:true))
        XCTAssertTrue(record.protectsTyping(key:key))
        XCTAssertNoThrow(try record.checked())
        record.emergency = Data(repeating:4,count:32)
        record.decoy = Data(repeating:5,count:32)
        record.biometricTag = UUID()
        XCTAssertLessThan(try JSONEncoder().encode(record).count,4096)
    }

    func testTypingMaterialSeparatesRoomTypeDeviceUserAndFieldBoundaries() throws {
        let salt = fixture().salt
        let chat = ProtectionTypingScope.direct("room")
        let value = try XCTUnwrap(chat.material(salt:salt,user:"ab",device:"c"))
        XCTAssertNotEqual(value,chat.material(salt:salt,user:"a",device:"bc"))
        XCTAssertNotEqual(value,chat.material(salt:salt,user:"ab",device:"d"))
        XCTAssertNotEqual(value,chat.material(salt:salt,user:"cd",device:"c"))
        XCTAssertNotEqual(value,chat.material(salt:Data(repeating:8,count:32),user:"ab",device:"c"))
        XCTAssertNotEqual(value,ProtectionTypingScope.group("room").material(salt:salt,user:"ab",device:"c"))
        XCTAssertNotEqual(value,ProtectionTypingScope.direct("other").material(salt:salt,user:"ab",device:"c"))
        XCTAssertNil(ProtectionTypingScope.group("").material(salt:salt,user:"ab",device:"c"))
        XCTAssertNil(chat.material(salt:salt,user:"",device:"c"))
        XCTAssertNil(chat.material(salt:salt,user:"a",device:""))
        XCTAssertNil(chat.material(salt:Data(),user:"ab",device:"c"))
        XCTAssertFalse(String(reflecting:chat).contains("room"))
    }
}
