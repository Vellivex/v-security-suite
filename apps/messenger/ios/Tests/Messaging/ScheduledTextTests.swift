// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class ScheduledTextTests: XCTestCase {
    private let owner = "@schedule-test:messenger.vellivex.com"
    private let peer = "@sample-contact:messenger.vellivex.com"
    private let session = UUID()
    private let start: Int64 = 1_880_000_000_000
    private var due: Int64 { start + 90_000 }

    private func target(owner: String? = nil, peer: String? = nil, room: String = "!one:fixture.test",
                        mine: String = "LOCAL", other: String = "REMOTE", session: UUID? = nil,
                        tag: String = "paired", continuity: String = "known", identities: String = "identities",
                        personal: Int64 = 300_000, shared: String? = "$timer", sharedDuration: Int64 = 30_000) -> VxScheduleTarget {
        let pair = VxPair(owner:owner ?? self.owner,peer:peer ?? self.peer,room:room,mine:mine,other:other,
                          tag:vxDigest(tag),continuity:vxDigest(continuity))
        return VxScheduleTarget(session:session ?? self.session,pair:pair,identities:vxDigest(identities),
                                personal:personal,sharedID:shared,sharedDuration:sharedDuration)
    }

    private func reopened(_ list: VxTextSchedule) throws -> VxTextSchedule {
        let copy = try JSONDecoder().decode(VxTextSchedule.self,from:JSONEncoder().encode(list))
        XCTAssertEqual(copy,list)
        return copy
    }

    func testForegroundDraftRotationKeepsRoomOrder() throws {
        var list = VxTextSchedule(session:session,owner:owner)
        let first = try list.save(text:"First",when:due,matching:target(),otherScreens:true,now:start)
        let next = try list.save(text:"Second",when:due+1,matching:target(),otherScreens:true,now:start)
        let third = try list.save(text:"Other room",when:due+2,matching:target(room:"!two:fixture.test"),otherScreens:true,now:start)
        XCTAssertEqual(list.next(selected:nil,now:due+1,after:first.target.pair.room),first)
        XCTAssertEqual(list.next(selected:nil,now:due+2,after:first.target.pair.room),third)
        try list.cancel(first)
        XCTAssertEqual(list.next(selected:nil,now:due+2,after:third.target.pair.room),next)
    }

    func testScheduleReservationPersistsBeforeOneAttempt() throws {
        var list = VxTextSchedule(session:session,owner:owner)
        let row = try list.save(text:"Private draft",when:due,matching:target(),now:start)
        XCTAssertFalse(String(reflecting:row).contains("Private draft"))
        XCTAssertFalse(String(describing:list).contains(peer))
        XCTAssertThrowsError(try list.reserve(row,matching:target(),now:due-1))
        let marker = try list.reserve(row,matching:target(),now:due)
        XCTAssertEqual(marker.status,.unconfirmed)
        XCTAssertNil(marker.body)
        let raw = try JSONEncoder().encode(list)
        XCTAssertNil(raw.range(of:Data("Private draft".utf8)))
        list = try reopened(list)
        XCTAssertThrowsError(try list.reserve(row,matching:target(),now:due))
        XCTAssertThrowsError(try list.reserve(marker,matching:target(),now:due))
        XCTAssertThrowsError(try list.save(text:"Replace",when:due+1,matching:target(),replacing:marker,now:due))
        XCTAssertThrowsError(try list.cancel(row))
        try list.cancel(marker)
        XCTAssertTrue(try reopened(list).items.isEmpty)
    }

    func testScheduleEditCancellationAndStaleSnapshots() throws {
        var list = VxTextSchedule(session:session,owner:owner)
        let row = try list.save(text:"First",when:due,matching:target(),now:start)
        XCTAssertThrowsError(try list.save(text:"First",when:due,matching:target(),now:start))
        XCTAssertThrowsError(try list.save(text:"Second",when:due+1,matching:target(room:"!moved"),replacing:row,now:start))
        let next = try list.save(text:"Second",when:due+1,matching:target(),replacing:row,now:start)
        XCTAssertNotEqual(row.id,next.id)
        XCTAssertEqual(next.target,row.target)
        XCTAssertThrowsError(try list.cancel(row))
        XCTAssertThrowsError(try list.reserve(row,matching:target(),now:due))
        XCTAssertThrowsError(try list.save(text:"Late",when:due+2,matching:target(),replacing:row,now:start))
        try list.cancel(next)
        list = try reopened(list)
        XCTAssertThrowsError(try list.reserve(next,matching:target(),now:due+1))
    }

    func testScheduleRejectsChangedContactSessionOrTimer() throws {
        var list = VxTextSchedule(session:session,owner:owner)
        let row = try list.save(text:"Fixed destination",when:due,matching:target(),now:start)
        XCTAssertEqual(row.target.duration,30_000)
        XCTAssertEqual(target(personal:1000).duration,1000)
        XCTAssertEqual(target(personal:0).duration,30_000)
        XCTAssertEqual(target(shared:nil,sharedDuration:0).duration,300_000)
        let changed = [target(peer:"@someone:messenger.vellivex.com"),target(owner:peer,peer:owner),
                       target(room:"!two:fixture.test"),target(session:UUID()),target(mine:"NEW"),
                       target(other:"NEW"),target(tag:"new"),target(continuity:"new"),
                       target(identities:"different"),target(personal:0),target(shared:"$new"),
                       target(sharedDuration:15_000),target(shared:nil,sharedDuration:0)]
        for other in changed {
            XCTAssertEqual(row.action(now:due,matching:other),.hold)
            XCTAssertThrowsError(try list.reserve(row,matching:other,now:due))
        }
        XCTAssertThrowsError(try list.validate(session:UUID(),owner:owner))
        XCTAssertThrowsError(try list.validate(session:session,owner:peer))
        XCTAssertTrue(list.hold { $0.target.pair.peer == peer })
        list = try reopened(list)
        XCTAssertEqual(list.items.first?.status,.held)
        XCTAssertNil(list.items.first?.body)
        XCTAssertThrowsError(try list.reserve(row,matching:target(),now:due))
    }

    func testScheduleDeadlineClockReversalAndAmbiguousMinutes() throws {
        var list = VxTextSchedule(session:session,owner:owner)
        let row = try list.save(text:"Boundary",when:due,matching:target(),now:start)
        let cutoff = due + VxScheduledText.maximumAge
        XCTAssertEqual(row.action(now:start-1,matching:target()),.hold)
        XCTAssertEqual(row.action(now:due-1,matching:target()),.wait)
        XCTAssertEqual(row.action(now:due,matching:target()),.send)
        XCTAssertEqual(row.action(now:cutoff-1,matching:target()),.send)
        XCTAssertEqual(row.action(now:cutoff,matching:target()),.hold)
        XCTAssertEqual(list.nextCleanup,cutoff)
        XCTAssertTrue(list.expire(now:cutoff))
        XCTAssertEqual(list.nextCleanup,.max)
        list = try reopened(list)
        XCTAssertThrowsError(try list.reserve(row,matching:target(),now:due))
        XCTAssertNil(list.items.first?.body)
        let zone = try XCTUnwrap(TimeZone(identifier:"Europe/London"))
        let formatter = ISO8601DateFormatter()
        for value in ["2026-10-25T00:30:00Z","2026-10-25T01:30:00Z"] {
            XCTAssertNil(VxScheduledText.minute(try XCTUnwrap(formatter.date(from:value)),zone:zone))
        }
        let normal = try XCTUnwrap(formatter.date(from:"2026-10-25T02:30:00Z"))
        XCTAssertEqual(VxScheduledText.minute(normal.addingTimeInterval(37),zone:zone),
                       Int64(normal.timeIntervalSince1970 * 1000))
    }

    func testScheduleRejectsUnsupportedPayloadsAndDuplicateStorageIDs() throws {
        var list = VxTextSchedule(session:session,owner:owner)
        for body in [""," \n ",String(repeating:"📬",count:1025),VCipherTransferTests.envelope(),
                     #"{"format":"VVAULT","version":1}"#,#"{"type":"PLCONTACT1"}"#] {
            XCTAssertThrowsError(try list.save(text:body,when:due,matching:target(),now:start))
        }
        for value: Int64 in [-1,0,start,.max] {
            XCTAssertThrowsError(try list.save(text:"Rejected",when:value,matching:target(),now:start))
        }
        for policy in [target(personal:1234),target(shared:"missing"),target(shared:nil),target(peer:owner)] {
            XCTAssertThrowsError(try list.save(text:"Rejected",when:due,matching:policy,now:start))
        }
        let row = try list.save(text:String(repeating:"📬",count:1024),when:due,matching:target(),now:start)
        var raw = try vxObject(JSONEncoder().encode(list))
        let item = try vxObject(JSONEncoder().encode(row))
        raw["items"] = [item,item]
        XCTAssertThrowsError(try JSONDecoder().decode(VxTextSchedule.self,from:vxData(raw)))
        var duplicate = item
        duplicate["id"] = UUID().uuidString
        raw["items"] = [item,duplicate]
        XCTAssertThrowsError(try JSONDecoder().decode(VxTextSchedule.self,from:vxData(raw)))
        raw["items"] = [item]
        raw["version"] = 2
        XCTAssertThrowsError(try JSONDecoder().decode(VxTextSchedule.self,from:vxData(raw)))
        for index in 1..<64 {
            try list.save(text:"Item \(index)",when:due + Int64(index),matching:target(),now:start)
        }
        XCTAssertThrowsError(try list.save(text:"Over limit",when:due,matching:target(),now:start))
        XCTAssertEqual(try reopened(list).items.count,64)
    }
}
