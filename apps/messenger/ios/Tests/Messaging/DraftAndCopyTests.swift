// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class DraftAndCopyTests: XCTestCase {
    private let owner = "@owner:messenger.vellivex.com"
    private let session = UUID()
    private let now: Int64 = 1_880_000_000_000

    private func target(_ number: Int, timer: Int64 = 0, session alternate: UUID? = nil,
                        peer: Int? = nil, binding: String = "verified") -> VxScheduleTarget {
        let pair = VxPair(owner:owner,peer:"@person\(peer ?? number):messenger.vellivex.com",
                          room:"!room\(number):fixture.test",mine:"SELF",other:"DEVICE",
                          tag:vxDigest("tag"),continuity:vxDigest("same"))
        return VxScheduleTarget(session:alternate ?? session,pair:pair,identities:vxDigest(binding),
                                personal:timer,sharedID:nil,sharedDuration:0)
    }
    private func room(_ number: Int, peer: Int? = nil, trusted: Bool = true, invited: Bool = false) -> VxMatrixRoom {
        let pair = target(number,peer:peer).pair
        return VxMatrixRoom(id:pair.room,title:"Private",peer:pair.peer,invited:invited,trusted:trusted)
    }
    func testDraftRevisionCannotClearALaterIdenticalEditAndExpiresAfterThirtyMinutes() throws {
        var drafts = VxTextDrafts()
        let first = try XCTUnwrap(drafts.edit("Original draft",target:target(1),now:1))
        let next = try XCTUnwrap(drafts.edit("Original draft",target:target(1),now:2))
        XCTAssertNotEqual(first,next)
        drafts.discard(room(1).id,matching:first)
        XCTAssertEqual(drafts.draft(target(1),now:5)?.id,next)
        XCTAssertNil(drafts.draft(target(1),now:1))
        XCTAssertNil(drafts.draft(target(1,session:UUID()),now:5))
        XCTAssertNil(drafts.draft(target(1,binding:"changed"),now:5))
        XCTAssertNil(drafts.draft(target(1,peer:2),now:5))
        XCTAssertNil(drafts.draft(target(1,timer:30_000),now:5))
        XCTAssertFalse(String(reflecting:drafts).contains("Original draft"))
        XCTAssertTrue(drafts.contains(room(1),session:session,now:1801))
        XCTAssertFalse(drafts.contains(room(1),session:session,now:1802))
        drafts.prune(session:session,rooms:[room(1)],blocked:[],now:1802)
        XCTAssertTrue(drafts.isEmpty)
    }
    func testDraftLimitTimerPackagesBlockingAndUntrustedRooms() throws {
        var drafts = VxTextDrafts()
        for i in 1...13 { drafts.edit("A draft",target:target(i),now:Double(i)) }
        XCTAssertEqual(drafts.count,12)
        XCTAssertNil(drafts.draft(target(1),now:15))
        XCTAssertNil(drafts.edit("Temporary",target:target(2,timer:5_000),now:15))
        XCTAssertNil(drafts.edit("{\"type\":\"VCMESSAGE2\"}",target:target(3),now:15))
        XCTAssertNil(drafts.edit(" \n",target:target(4),now:15))
        let rooms = [room(5),room(6,invited:true),room(7,trusted:false),room(8)]
        drafts.prune(session:session,rooms:rooms,blocked:[room(5).peer],now:20)
        XCTAssertEqual(drafts.count,1)
        XCTAssertEqual(drafts.draft(target(8),now:20)?.text,"A draft")
        drafts.prune(session:UUID(),rooms:rooms,blocked:[],now:20)
        XCTAssertTrue(drafts.isEmpty)
    }
    func testOnlyDistinctVerifiedRecipientsAndNoExtraCopyOfCurrentContact() throws {
        let first = target(1)
        let candidates = [room(1),room(2),room(3,peer:2),room(4,peer:1),room(5,invited:true),
                          room(6,trusted:false),room(7),room(8)]
        XCTAssertEqual(VxSeparateCopies.candidates(candidates,source:first.pair,blocked:[room(7).peer]),
                       [room(2),room(8)])
        let bad: [[VxScheduleTarget]] = [[first],[first,first],[first,target(1,peer:3)],
            [first,target(2,peer:1)],[first,target(2,session:UUID())],[first,target(7)],
            [first,target(2),target(3),target(4),target(5),target(6)]]
        for recipients in bad {
            let review = VxSeparateCopies(targets:recipients)
            XCTAssertThrowsError(try review.validate(session:session,owner:owner,source:first.pair,blocked:[room(7).peer]))
        }
    }
    func testQueuedCopiesAreAtomicAndCannotLengthenSourceOrRecipientTimer() throws {
        let source = target(1,timer:30_000)
        let copies = VxSeparateCopies(targets:[source,target(2),target(3,timer:5_000),target(4,timer:60_000)])
        var list = VxTextSchedule(session:session,owner:owner)
        try list.enqueue(copies,source:source.pair,blocked:[],text:"Check this",when:now+1000,now:now)
        let saved = try JSONDecoder().decode(VxTextSchedule.self,from:JSONEncoder().encode(list))
        XCTAssertEqual(saved,list)
        XCTAssertEqual(list.items.count,4)
        XCTAssertTrue(list.items.allSatisfy { $0.otherScreens == true && $0.copyLimit == 30_000 })
        for entry in list.items {
            XCTAssertEqual(entry.duration,copies.duration(for:entry.target))
            XCTAssertEqual(entry.duration,entry.target.pair.room == room(3).id ? 5_000 : 30_000)
        }
        let later = try XCTUnwrap(list.items.first { $0.target == target(2) })
        let edited = try list.save(text:"Revised",when:now+120_000,matching:later.target,replacing:later,now:now+100)
        XCTAssertEqual(edited.duration,30_000)
        let prior = list
        let duplicateLast = VxSeparateCopies(targets:[target(5),target(6),target(2)])
        XCTAssertThrowsError(try list.enqueue(duplicateLast,source:target(5).pair,blocked:[],
                                              text:"Revised",when:now+5000,now:now))
        XCTAssertEqual(prior,list)
        XCTAssertThrowsError(try list.enqueue(copies,source:source.pair,blocked:[room(4).peer],
                                             text:"New text",when:now+10_000,now:now))
        XCTAssertEqual(prior,list)
    }
}
