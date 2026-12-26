// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class QuietHoursTests: XCTestCase {
    private func calendar(_ zone: String = "UTC") -> Calendar {
        var result = Calendar(identifier:.gregorian)
        result.timeZone = TimeZone(identifier:zone)!
        return result
    }
    private func at(_ text: String) -> Date { ISO8601DateFormatter().date(from:text)! }

    func testSelectedDayOwnsTheMorningAfterAndEndIsExclusive() {
        let weekdays = CallQuietHours(enabled:true,days:31)
        let utc = calendar()
        XCTAssertFalse(weekdays.active(at:at("2026-12-21T05:00:00Z"),calendar:utc))
        XCTAssertFalse(weekdays.active(at:at("2026-12-21T21:59:59Z"),calendar:utc))
        XCTAssertTrue(weekdays.active(at:at("2026-12-21T22:00:00Z"),calendar:utc))
        XCTAssertTrue(weekdays.active(at:at("2026-12-26T06:59:59Z"),calendar:utc))
        XCTAssertFalse(weekdays.active(at:at("2026-12-26T07:00:00Z"),calendar:utc))
        XCTAssertFalse(weekdays.active(at:at("2026-12-26T23:00:00Z"),calendar:utc))
        let sunday = CallQuietHours(enabled:true,days:64)
        XCTAssertTrue(sunday.active(at:at("2026-12-21T06:00:00Z"),calendar:utc))
        XCTAssertFalse(sunday.active(at:at("2026-12-20T06:00:00Z"),calendar:utc))
    }

    func testLocalDaytimeAndRepeatedOrSkippedHour() {
        let day = CallQuietHours(enabled:true,start:540,end:1020,days:1)
        let start = at("2026-12-21T09:00:00Z")
        XCTAssertTrue(day.active(at:start,calendar:calendar()))
        XCTAssertFalse(day.active(at:start,calendar:calendar("America/New_York")))
        XCTAssertFalse(day.active(at:at("2026-12-21T17:00:00Z"),calendar:calendar()))
        XCTAssertFalse(day.active(at:at("2026-12-22T09:00:00Z"),calendar:calendar()))
        let window = CallQuietHours(enabled:true,start:60,end:120,days:64)
        let london = calendar("Europe/London")
        XCTAssertTrue(window.active(at:at("2026-10-25T00:30:00Z"),calendar:london))
        XCTAssertTrue(window.active(at:at("2026-10-25T01:30:00Z"),calendar:london))
        XCTAssertFalse(window.active(at:at("2026-03-29T01:30:00Z"),calendar:london))
    }

    func testOptThroughCannotOverrideSilentGroupExclusionOrMaximum() {
        var choices = VoicePreferences(account:UUID())
        let start = at("2026-12-21T22:00:00Z")
        func mode(_ group: Bool = false, maximum: Bool = false, seconds: Double = 0) -> ForegroundCallSignal {
            choices.currentAlert(maximum:maximum,group:group,at:start.addingTimeInterval(seconds),calendar:calendar())
        }
        choices.incomingAlert = .ring
        XCTAssertEqual(mode(),.ring)
        XCTAssertEqual(mode(true),.quiet)
        choices.groupAlerts = true
        choices.quietHours.enabled = true
        for group in [false,true] {
            XCTAssertEqual(mode(group,seconds:-1),.ring)
            XCTAssertEqual(mode(group),.quiet)
            XCTAssertEqual(mode(group,maximum:true),.quiet)
            XCTAssertEqual(mode(group,seconds:9*3600),.ring)
        }
        let before = choices.call(video:false)
        choices.quietHours.allowCalls = true
        XCTAssertNotEqual(before,choices.call(video:false))
        XCTAssertEqual(mode(),.ring)
        XCTAssertEqual(mode(true),.ring)
        XCTAssertEqual(mode(maximum:true),.tap)
        XCTAssertEqual(mode(true,maximum:true),.quiet)
        choices.incomingAlert = .quiet
        XCTAssertEqual(mode(),.quiet)
        XCTAssertEqual(mode(true),.quiet)
        choices.incomingAlert = .tap
        choices.groupAlerts = false
        XCTAssertEqual(mode(true),.quiet)
        XCTAssertEqual(mode(),.tap)
    }

    func testOlderChoicesMigrateAndScheduleStaysAccountBound() throws {
        let user = UUID()
        var old = VoicePreferences(account:user)
        old.relayOnly = true
        old.incomingAlert = .ring
        let bytes = try old.encoded(replacing:old,entitled:false)
        var object = try XCTUnwrap(JSONSerialization.jsonObject(with:bytes) as? [String:Any])
        object.removeValue(forKey:"schedule")
        func read() throws -> VoicePreferences {
            try VoicePreferences.read(JSONSerialization.data(withJSONObject:object),account:user)
        }
        XCTAssertThrowsError(try read())
        object["version"] = 2
        XCTAssertEqual(try read(),old)
        var draft = old
        draft.groupAlerts = true
        draft.quietHours = CallQuietHours(enabled:true,start:0,end:1,days:36)
        let update = try draft.encoded(replacing:old,entitled:false)
        XCTAssertEqual(try VoicePreferences.read(update,account:user),draft)
        XCTAssertThrowsError(try VoicePreferences.read(update,account:UUID()))
        for bad in [CallQuietHours(start:-1),CallQuietHours(start:420),CallQuietHours(end:1440),
                    CallQuietHours(days:0),CallQuietHours(days:128)] {
            draft.quietHours = bad
            XCTAssertEqual(draft.currentAlert(maximum:false),.quiet)
            XCTAssertThrowsError(try draft.encoded(replacing:old,entitled:false))
            XCTAssertThrowsError(try VoicePreferences.read(JSONEncoder().encode(draft),account:user))
        }
    }
}
