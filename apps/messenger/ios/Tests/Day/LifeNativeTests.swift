// SPDX-License-Identifier: AGPL-3.0-only
import CoreGraphics
import Foundation
import UserNotifications
import XCTest
@testable import Vellivex

final class LifeNativeTests: XCTestCase {
    func testNotificationIsGenericPassiveAndNeverRepeats() throws {
        let date = Date(timeIntervalSince1970:1_900_000_000)
        let alarm = LifeAlarm(id:LifeAlarm.identifier(UUID(),business:false),label:"Private meeting",
                             date:date.addingTimeInterval(600),kind:"Appointment")
        let request = try LifeReminderCenter.request(alarm,now:date)
        XCTAssertEqual(request.content.title,"Vellivex")
        XCTAssertEqual(request.content.body,"Open Messenger to check My day.")
        XCTAssertTrue(request.content.userInfo.isEmpty)
        XCTAssertNil(request.content.sound)
        XCTAssertTrue(request.content.attachments.isEmpty)
        XCTAssertEqual(request.content.interruptionLevel,.passive)
        let trigger = try XCTUnwrap(request.trigger as? UNTimeIntervalNotificationTrigger)
        XCTAssertFalse(trigger.repeats)
        XCTAssertEqual(trigger.timeInterval,600,accuracy:0.001)
        XCTAssertThrowsError(try LifeReminderCenter.request(alarm,now:alarm.date))
    }

    @MainActor func testA4PDFPaginatesLongTermsWithoutPersonalMetadata() async throws {
        var quote = LifeOffice().newRecord(.quote)
        quote.title = "Work schedule"
        quote.customer = "Example"
        quote.seller = "Example supplier"
        quote.note = "Excluded private note"
        quote.message = String(repeating:"Line\n",count:115) + "End of terms"
        quote.lines = [LifeLine(title:String(repeating:"W",count:95),count:5,price:1200)]
        let invoice = try LifeInvoice(quote)
        let data = try invoice.pdf()
        XCTAssertTrue(data.starts(with:Data("%PDF".utf8)))
        let provider = try XCTUnwrap(CGDataProvider(data:data as CFData))
        let document = try XCTUnwrap(CGPDFDocument(provider))
        XCTAssertGreaterThan(document.numberOfPages,1)
        XCTAssertLessThanOrEqual(document.numberOfPages,40)
        let page = try XCTUnwrap(document.page(at:1))
        XCTAssertEqual(page.getBoxRect(.mediaBox).width,595,accuracy:0.1)
        XCTAssertEqual(page.getBoxRect(.mediaBox).height,842,accuracy:0.1)
    }
}
