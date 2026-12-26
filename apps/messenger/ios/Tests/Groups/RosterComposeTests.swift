// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class RosterComposeTests: XCTestCase {
    func testPrivateRosterTimerLimitsAndUnits() throws {
        XCTAssertEqual(VxRosterCompose.duration("5",unit:.seconds),5_000)
        XCTAssertEqual(VxRosterCompose.duration("28",unit:.days),2_419_200_000)
        XCTAssertNil(VxRosterCompose.duration("29",unit:.days))
        for bad in ["4","0","-5","2.5","003 ","99999999","５"] {
            XCTAssertNil(VxRosterCompose.duration(bad,unit:.seconds))
        }
        XCTAssertEqual(VxRosterCompose.label(1_000),"1 second")
        XCTAssertEqual(VxRosterCompose.label(5_000),"5 seconds")
        XCTAssertEqual(VxRosterCompose.label(3_600_000),"1 hour")
        XCTAssertEqual(VxRosterCompose.label(2_419_200_000),"28 days")
    }
    func testMemberMentionsCheckCurrentMembershipAndUTF8Limit() throws {
        let owner = "@self:fixture.test", other = "@alice:fixture.test", third = "@ally:fixture.test"
        let members = [owner,other,third]
        XCTAssertEqual(VxRosterCompose.suggestions("Hello @Al",members:members,owner:owner),[other,third])
        for bad in ["@", "Hello @ali:", "Hello @a@b", "email@ali", "Hello @ali "] {
            let expected = bad == "@" ? [other,third] : []
            XCTAssertEqual(VxRosterCompose.suggestions(bad,members:members,owner:owner),expected)
        }
        XCTAssertEqual(VxRosterCompose.insert(other,into:"Hello @al",members:members,owner:owner),"Hello \(other) ")
        XCTAssertNil(VxRosterCompose.insert(other,into:"@al",members:[owner,third],owner:owner))
        XCTAssertNil(VxRosterCompose.insert(other,into:String(repeating:"é",count:4093)+" @",members:members,owner:owner))
        XCTAssertTrue(VxRosterCompose.reactions.allSatisfy(VxRosterInteraction.valid))
    }
}
