// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class DaySuggestionTests: XCTestCase {
    private var london: Calendar {
        var calendar = Calendar(identifier:.gregorian)
        calendar.timeZone = TimeZone(identifier:"Europe/London")!
        return calendar
    }
    private func at(_ time: String) -> Date { ISO8601DateFormatter().date(from:time)! }

    func testEnglishPlansRequireOneFutureDateAndOneTime() {
        let now = at("2026-12-26T12:00:00Z")
        func suggestion(_ text: String) -> DaySuggestion? {
            DaySuggestion.infer(text,now:now,calendar:london)
        }
        XCTAssertEqual(suggestion("Lunch tomorrow at 12:30pm?"),
                       DaySuggestion(kind:.meeting,date:at("2026-12-27T12:30:00Z")))
        XCTAssertEqual(suggestion("Meet Monday at 9am")?.date,at("2026-12-28T09:00:00Z"))
        XCTAssertEqual(suggestion("Call Saturday 00:15")?.date,at("2027-01-02T00:15:00Z"))
        XCTAssertEqual(suggestion("Pick up some bread")?.kind,.shopping)
        XCTAssertEqual(suggestion("Need to pay the bill")?.kind,.todo)
        XCTAssertNil(suggestion("Happy holidays"))
        for ambiguous in ["Today at 11am","Tomorrow at 8pm or 9pm","Meet at 1pm","Meet today or tomorrow at 4pm",
                          "Call tomorrow at 18pm","Buy 3 oranges tomorrow at 8pm"] {
            XCTAssertNil(suggestion(ambiguous)?.date)
        }
    }

    func testClockChangesNeedManualReview() {
        XCTAssertNil(DaySuggestion.infer("Meet tomorrow 01:30",now:at("2027-03-27T12:00:00Z"),calendar:london)?.date)
        XCTAssertNil(DaySuggestion.infer("Meet tomorrow 01:30",now:at("2027-10-30T12:00:00Z"),calendar:london)?.date)
    }

    func testPrivateImportsAreBoundedCleanAndUnchecked() {
        let source = "☑ Apple\r\n☐ APPLE\nPear | 2\n\u{202e}Fruit\n" + String(repeating:"🫐",count:100)
        let list = DaySuggestion.draft(.shopping,text:source)
        XCTAssertTrue(list.valid)
        XCTAssertEqual(list.rows.count,4)
        XCTAssertEqual(list.rows.first?.name,"Apple")
        XCTAssertTrue(list.rows.allSatisfy { !$0.checked && $0.assignee.isEmpty })
        let note = DaySuggestion.draft(.notebook,text:String(repeating:"🫐",count:1500))
        XCTAssertTrue(note.valid)
        XCTAssertEqual(note.note.utf16.count,2400)
        XCTAssertEqual(note.title.utf16.count,100)
        XCTAssertFalse(DaySuggestion.eligible(source,allowed:false,concealed:false))
        XCTAssertFalse(DaySuggestion.eligible(source,allowed:true,concealed:true))
        XCTAssertTrue(DaySuggestion.eligible(source,allowed:true,concealed:false))
        XCTAssertFalse(DaySuggestion.eligible("Challenge\nVA1 Darts key",allowed:true,concealed:false))
    }
}
