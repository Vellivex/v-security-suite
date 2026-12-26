// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

// These local peers use the real ratchet and sealed mailbox. No request leaves
// the test process and every account store has a disposable service identifier.
final class ScheduledDeliveryTests: XCTestCase {
    private let owner = "@schedule-test:messenger.vellivex.com"
    private let peer = "@schedule-other:messenger.vellivex.com"
    private let room = "!schedule:fixture.test"
    private let note = "fixture.test/log\n1\ncheckpoint\n\nsample\n"

    private func account() throws -> VxSession {
        try VxSession(vxData(["user_id":owner,"device_id":"LOCAL","access_token":"local-fixture-only"]))
    }

    private func chat() throws -> (VxConversation,VxConversation) {
        let tag = vxDigest("schedule fixture"), continuity = vxDigest("signed fixture")
        var a = try VxConversation(VxPair(owner:owner,peer:peer,room:room,mine:"LOCAL",other:"OTHER",
                                         tag:tag,continuity:continuity))
        var b = try VxConversation(VxPair(owner:peer,peer:owner,room:room,mine:"OTHER",other:"LOCAL",
                                         tag:tag,continuity:continuity))
        for _ in 0..<5 {
            if let packet = try a.ratchet.next() {
                a.ratchet.delivered(packet)
                _ = try b.ratchet.receive(packet,from:owner)
            }
            if let packet = try b.ratchet.next() {
                b.ratchet.delivered(packet)
                _ = try a.ratchet.receive(packet,from:peer)
            }
            if a.ratchet.ready && b.ratchet.ready { break }
        }
        _ = try a.box.provision()
        _ = try b.box.provision()
        let first = try a.box.introduction(checkpoint:note,reference:"A")
        let second = try b.box.introduction(checkpoint:note,reference:"B")
        _ = try a.box.offered(second)
        _ = try b.box.offered(first)
        a.box.posted("A")
        b.box.posted("B")
        XCTAssertTrue(a.box.ready() && b.box.ready())
        XCTAssertFalse(a.canSend)
        XCTAssertFalse(b.canSend)
        return (a,b)
    }

    func testScheduledTextStagedOnceWithoutManualRetry() throws {
        let session = try account()
        let link = VxMatrixPair(roomID:room,owner:owner,peer:peer,ownerKey:vxDigest("first"),peerKey:vxDigest("second"))
        var (source,destination) = try chat()
        XCTAssertThrowsError(try VxScheduleTarget.capture(source,account:session,link:link,reference:nil))
        try source.recordComparison(for:source.pair)
        try destination.recordComparison(for:destination.pair)
        try source.chooseTimer(300_000)
        source.timers["$shared"] = 37_000
        XCTAssertThrowsError(try VxScheduleTarget.capture(source,account:session,link:link,reference:nil))
        let target = try VxScheduleTarget.capture(source,account:session,link:link,reference:"$shared")
        XCTAssertEqual(target.duration,37_000)
        let changed = VxMatrixPair(roomID:room,owner:owner,peer:peer,ownerKey:link.ownerKey,peerKey:vxDigest("other"))
        XCTAssertNotEqual(try VxScheduleTarget.capture(source,account:session,link:changed,reference:"$shared"),target)
        let earlier = vxNow()-2_000
        var list = VxTextSchedule(session:session.id,owner:owner)
        let sample = "Synthetic scheduled message"
        let entry = try list.save(text:sample,when:earlier+1_000,matching:target,now:earlier)
        let another = try VxConversation.text("Unrelated",timer:target.duration)
        var wrong = source
        try wrong.queue(another,checkpoint:note,requiresHardened:false)
        let unrelated = try XCTUnwrap(wrong.box.pending())
        XCTAssertThrowsError(try wrong.reservedScheduleState(unrelated,expected:entry,now:vxNow()))
        try source.queue(VxConversation.text(sample,timer:target.duration),checkpoint:note,requiresHardened:false)
        let message = try XCTUnwrap(source.box.pending())
        XCTAssertEqual(message.expires-message.at,37_000)
        XCTAssertNil(message.body.range(of:Data(sample.utf8)))
        let saved = try source.reservedScheduleState(message,expected:entry,now:vxNow())
        let marker = try list.reserve(entry,matching:target,now:vxNow())
        let bytes = try JSONEncoder().encode(saved)
        var restored = try JSONDecoder().decode(VxConversation.self,from:bytes)
        XCTAssertEqual(restored.scheduledPacket,message.body)
        XCTAssertNil(restored.pendingLine)
        XCTAssertNil(restored.box.pending())
        XCTAssertTrue(restored.receipts.isEmpty)
        XCTAssertFalse(restored.hasPending)
        XCTAssertTrue(restored.pendingExpired(vxNow()))
        restored.expire(vxNow())
        XCTAssertNil(restored.scheduledPacket)
        XCTAssertTrue(restored.canSend)
        XCTAssertThrowsError(try list.reserve(entry,matching:target,now:vxNow()))
        let post = try vxObject(message.body)
        let packet = try vxData(["messages":[["id":message.id,"data":vxText(post,"data",limit:100_000)]],
                                 "more":false] as VXJSON)
        let poll = try XCTUnwrap(destination.box.poll())
        let accepted = try XCTUnwrap(destination.box.receive(packet,request:poll,ratchet:&destination.ratchet) {
            XCTAssertEqual($0,self.note)
        })
        let received = try XCTUnwrap(accepted.messages.first)
        let row = VxLine(id:received.eventID,own:false,body:received.content,at:received.at,expires:received.expires)
        XCTAssertEqual(row.text,sample)
        XCTAssertEqual(row.expires-row.at,target.duration)
        try source.submitted(message,at:vxNow())
        XCTAssertEqual(source.receipts.first?.text,sample)
        XCTAssertNil(source.scheduledPacket)
        try list.cancel(marker)
        XCTAssertTrue(list.items.isEmpty)
    }

