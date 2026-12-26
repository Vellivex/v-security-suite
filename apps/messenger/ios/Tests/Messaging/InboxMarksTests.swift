// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class InboxMarksTests: XCTestCase {
    private let first = VxMatrixRoom(id:"!one",title:"London",peer:"@one:messenger.vellivex.com",invited:false,trusted:true)
    private let second = VxMatrixRoom(id:"!two",title:"Oxford",peer:"@two:messenger.vellivex.com",invited:false,trusted:true)
    private let invitation = VxMatrixRoom(id:"!pending",title:"",peer:"@three:messenger.vellivex.com",invited:true,trusted:false)

    func testPinUnreadAndArchiveSurviveAccountReopenAndNeverRevealBlockedContacts() throws {
        let id = UUID()
        let rooms = [first, invitation, second]
        var marks = VxInboxMarks(session:id)
        func visible(_ filter: VxInboxMarks.Filter, blocked: Set<String> = [], maximum: Bool = false,
                     query: String = "") -> [VxMatrixRoom] {
            marks.visible(rooms,filter:filter,blocked:blocked,maximum:maximum,query:query)
        }
        try marks.toggle(.pin,room:second)
        try marks.toggle(.unread,room:second)
        XCTAssertEqual(visible(.chats),[second,first,invitation])
        XCTAssertEqual(visible(.chats,query:"LoNDoN"),[first])
        XCTAssertEqual(visible(.requests),[invitation])
        XCTAssertEqual(visible(.marked),[second])
        try marks.toggle(.archive,room:second)
        marks = try JSONDecoder().decode(VxInboxMarks.self,from:JSONEncoder().encode(marks))
        XCTAssertNoThrow(try marks.validate(id))
        XCTAssertThrowsError(try marks.validate(UUID()))
        XCTAssertThrowsError(try marks.toggle(.pin,room:invitation))
        XCTAssertEqual(visible(.archive),[second])
        XCTAssertEqual(visible(.archive,blocked:[second.peer]),[])
        XCTAssertEqual(visible(.requests,maximum:true),[])
        XCTAssertEqual(visible(.marked),[])
        XCTAssertEqual(visible(.chats,maximum:true),[first])
        try marks.toggle(.archive,room:second)
        try marks.toggle(.unread,room:second)
        try marks.toggle(.pin,room:second)
        XCTAssertEqual(visible(.chats),rooms)
        XCTAssertEqual(visible(.marked),[])
    }
}
