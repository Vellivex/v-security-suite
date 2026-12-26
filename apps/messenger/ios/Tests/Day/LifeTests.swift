// SPDX-License-Identifier: AGPL-3.0-only
import CoreGraphics
import Foundation
import XCTest
@testable import Vellivex

final class LifeTests: XCTestCase {
    private var utc: Calendar {
        var result = Calendar(identifier:.gregorian)
        result.timeZone = TimeZone(secondsFromGMT:0)!
        return result
    }

    private func date(_ day: String) -> Date {
        ISO8601DateFormatter().date(from:day + "T12:00:00Z")!
    }

    func testPriorArchiveDecodesAndCustomisationKeepsPrivateEntries() throws {
        let legacy = Data(#"{"entries":[],"hideGames":true,"best":{"Darts":300}}"#.utf8)
        var archive = try DayArchive.decode(legacy)
        XCTAssertTrue(archive.hideGames)
        XCTAssertEqual(archive.best["Darts"],300)
        XCTAssertEqual(LifeModule.allCases.count,10)
        XCTAssertTrue(LifeModule.allCases.allSatisfy(archive.shows))
        let price = LifeEntry(kind:.price,title:"Day rate",pence:10050)
        try archive.office.replace(nil,with:price)
        archive.display(.business,visible:false)
        let read = try DayArchive.decode(archive.encode())
        XCTAssertFalse(read.shows(.business))
        XCTAssertEqual(read.office.rows,[price])
        XCTAssertTrue(read.entries.isEmpty)
        XCTAssertThrowsError(try DayArchive.decode(Data(repeating:0,count:DayArchive.maximumBytes+1)))
    }

    func testIntegerPenceOnlyAndNoSplitRoundingLoss() throws {
        XCTAssertEqual(LifeGBP.parse(" £12.3 "),1230)
        XCTAssertEqual(LifeGBP.parse("99999999.99"),LifeGBP.maximum)
        XCTAssertEqual(LifeGBP.display(-123456789),"−£1,234,567.89")
        for invalid in ["","-5","+1","23.456","5.","NaN","3e6","1,234","100000000","١.١٠","2\n"] {
            XCTAssertNil(LifeGBP.parse(invalid))
        }
        XCTAssertNil(LifeGBP.split(10,count:1))
        XCTAssertNil(LifeGBP.split(2,count:3))
        XCTAssertNil(LifeGBP.split(100,count:25))
        XCTAssertEqual(LifeGBP.split(1000,count:3),[334,333,333])
        for count in 2...24 {
            let shares = try XCTUnwrap(LifeGBP.split(LifeGBP.maximum,count:count))
            XCTAssertEqual(shares.reduce(0,+),LifeGBP.maximum)
            XCTAssertLessThanOrEqual((shares.first ?? 0) - (shares.last ?? 0),1)
        }
        var split = LifeEntry(kind:.split,title:"Meal",pence:1000,
                              shares:[LifeShare(name:"Payer"),LifeShare(name:"Jo"),LifeShare(name:"Al")])
        XCTAssertTrue(split.valid)
        XCTAssertEqual(split.remaining,666)
        split.shares[1].settled = true
        XCTAssertEqual(split.remaining,333)
        split.shares[0].settled = true
        XCTAssertFalse(split.valid)
        split.shares[0].settled = false
        split.shares[2].name = "JO"
        XCTAssertFalse(split.valid)
    }

    func testBillCreatesOneExpenseAndAdvancesFromOriginalAnchor() throws {
        var book = LifeOffice()
        let january = date("2027-01-31"), february = date("2027-02-28"), march = date("2027-03-31")
        let budget = LifeEntry(kind:.budget,title:"Home",pence:80000)
        let bill = LifeEntry(kind:.bill,title:"Utilities",pence:5800,date:january,zone:"UTC",
                             cycle:.monthly,anchor:january,budget:budget.id)
        XCTAssertThrowsError(try book.replace(nil,with:bill))
        try book.replace(nil,with:budget)
        try book.replace(nil,with:bill)
        try book.paid(bill,at:date("2027-01-24"))
        let next = try XCTUnwrap(book.rows.first { $0.id == bill.id })
        XCTAssertEqual(next.date,february)
        XCTAssertEqual(book.spent(budget.id,in:date("2027-01-12")),5800)
        XCTAssertEqual(book.spent(budget.id,in:date("2027-02-12")),0)
        let saved = book
        XCTAssertThrowsError(try book.paid(bill,at:february))
        XCTAssertEqual(book,saved)
        try book.paid(next,at:february)
        XCTAssertEqual(book.rows.first { $0.id == bill.id }?.date,march)
        XCTAssertEqual(book.total(.expense),11600)
        try book.replace(budget,with:nil)
        XCTAssertEqual(book.total(.expense),11600)
        XCTAssertTrue(book.rows.allSatisfy { $0.budget == nil })
    }

    func testRejectedEditsAndOneTimePaymentsAreAtomic() throws {
        var book = LifeOffice()
        let bill = LifeEntry(kind:.bill,title:"Annual service",pence:9800)
        try book.replace(nil,with:bill)
        var invalid = bill
        invalid.pence = LifeGBP.maximum + 1
        XCTAssertThrowsError(try book.replace(bill,with:invalid))
        XCTAssertEqual(book.rows,[bill])
        try book.paid(bill,at:Date())
        let paid = try XCTUnwrap(book.rows.first { $0.kind == .bill })
        XCTAssertTrue(paid.done)
        XCTAssertEqual(book.total(.bill,outstanding:true),0)
        XCTAssertThrowsError(try book.paid(paid,at:Date()))
        XCTAssertEqual(book.total(.expense),9800)
        XCTAssertFalse(LifeEntry(kind:.debt,title:"IOU",pence:100,progress:101).valid)
        XCTAssertFalse(LifeEntry(kind:.saving,title:"Holiday",pence:100,receivable:true).valid)
    }

    func testQuoteConversionOmitsPrivateNotesAndNumbersNeverRepeat() throws {
        var book = LifeOffice()
        let shop = LifeEntry(kind:.customer,title:"Example Shop")
        try book.replace(nil,with:shop)
        XCTAssertThrowsError(try book.replace(nil,with:LifeEntry(kind:.customer,title:"example shop")))
        var quote = book.newRecord(.quote)
        quote.seller = "Company"
        quote.customer = shop.title
        quote.title = "Refurbishment"
        quote.note = "Private instruction"
        quote.lines = [LifeLine(title:"Work",count:2,price:1300),LifeLine(title:"Part",count:1,price:300)]
        XCTAssertEqual(quote.reference,"Q-00001")
        XCTAssertEqual(quote.total,2900)
        try book.replace(nil,with:quote)
        let invoice = try book.invoice(from:quote)
        XCTAssertEqual(invoice.total,quote.total)
        XCTAssertEqual(invoice.reference,"INV-00002")
        XCTAssertTrue(invoice.note.isEmpty)
        XCTAssertNotEqual(invoice.id,quote.id)
        try book.replace(nil,with:invoice)
        XCTAssertEqual(book.total(.invoice,outstanding:true),2900)
        var stale = invoice
        stale.id = UUID()
        XCTAssertThrowsError(try book.replace(nil,with:stale))
        try book.replace(invoice,with:nil)
        XCTAssertEqual(book.newRecord(.quote).reference,"Q-00003")
        try book.replace(quote,with:nil)
        XCTAssertThrowsError(try book.invoice(from:quote))
        XCTAssertEqual(book.newRecord(.invoice).reference,"INV-00003")
    }

    func testWorkAndDocumentsRejectInvalidValues() {
        let record = LifeEntry(kind:.hours,title:"Planning",pence:999,minutes:30)
        XCTAssertTrue(record.valid)
        XCTAssertEqual(record.total,500)
        XCTAssertFalse(LifeEntry(kind:.hours,title:"Planning",pence:999,minutes:1441).valid)
        XCTAssertFalse(LifeEntry(kind:.reply,title:"Sample").valid)
        XCTAssertTrue(LifeEntry(kind:.reply,title:"Sample",message:"Thanks").valid)
        XCTAssertFalse(LifeLine(title:"Fake",count:.max,price:.max).valid)
        XCTAssertFalse(LifeLine(title:"Work",count:1,price:-1).valid)
        XCTAssertFalse(LifeEntry(kind:.price,title:"Bad\u{202E}name",pence:100).valid)
        XCTAssertFalse(LifeEntry(kind:.price,title:"Bad name",note:"Text\u{2066}here",pence:100).valid)
    }

    func testCalendarUsesAnchoredLocalDatesWithoutChangingWirePlans() throws {
        let leap = date("2024-02-29")
        let entry = DayEntry(category:.birthday,title:"Example",date:leap,cycle:.yearly)
        XCTAssertTrue(entry.occurs(on:date("2025-02-28"),calendar:utc))
        XCTAssertTrue(entry.occurs(on:date("2028-02-29"),calendar:utc))
        XCTAssertFalse(entry.occurs(on:date("2028-02-28"),calendar:utc))
        XCTAssertFalse(entry.occurs(on:date("2023-02-28"),calendar:utc))
        XCTAssertEqual(DayCycle.weekly.next(anchor:leap,after:leap,calendar:utc),date("2024-03-07"))
        let post = try XCTUnwrap(DayPlanPost.share(entry))
        XCTAssertNil(post.privateCopy()?.cycle)
        XCTAssertFalse(post.text.contains("Yearly"))
        XCTAssertFalse(DayEntry(category:.notebook,title:"Note",cycle:.monthly).valid)
    }

    func testOnlySmallRenderedPhotoPreviewsEnterPrivateMemories() throws {
        let canvas = try XCTUnwrap(CGContext(data:nil,width:1000,height:600,bitsPerComponent:8,bytesPerRow:0,
                                             space:CGColorSpaceCreateDeviceRGB(),bitmapInfo:CGImageAlphaInfo.noneSkipLast.rawValue))
        canvas.setFillColor(red:0.3,green:0.3,blue:0.8,alpha:1)
        canvas.fill(CGRect(x:0,y:0,width:1000,height:600))
        let data = try DayMemory.preview(XCTUnwrap(canvas.makeImage()))
        XCTAssertTrue(DayMemory.valid(data))
        XCTAssertLessThanOrEqual(data.count,DayMemory.perPhoto)
        XCTAssertFalse(DayMemory.valid(Data(repeating:0,count:DayMemory.perPhoto+1)))
        XCTAssertFalse(DayMemory.valid(Data([255,216,255,217])))
        let memory = DayEntry(category:.memory,title:"Example",photo:data)
        XCTAssertTrue(memory.valid)
        XCTAssertNil(DayPlanPost.share(memory))
        XCTAssertNil(DayPlanPost.parse("Photo memory · Example\n2027-01-03T12:00:00Z\nVP1 0123456789abcdef"))
        XCTAssertFalse(DayEntry(category:.memory,title:"Empty").valid)
        XCTAssertFalse(DayEntry(category:.diary,title:"Hidden",photo:data).valid)
        var book = DayArchive()
        try book.update(memory,replacing:nil)
        XCTAssertEqual(try DayArchive.decode(book.encode()),book)
    }
}