    func testForegroundOnlyScheduleRequiresExplicitChoiceTrustedRoomAndCurrentSession() throws {
        var session = try account()
        var source = try chat().0
        try source.recordComparison(for:source.pair)
        let link = VxMatrixPair(roomID:room,owner:owner,peer:peer,ownerKey:vxDigest("abc"),peerKey:vxDigest("xyz"))
        let target = try VxScheduleTarget.capture(source,account:session,link:link,reference:nil)
        let trusted = VxMatrixRoom(id:room,title:"",peer:peer,invited:false,trusted:true)
        let now = vxNow()
        var list = VxTextSchedule(session:session.id,owner:owner)
        let old = try list.save(text:"Legacy",when:now,matching:target,now:now-1000)
        let before = try JSONDecoder().decode(VxTextSchedule.self,from:JSONEncoder().encode(list))
        XCTAssertNil(before.next(selected:nil,now:now))
        XCTAssertEqual(before.next(selected:room,now:now),old)
        XCTAssertThrowsError(try old.requireForegroundRoute(selected:nil,rooms:[trusted],blocked:[],session:session,now:now))
        let chosen = try list.save(text:"Legacy",when:now,matching:target,replacing:old,otherScreens:true,now:now-500)
        let reopened = try JSONDecoder().decode(VxTextSchedule.self,from:JSONEncoder().encode(list))
        XCTAssertEqual(reopened.next(selected:nil,now:now),chosen)
        XCTAssertNoThrow(try chosen.requireForegroundRoute(selected:nil,rooms:[trusted],blocked:[],session:session,now:now))
        XCTAssertNoThrow(try chosen.requireForegroundRoute(selected:"!other",rooms:[trusted],blocked:[],session:session,now:now))
        XCTAssertThrowsError(try chosen.requireForegroundRoute(selected:room,rooms:[trusted],blocked:[],session:session,now:now))
        XCTAssertThrowsError(try chosen.requireForegroundRoute(selected:nil,rooms:[trusted],blocked:[peer],session:session,now:now))
        XCTAssertThrowsError(try chosen.requireForegroundRoute(selected:nil,rooms:[trusted],blocked:[],session:session,now:now-1))
        XCTAssertThrowsError(try chosen.requireForegroundRoute(selected:nil,rooms:[trusted],blocked:[],session:account(),now:now))
        let invalidRooms: [[VxMatrixRoom]] = [[],[trusted,trusted],[VxMatrixRoom(id:room,title:"",peer:owner,invited:false,trusted:true)],
                      [VxMatrixRoom(id:room,title:"",peer:peer,invited:true,trusted:true)],
                      [VxMatrixRoom(id:room,title:"",peer:peer,invited:false,trusted:false)]]
        for rooms in invalidRooms {
            XCTAssertThrowsError(try chosen.requireForegroundRoute(selected:nil,rooms:rooms,blocked:[],session:session,now:now))
        }
        session.maximumProtection = true
        XCTAssertThrowsError(try chosen.requireForegroundRoute(selected:nil,rooms:[trusted],blocked:[],session:session,now:now))
        session.maximumProtection = false
        session.conflict = true
        XCTAssertThrowsError(try chosen.requireForegroundRoute(selected:nil,rooms:[trusted],blocked:[],session:session,now:now))
    }

