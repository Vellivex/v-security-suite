// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class LifeExpansionTests: XCTestCase {
    private let key = "cd5e007341c35ab9"
    private let date = Date(timeIntervalSince1970:1_900_000_000)

    func testTournamentTiesPlayerOrderAndBounds() throws {
        XCTAssertNil(DayTournament(kind:.chess,players:2))
        XCTAssertNil(DayTournament(kind:.cup,players:1))
        XCTAssertNil(DayTournament(kind:.darts,players:9))
        var cup = try XCTUnwrap(DayTournament(kind:.cup,players:3,key:key))
        XCTAssertFalse(cup.add("500.500.500",player:2))
        XCTAssertFalse(cup.add("1001.200.300",player:1))
        XCTAssertTrue(cup.add("500.500.500",player:1))
        XCTAssertFalse(cup.add("500.500.500",player:1))
        XCTAssertTrue(cup.add("800.500.600",player:2))
        XCTAssertTrue(cup.add("600.600.700",player:3))
        XCTAssertTrue(cup.over)
        XCTAssertFalse(cup.add("800.700.500",player:4))
        XCTAssertEqual(cup.table.map(\.id),[2,3,1])
        XCTAssertEqual(cup.table.map(\.points),[1900,1900,1500])
        var archive = DayArchive()
        archive.best[DayActivity.cup.rawValue] = 3000
        XCTAssertTrue(archive.valid)
        archive.best[DayActivity.cup.rawValue] = 3001
        XCTAssertFalse(archive.valid)
        XCTAssertEqual(DayActivity.draw.points("20",course:key),DayTable.hand(key,mask:20).rank)
        XCTAssertNil(DayActivity.draw.points("32",course:key))
    }

    func testTrophiesCountOnlyCompletedDistinctPlayers() {
        func row(_ id: String,_ mine: Bool,_ score: String) -> DayEvent {
            let post = DayPost(kind:.cup,key:key,reply:id != "a",value:score)
            return DayEvent(id:id,own:mine,text:post.text)
        }
        let host = row("a",true,"500.500.500")
        let first = row("b",false,"400.500.500")
        let duplicate = row("c",false,"900.900.900")
        XCTAssertNil(DayRound.collect([host]).first?.result)
        XCTAssertEqual(DayRound.collect([host,first,duplicate]).first?.result,.won)
        XCTAssertEqual(DayRound.collect([host,duplicate,first]).first?.result,.lost)
        XCTAssertEqual(DayRound.collect([host,row("b",false,"500.400.600")]).first?.result,.drawn)
    }

    func testOneTimeRemindersRespectCyclesAndAreRevokedOnEditOrDelete() throws {
        var calendar = Calendar(identifier:.gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT:0)!
        let earlier = date.addingTimeInterval(-60)
        let future = date.addingTimeInterval(600)
        let repeating = DayEntry(category:.reminder,title:"Errand",date:earlier,cycle:.daily)
        let basic = DayEntry(category:.meeting,title:"Appointment",date:future)
        let diary = DayEntry(category:.diary,title:"Never alert",date:future)
        var archive = DayArchive(entries:[repeating,basic,diary])
        let bill = LifeEntry(kind:.bill,title:"Invoice",pence:540,date:future.addingTimeInterval(1))
        try archive.office.replace(nil,with:bill)
        let proposals = LifeAlarm.upcoming(archive,now:date,calendar:calendar)
        XCTAssertEqual(proposals.map(\.label),["Appointment","Invoice","Errand"])
        XCTAssertEqual(proposals.last?.date,earlier.addingTimeInterval(86_400))
        XCTAssertTrue(proposals.allSatisfy { !$0.id.contains($0.label) })
        let old = archive
        archive.entries.removeAll { $0.id == basic.id }
        archive.entries[0].date = future
        try archive.office.paid(bill,at:date)
        XCTAssertEqual(Set(LifeAlarm.revoked(old,archive)),Set(proposals.map(\.id)))
        XCTAssertTrue(LifeAlarm.revoked(old,old).isEmpty)
        XCTAssertEqual(LifeAlarm.upcoming(archive,now:date,calendar:calendar).count,1)
    }

    func testInvoiceProjectionExcludesNotesIdentifiersAndSettlementFlags() throws {
        var item = LifeOffice().newRecord(.invoice,at:date)
        item.title = "Example job"
        item.customer = "Example customer"
        item.seller = "Example company"
        item.note = "NEVER EXPORT"
        item.message = "Terms"
        item.lines = [LifeLine(title:"Services",count:2,price:4399)]
        let invoice = try LifeInvoice(item)
        XCTAssertEqual(invoice.filename,"Invoice.pdf")
        XCTAssertTrue(invoice.heading.contains("INV-00001"))
        let displayed = invoice.paragraphs.map(\.text).joined(separator:"\n")
        XCTAssertTrue(displayed.contains("£87.98"))
        XCTAssertTrue(displayed.contains("Example customer"))
        XCTAssertFalse(displayed.contains(item.note))
        XCTAssertFalse(displayed.contains(item.id.uuidString))
        item.note = "Changed"
        item.done = true
        XCTAssertEqual(try LifeInvoice(item),invoice)
        XCTAssertThrowsError(try LifeInvoice(LifeEntry(kind:.customer,title:"Example")))
        item.lines = []
        XCTAssertThrowsError(try LifeInvoice(item))
    }
    func testDraftWarningsAreCategoricalAndCleaningPreservesAmbiguousLinks() throws {
        let raw = "jo@example.invalid +44 7777 123456 https://example.invalid/q?utm_source=abc&fbclid=5."
        let notice = try XCTUnwrap(ShareCarefully.notice(raw))
        XCTAssertFalse(notice.contains("jo@"))
        XCTAssertFalse(notice.contains("7777"))
        XCTAssertFalse(notice.contains("https://"))
        XCTAssertTrue(notice.contains("tracking link"))
        XCTAssertEqual(ShareCarefully.suggestion(raw),"[email] [number] https://example.invalid/q.")
        for url in ["https://example.invalid/?id=23&utm_medium=a","https://u:p@example.invalid/?fbclid=x",
                    "https://example.invalid/?gclid=x#part","https://example.invalid/?gclid=x;sig=1",
                    "https://example.invalid/?tracking=0","<https://example.invalid/?utm_source=q>"] {
            XCTAssertNil(ShareCarefully.suggestion(url))
        }
        XCTAssertNil(ShareCarefully.notice("Meet me at 3pm"))
    }
}
