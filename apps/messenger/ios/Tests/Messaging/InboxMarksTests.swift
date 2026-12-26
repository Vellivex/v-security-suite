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

    func testSweepRotatesFourVerifiedRoomsAcrossFailuresAndResetsBySession() {
        let rooms = (0..<7).map { VxMatrixRoom(id:"!room\($0)",title:"",peer:"@person\($0):messenger.vellivex.com",invited:false,trusted:true) }
        let id = UUID()
        var sweep = VxInboxSweep()
        XCTAssertEqual(sweep.next(rooms,session:id,blocked:[],maximum:false),Array(rooms.prefix(4)))
        XCTAssertEqual(sweep.next(rooms,session:id,blocked:[],maximum:false),Array(rooms.suffix(3))+[rooms[0]])
        XCTAssertEqual(sweep.next(rooms,session:UUID(),blocked:[],maximum:false),Array(rooms.prefix(4)))
    }

    func testSweepExcludesAmbiguousBlockedUntrustedAndMaximumRooms() {
        let other = VxMatrixRoom(id:"!copy",title:"",peer:first.peer,invited:false,trusted:true)
        let unsafe = VxMatrixRoom(id:"!new",title:"",peer:invitation.peer,invited:false,trusted:false)
        let id = UUID()
        var sweep = VxInboxSweep()
        let rooms = [first,other,unsafe,invitation,second]
        XCTAssertEqual(sweep.next(rooms,session:id,blocked:[],maximum:true),[])
        XCTAssertEqual(sweep.next(rooms,session:id,blocked:[second.peer],maximum:false),[])
        XCTAssertEqual(sweep.next(rooms,session:id,blocked:[],maximum:false),[second])
        XCTAssertEqual(sweep.next([],session:id,blocked:[],maximum:false),[])
    }

    func testNewDirectDeliverySetsUnreadOnceAndPreservesArchiveAndManualMarks() throws {
        let id = UUID()
        var marks = VxInboxMarks(session:id)
        try marks.toggle(.archive,room:second)
        try marks.toggle(.unread,room:first)
        XCTAssertTrue(try marks.arrived(in:second,account:id))
        XCTAssertFalse(try marks.arrived(in:second,account:id))
        XCTAssertFalse(try marks.arrived(in:first,account:id))
        XCTAssertThrowsError(try marks.arrived(in:first,account:UUID()))
        XCTAssertThrowsError(try marks.arrived(in:invitation,account:id))
        XCTAssertEqual(marks.unread,[first.id,second.id])
        XCTAssertEqual(marks.archived,[second.id])
    }

    func testSweepArrivalExcludesReplayExpiredOwnAndClosedRows() {
        func row(_ id: String, own: Bool = false, until: Int64 = 99, closed: Bool? = nil) -> VxLine {
            VxLine(id:id,own:own,body:Data(),at:1,expires:until,onceClosed:closed)
        }
        let ignore = [row("old"),row("sent",own:true),row("expired",until:42),row("used",closed:true),row("")]
        XCTAssertFalse(VxInboxSweep.hasArrival(ignore,previous:["old"],now:42))
        XCTAssertTrue(VxInboxSweep.hasArrival(ignore+[row("new")],previous:["old"],now:42))
    }
}