    func testSeparateTextReservationCannotUseLongerRecipientTimer() throws {
        let session = try account()
        let link = VxMatrixPair(roomID:room,owner:owner,peer:peer,ownerKey:vxDigest("first"),peerKey:vxDigest("second"))
        for timer: Int64 in [0,300_000,37_000] {
            var source = try chat().0
            try source.recordComparison(for:source.pair)
            let target = try VxScheduleTarget.capture(source,account:session,link:link,reference:nil)
            let now = vxNow(), sample = "Synthetic separate copy"
            var schedule = VxTextSchedule(session:session.id,owner:owner)
            let draft = try schedule.save(text:sample,when:now-1_000,matching:target,otherScreens:true,
                                          copyLimit:37_000,now:now-2_000)
            try source.queue(VxConversation.text(sample,timer:timer),checkpoint:note,requiresHardened:false)
            let mail = try XCTUnwrap(source.box.pending())
            if timer == draft.duration {
                XCTAssertNoThrow(try source.reservedScheduleState(mail,expected:draft,now:vxNow()))
            } else {
                XCTAssertThrowsError(try source.reservedScheduleState(mail,expected:draft,now:vxNow()))
            }
        }
    }

    func testScheduleUsesOnlyEncryptedAccountStorage() throws {
        let store = VxStore(service:"com.vellivex.iphone.xctest."+UUID().uuidString)
        let account = try account()
        defer { try? store.erase(account) }
        try store.save(account,fresh:true)
        let pair = VxPair(owner:owner,peer:peer,room:room,mine:"LOCAL",other:"OTHER",tag:vxDigest("tag"),
                          continuity:vxDigest("continuity"))
        let target = VxScheduleTarget(session:account.id,pair:pair,identities:vxDigest("identity"),
                                       personal:0,sharedID:nil,sharedDuration:0)
        var list = VxTextSchedule(session:account.id,owner:owner)
        let draft = "Scheduled local storage test"
        let row = try list.save(text:draft,when:vxNow()+120_000,matching:target,now:vxNow())
        try store.write(list,key:VxTextSchedule.key,session:account)
        XCTAssertEqual(try store.load(VxTextSchedule.self,key:VxTextSchedule.key,session:account),list)
        let directory = try store.directory(account)
        let files = try FileManager.default.contentsOfDirectory(at:directory,includingPropertiesForKeys:nil)
            .filter { $0.pathExtension == "vx" }
        XCTAssertEqual(files.count,1)
        let bytes = try Data(contentsOf:XCTUnwrap(files.first))
        for field in [draft,owner,peer,room] { XCTAssertNil(bytes.range(of:Data(field.utf8))) }
        try list.cancel(row)
        try store.write(list,key:VxTextSchedule.key,session:account)
        XCTAssertEqual(try store.load(VxTextSchedule.self,key:VxTextSchedule.key,session:account)?.items,[])
        try store.erase(account)
        XCTAssertFalse(FileManager.default.fileExists(atPath:directory.path))
        XCTAssertThrowsError(try store.write(list,key:VxTextSchedule.key,session:account))
    }
}
