// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

private let a = "@test-host:messenger.vellivex.com"
private let b = "@test-writer:messenger.vellivex.com"
private let c = "@test-reader:messenger.vellivex.com"
private let now: Int64 = 1_880_000_000_000
private let until = now + 90_000

private func reopened(_ book: VxRosterBook) throws -> VxRosterBook {
    let copy = try JSONDecoder().decode(VxRosterBook.self,from:JSONEncoder().encode(book))
    XCTAssertEqual(copy,book)
    return copy
}

private func first(_ source: VxRosterBook, _ peer: String) throws -> VxRosterDelivery {
    try XCTUnwrap(source.nextOutgoing(now:now).first { $0.peer == peer })
}

private func move(_ source: inout VxRosterBook, _ destination: inout VxRosterBook) throws {
    let item = try first(source,destination.owner)
    XCTAssertTrue(source.current(item,now:now))
    XCTAssertTrue(try destination.receive(sender:source.owner,content:item.content,now:now))
    XCTAssertTrue(try source.delivered(item,now:now))
    XCTAssertFalse(source.current(item,now:now))
    destination = try reopened(destination)
}

private func joined() throws -> (VxRosterBook,VxRosterBook,VxRosterBook,String) {
    var host = try VxRosterBook(owner:a), writer = try VxRosterBook(owner:b), reader = try VxRosterBook(owner:c)
    let id = try host.create(title:"Private team",peers:[b,c])
    try move(&host,&writer)
    try move(&host,&reader)
    try writer.accept(id)
    try reader.accept(id)
    try move(&writer,&host)
    try move(&reader,&host)
    try move(&host,&writer)
    try move(&host,&reader)
    try move(&writer,&host)
    try move(&reader,&host)
    XCTAssertEqual(host.pendingCount(now:now),0)
    XCTAssertEqual(host.groups(now:now).first?.awaiting,[])
    return (host,writer,reader,id)
}

private func changed(_ item: VxRosterDelivery, edit: (inout VXJSON) throws -> Void) throws -> Data {
    var outer = try vxObject(item.content)
    var fields = try XCTUnwrap(outer[VxRosterBook.field] as? VXJSON)
    try edit(&fields)
    outer[VxRosterBook.field] = fields
    return try vxData(outer)
}

final class RosterTests: XCTestCase {
    func testAndroidRosterLifetimeExpiresWithoutExtendingEarlierMessages() throws {
        var (host,writer,_,id) = try joined()
        let end = now + VxRosterBook.lifetime
        XCTAssertEqual(end-now,2_419_200_000)
        try host.post(id,content:VxRosterBook.text("Short"),now:now,expires:until)
        try move(&host,&writer)
        try host.post(id,content:VxRosterBook.text("Default"),now:now,expires:end)
        try move(&host,&writer)
        XCTAssertThrowsError(try host.post(id,content:VxRosterBook.text("Long"),now:now,expires:end+1))
        XCTAssertEqual(writer.groups(now:until-1).first?.messages.count,2)
        XCTAssertEqual(writer.groups(now:until).first?.messages.count,1)
        XCTAssertEqual(writer.groups(now:end-1).first?.messages.first?.text,"Default")
        XCTAssertEqual(writer.groups(now:end).first?.messages.count,0)
    }

    func testGroupCallVerifiesPairAndRequiresLargerRosterClaim() throws {
        let two = [a:Data(repeating:1,count:32).base64EncodedString(),
                   b:Data(repeating:2,count:32).base64EncodedString()]
        var larger = two
        larger[c] = Data(repeating:3,count:32).base64EncodedString()
        let pair = VxRosterKeyCheck()
        XCTAssertTrue(pair.permitsCall(members:[a,b],verified:two))
        XCTAssertFalse(pair.permitsCall(members:[a,c],verified:two))
        XCTAssertFalse(pair.permitsCall(members:[a,b],verified:larger))
        XCTAssertFalse(pair.permitsCall(members:[a,b,c],verified:larger))
        XCTAssertFalse(VxRosterKeyCheck(different:true).permitsCall(members:[a,b],verified:two))
        var duplicate = two
        duplicate[b] = String(try XCTUnwrap(two[a]).dropLast())
        XCTAssertFalse(pair.permitsCall(members:[a,b],verified:duplicate))
        XCTAssertTrue(VxRosterKeyCheck(available:true).permitsCall(members:[a,c,b],verified:larger))
        XCTAssertFalse(VxRosterKeyCheck(available:true,different:true).permitsCall(members:[a,b,c],verified:larger))
    }

    func testRosterBoundedNamesAndReservations() throws {
        var host = try VxRosterBook(owner:a)
        for name in ["", "Vellivex group", "com.vellivex.notes.v1", "first\nsecond", "bad\u{202e}name",
                     String(repeating:"🚀",count:31)] {
            XCTAssertThrowsError(try host.create(title:name,peers:[b]))
        }
        for list in [[],[a],[c,c],["@foreign:wrong.test"],["@space here:messenger.vellivex.com"]] {
            XCTAssertThrowsError(try host.create(title:"Team",peers:list))
        }
        let peers = (1...99).map { "@sample\($0):messenger.vellivex.com" }
        XCTAssertThrowsError(try host.create(title:"Team",peers:peers + [b]))
        let id = try host.create(title:" Team ",peers:peers)
        XCTAssertEqual(host.groups(now:now).first?.title,"Team")
        XCTAssertThrowsError(try host.invite(id,peer:b))
        XCTAssertThrowsError(try host.post(id,content:VxRosterBook.text("No members"),now:now,expires:until))
        let deliveries = try host.nextOutgoing(now:now)
        XCTAssertEqual(Set(deliveries.map(\.peer)),Set(peers))
        XCTAssertEqual(Set(deliveries.map(\.id)).count,99)
        XCTAssertTrue(try host.delivered(deliveries,now:now))
        XCTAssertEqual(try reopened(host).pendingCount(now:now),0)
    }

    func testRosterProtectionSurvivesInterruptionsAndStaysLocal() throws {
        let (_,sender,_,id) = try joined()
        var writer = sender
        try writer.post(id,content:VxRosterBook.text("Protected"),now:now,expires:until,requiresHardened:true)
        try writer.post(id,content:VxRosterBook.text("Normal"),now:now,expires:until+100)
        writer = try reopened(writer)
        let item = try first(writer,c)
        XCTAssertTrue(item.requiresHardened)
        XCTAssertFalse(String(decoding:item.content,as:UTF8.self).contains("requiresHardened"))
        XCTAssertTrue(try writer.delivered(item,now:now))
        writer = try reopened(writer)
        XCTAssertTrue(try first(writer,a).requiresHardened)
        XCTAssertFalse(try first(writer,c).requiresHardened)
        try writer.prune(now:until)
        XCTAssertFalse(try first(writer,a).requiresHardened)
    }

    func testRosterAuthenticatesEveryCopyAndDeadline() throws {
        var (host,writer,reader,id) = try joined()
        try writer.post(id,content:VxRosterBook.text("No forwarding"),now:now,expires:until)
        let item = try first(writer,c)
        XCTAssertEqual(item.authority,a)
        XCTAssertEqual(item.directGroup,id)
        XCTAssertEqual(try VxRosterBook.expiry(item.content,now:now),until)
        XCTAssertFalse(try reader.receive(sender:a,content:item.content,now:now))
        XCTAssertFalse(try host.receive(sender:b,content:item.content,now:now))
        for (key,value): (String,Any) in [("to",a),("from",a),("version",2),("version",true),("kind","relay"),
                                         ("revision",1),("admission",4),("ticket",1),("extra","text")] {
            let damaged = try changed(item) { $0[key] = value }
            XCTAssertTrue(VxRosterBook.recognizes(damaged))
            XCTAssertFalse(try reader.receive(sender:b,content:damaged,now:now))
        }
        for (key,value): (String,Any) in [("sender",a),("at",now+300_001),("expires",now),
                                         ("sequence",0),("sequence",false),("expires",Int64.max)] {
            let damaged = try changed(item) { fields in
                var post = try XCTUnwrap(fields["post"] as? VXJSON)
                post[key] = value
                fields["post"] = post
            }
            XCTAssertFalse(try reader.receive(sender:b,content:damaged,now:now))
        }
        try move(&writer,&reader)
        XCTAssertFalse(try reader.receive(sender:b,content:item.content,now:now))
        XCTAssertEqual(reader.groups(now:now).first?.messages.first?.text,"No forwarding")
        XCTAssertEqual(writer.groups(now:now).first?.messages.first?.confirmed,false)
        XCTAssertEqual(writer.groups(now:now).first?.unsent,[a])
        XCTAssertEqual(host.groups(now:now).first?.messages.count,0)
        try move(&writer,&host)
        XCTAssertEqual(writer.groups(now:now).first?.messages.first?.confirmed,true)
        XCTAssertEqual(host.pendingCount(now:now),0)
        XCTAssertThrowsError(try VxRosterBook.expiry(item.content,now:until))
        try reader.prune(now:until)
        reader = try reopened(reader)
        XCTAssertTrue(reader.groups(now:now)[0].messages.isEmpty)
        XCTAssertFalse(try reader.receive(sender:b,content:item.content,now:now))
    }

    func testRosterFuturePostWaitsForExactSnapshotAndRetry() throws {
        var host = try VxRosterBook(owner:a), writer = try VxRosterBook(owner:b), reader = try VxRosterBook(owner:c)
        let id = try host.create(title:"Order",peers:[b,c])
        try move(&host,&reader)
        try move(&host,&writer)
        try reader.accept(id)
        try move(&reader,&host)
        try move(&host,&reader)
        try move(&reader,&host)
        try writer.accept(id)
        try move(&writer,&host)
        try move(&host,&writer)
        try move(&writer,&host)
        try writer.post(id,content:VxRosterBook.text("Race"),now:now,expires:until)
        let held = try first(writer,c)
        try move(&writer,&reader)
        XCTAssertTrue(reader.groups(now:now)[0].messages.isEmpty)
        XCTAssertFalse(try reader.receive(sender:b,content:held.content,now:now))
        let state = try first(host,c)
        let swapped = try changed(state) { $0["tickets"] = [2,1,2] }
        XCTAssertFalse(try reader.receive(sender:a,content:swapped,now:now))
        try move(&host,&reader)
        XCTAssertEqual(reader.groups(now:now)[0].messages.first?.text,"Race")
        let stale = try first(reader,a)
        XCTAssertTrue(try reader.delivered(stale,now:now))
        try host.retryRoster(id)
        let retry = try first(host,c)
        let altered = try changed(retry) { packet in
            var seats = try XCTUnwrap(packet["members"] as? [String])
            seats[1] = "r" + seats[1].dropFirst()
            packet["members"] = seats
        }
        XCTAssertFalse(try reader.receive(sender:a,content:altered,now:now))
        try move(&host,&reader)
        try move(&reader,&host)
        XCTAssertFalse(try host.receive(sender:c,content:stale.content,now:now))
        XCTAssertTrue(host.groups(now:now)[0].awaiting.isEmpty)
    }

    func testRosterRevocationAndRejoinNeedFreshConsent() throws {
        var (host,writer,reader,id) = try joined()
        try writer.post(id,content:VxRosterBook.text("Original audience"),now:now,expires:until)
        let held = try first(writer,c)
        try host.remove(id,peer:c)
        let revoke = try first(host,c)
        try move(&host,&writer)
        XCTAssertFalse(writer.current(held,now:now))
        XCTAssertEqual(writer.groups(now:now)[0].messages.first?.uncertain,true)
        try move(&host,&reader)
        XCTAssertTrue(reader.groups(now:now).isEmpty)
        try host.invite(id,peer:c)
        let invite = try first(host,c)
        try move(&host,&reader)
        XCTAssertEqual(reader.groups(now:now)[0].status,.invited)
        XCTAssertFalse(try reader.receive(sender:b,content:held.content,now:now))
        XCTAssertFalse(try reader.receive(sender:a,content:revoke.content,now:now))
        try reader.accept(id)
        try move(&reader,&host)
        try move(&host,&reader)
        XCTAssertFalse(try reader.receive(sender:a,content:invite.content,now:now))
        XCTAssertFalse(try reader.receive(sender:b,content:held.content,now:now))
        XCTAssertTrue(reader.groups(now:now)[0].messages.isEmpty)
        try reader.leave(id)
        reader = try reopened(reader)
        XCTAssertFalse(try reader.receive(sender:a,content:invite.content,now:now))
        try move(&reader,&host)
        XCTAssertFalse(host.groups(now:now)[0].members.contains(c))
    }

    func testRosterDelegatedPermissionsBindReviewedRevision() throws {
        var (host,writer,reader,id) = try joined()
        XCTAssertThrowsError(try writer.admin(id,peer:c,value:true))
        XCTAssertThrowsError(try writer.remove(id,peer:c))
        try host.admin(id,peer:b,value:true)
        try move(&host,&writer)
        try move(&host,&reader)
        try move(&writer,&host)
        try move(&reader,&host)
        XCTAssertThrowsError(try writer.readOnly(id,peer:a,value:true))
        try writer.readOnly(id,peer:c,value:true)
        let request = try first(writer,a)
        let tampered = try changed(request) { $0["subject"] = a }
        XCTAssertFalse(try host.receive(sender:b,content:tampered,now:now))
        try move(&writer,&host)
        XCTAssertFalse(try host.receive(sender:b,content:request.content,now:now))
        try move(&host,&reader)
        XCTAssertFalse(reader.groups(now:now)[0].canPost(c))
        XCTAssertThrowsError(try reader.post(id,content:VxRosterBook.text("Refused"),now:now,expires:until))
        try move(&host,&writer)
        try move(&writer,&host)
        try writer.remove(id,peer:c)
        let delayed = try first(writer,a)
        try host.admin(id,peer:b,value:false)
        XCTAssertFalse(try host.receive(sender:b,content:delayed.content,now:now))
        XCTAssertTrue(host.groups(now:now)[0].members.contains(c))
    }

    func testRosterBlockConsumesReplayAndCancelsOutbox() throws {
        var (_,writer,reader,id) = try joined()
        try writer.post(id,content:VxRosterBook.text("Held"),now:now,expires:until)
        let held = try first(writer,a)
        try reader.post(id,content:VxRosterBook.text("Blocked"),now:now,expires:until)
        let blocked = try first(reader,b)
        try writer.applyBlocks([c])
        XCTAssertTrue(writer.groups(now:now)[0].paused)
        XCTAssertTrue(try writer.nextOutgoing(now:now).isEmpty)
        XCTAssertTrue(try writer.receive(sender:c,content:blocked.content,now:now))
        writer = try reopened(writer)
        try writer.applyBlocks([])
        XCTAssertFalse(try writer.receive(sender:c,content:blocked.content,now:now))
        XCTAssertFalse(writer.current(held,now:now))
        XCTAssertEqual(writer.groups(now:now)[0].messages.map(\.sender),[b])
        XCTAssertTrue(writer.groups(now:now)[0].messages[0].uncertain)
    }
}

extension RosterTests {
    func testRosterMismatchHoldsAcrossExpiryAndRestart() throws {
        var (host,writer,reader,id) = try joined()
        let keys = Dictionary(uniqueKeysWithValues:[a,b,c].enumerated().map { index,user in
            (user,String(Data(repeating:UInt8(index+1),count:32).base64EncodedString().dropLast()))
        })
        var divergent = keys
        divergent[a] = String(Data(repeating:10,count:32).base64EncodedString().dropLast())
        let revision = reader.groups(now:now)[0].revision
        try reader.post(id,content:VxRosterBook.text("Waiting"),now:now,expires:until,keys:keys)
        let unsent = try first(reader,a)
        try writer.post(id,content:VxRosterBook.text("Compare"),now:now,expires:until,keys:divergent)
        let copy = try first(writer,c)
        let wrong = try changed(copy) { packet in
            var post = try XCTUnwrap(packet["post"] as? VXJSON)
            var body = try XCTUnwrap(post["body"] as? VXJSON)
            var claim = try XCTUnwrap(body[VxRosterClaim.field] as? VXJSON)
            claim["rev"] = revision + 1
            body[VxRosterClaim.field] = claim
            post["body"] = body
            packet["post"] = post
        }
        XCTAssertFalse(try reader.receive(sender:b,content:wrong,now:now))
        try move(&writer,&reader)
        let incomplete = try reader.checkKeys(id,revision:revision,keys:[:],now:now)
        XCTAssertFalse(incomplete.available || incomplete.different)
        let conflict = try reader.checkKeys(id,revision:revision,keys:keys,now:now)
        XCTAssertTrue(conflict.available && conflict.different)
        XCTAssertFalse(reader.current(unsent,now:now))
        XCTAssertTrue(reader.groups(now:now)[0].keyConflict)
        XCTAssertThrowsError(try reader.post(id,content:VxRosterBook.text("No"),now:now,expires:until))
        try reader.prune(now:until)
        reader = try reopened(reader)
        XCTAssertTrue(try reader.checkKeys(id,revision:revision,keys:[:],now:until).different)
        try host.readOnly(id,peer:b,value:true)
        try move(&host,&reader)
        XCTAssertFalse(reader.groups(now:now)[0].keyConflict)
        XCTAssertFalse(reader.current(unsent,now:now))
    }

    func testRosterReactionOrderingWithdrawalAndExpiredQuotes() throws {
        var (host,writer,reader,id) = try joined()
        let targetExpiry = now + 10_000
        try host.post(id,content:VxRosterBook.text("Original"),now:now,expires:targetExpiry)
        try move(&host,&reader)
        try move(&host,&writer)
        let target = try XCTUnwrap(writer.groups(now:now).first?.messages.first)
        XCTAssertThrowsError(try VxRosterBook.reaction(target,emoji:"not emoji"))
        let like = try VxRosterBook.reaction(target,emoji:"👍🏽")
        XCTAssertThrowsError(try writer.post(id,content:like,now:now,expires:until))
        try writer.post(id,content:like,now:now,expires:targetExpiry)
        let earlier = try first(writer,c)
        XCTAssertTrue(try writer.delivered(earlier,now:now))
        try writer.post(id,content:VxRosterBook.reaction(target,emoji:"🎈"),now:now,expires:targetExpiry)
        try move(&writer,&reader)
        XCTAssertTrue(try reader.receive(sender:b,content:earlier.content,now:now))
        XCTAssertEqual(reader.groups(now:now)[0].messages.first?.reactions,[b:"🎈"])
        try writer.post(id,content:VxRosterBook.reaction(target,emoji:""),now:now,expires:targetExpiry)
        try move(&writer,&reader)
        XCTAssertTrue(reader.groups(now:now)[0].messages[0].reactions.isEmpty)
        let reply = try VxRosterBook.text("Response",replyTo:target)
        XCTAssertFalse(String(decoding:reply,as:UTF8.self).contains("Original"))
        try writer.post(id,content:reply,now:now,expires:until)
        try move(&writer,&reader)
        XCTAssertEqual(reader.groups(now:now)[0].messages.last?.quote,target.id)
        XCTAssertThrowsError(try writer.post(id,content:reply,now:targetExpiry,expires:until))
        try reader.prune(now:targetExpiry)
        let visible = try reopened(reader).groups(now:targetExpiry)[0].messages
        XCTAssertEqual(visible.map(\.text),["Response"])
        XCTAssertNil(visible.first?.quote)
    }

    func testRosterCallRequiresExactAudienceAndOneSubmission() throws {
        var (host,writer,_,id) = try joined()
        let group = writer.groups(now:now)[0]
        let scope = try PrivateCallInvite.scope(group:id,creator:a,members:group.members,revision:group.revision)
        let wrong = try PrivateCallInvite.scope(group:id,creator:a,members:[a,b],revision:group.revision)
        let bad = try PrivateCallInvite.make(scope:wrong,video:false,now:now)
        XCTAssertThrowsError(try writer.post(id,content:bad.content(),now:now,expires:bad.expires))
        let call = try PrivateCallInvite.make(scope:scope,video:true,now:now)
        XCTAssertThrowsError(try writer.post(id,content:call.content(),now:now,expires:call.expires-1))
        try writer.post(id,content:call.content(),now:now,expires:call.expires)
        let held = try first(writer,c)
        XCTAssertFalse(call.fits(writer.groups(now:now)[0],owner:b,now:now))
        try move(&writer,&host)
        XCTAssertTrue(call.fits(writer.groups(now:now)[0],owner:b,now:now))
        XCTAssertTrue(call.fits(host.groups(now:now)[0],owner:a,now:now))
        XCTAssertFalse(writer.groups(now:now)[0].messages[0].canRespond)
        XCTAssertNil(writer.groups(now:now)[0].messages[0].text)
        try host.remove(id,peer:c)
        try move(&host,&writer)
        XCTAssertFalse(writer.current(held,now:now))
        XCTAssertFalse(call.fits(writer.groups(now:now)[0],owner:b,now:now))
    }

    func testRosterMediaRequiresStrictDescriptorAndFiniteExpiry() throws {
        var (_,writer,reader,id) = try joined()
        func b64(_ count: Int) -> String {
            Data(repeating:1,count:count).base64EncodedString().replacingOccurrences(of:"=",with:"")
        }
        let file: VXJSON = ["v":"v2","url":"mxc://messenger.vellivex.com/sample",
            "key":["kty":"oct","alg":"A256CTR","k":b64(32),"ext":true,"key_ops":["encrypt","decrypt"]] as VXJSON,
            "iv":b64(16),"hashes":["sha256":b64(32)]]
        var content: VXJSON = ["msgtype":"m.image","body":"Photo","filename":"photo.jpg","file":file,
                               "info":["mimetype":"image/jpeg","size":15] as VXJSON]
        let media = try vxData(content)
        XCTAssertThrowsError(try writer.post(id,content:media,now:now,expires:now))
        XCTAssertThrowsError(try writer.post(id,content:media,now:now,expires:.max))
        XCTAssertThrowsError(try writer.post(id,content:media,now:now,expires:now+VxRosterBook.lifetime+1))
        for field in [VxRosterBook.field,"com.vellivex.timed_text","com.vellivex.view_once","url"] {
            content[field] = "mixed"
            XCTAssertThrowsError(try writer.post(id,content:vxData(content),now:now,expires:until))
            content.removeValue(forKey:field)
        }
        try writer.post(id,content:media,now:now,expires:until)
        try move(&writer,&reader)
        let row = try XCTUnwrap(reader.groups(now:now)[0].messages.first)
        XCTAssertNil(row.text)
        XCTAssertEqual(try StudioAttachment.descriptor(row.content,server:"messenger.vellivex.com").byteCount,15)
        XCTAssertTrue(reader.groups(now:until)[0].messages.isEmpty)
        XCTAssertTrue(try writer.nextOutgoing(now:until).isEmpty)
        try writer.prune(now:until)
        XCTAssertEqual(try reopened(writer).pendingCount(now:now),0)
    }

    func testRosterStoragePressurePreservesQueueAndRevocations() throws {
        var (host,_,_,id) = try joined()
        let sample = try VxRosterBook.text(String(repeating:"x",count:8_192))
        var filled = false
        for _ in 0..<100 {
            let previous = host
            do { try host.post(id,content:sample,now:now,expires:until) }
            catch VxFailure.size {
                filled = true
                XCTAssertEqual(previous,host)
                break
            }
        }
        XCTAssertTrue(filled)
        let stale = try first(host,c)
        try host.remove(id,peer:c)
        XCTAssertFalse(host.current(stale,now:now))
        let revoke = try first(reopened(host),c)
        let command = try XCTUnwrap(vxObject(revoke.content)[VxRosterBook.field] as? VXJSON)
        XCTAssertEqual(command["kind"] as? String,"revoke")
    }

    func testRosterHundredSeatsAndIndependentFanout() throws {
        let peers = (1...99).map { "@participant\($0):messenger.vellivex.com" }
        var host = try VxRosterBook(owner:a)
        let id = try host.create(title:"Full group",peers:peers)
        let invitations = try host.nextOutgoing(now:now)
        XCTAssertTrue(try host.delivered(invitations,now:now))
        var guests = [String:VxRosterBook]()
        for delivery in invitations {
            var guest = try VxRosterBook(owner:delivery.peer)
            XCTAssertTrue(try guest.receive(sender:a,content:delivery.content,now:now))
            try guest.accept(id)
            let response = try first(guest,a)
            XCTAssertTrue(try host.receive(sender:delivery.peer,content:response.content,now:now))
            XCTAssertTrue(try guest.delivered(response,now:now))
            guests[delivery.peer] = guest
        }
        let states = try host.nextOutgoing(now:now)
        XCTAssertEqual(states.count,99)
        XCTAssertTrue(try host.delivered(states,now:now))
        for delivery in states {
            var guest = try XCTUnwrap(guests[delivery.peer])
            XCTAssertTrue(try guest.receive(sender:a,content:delivery.content,now:now))
            let ack = try first(guest,a)
            XCTAssertTrue(try host.receive(sender:delivery.peer,content:ack.content,now:now))
            XCTAssertTrue(try guest.delivered(ack,now:now))
            guests[delivery.peer] = guest
        }
        XCTAssertTrue(host.groups(now:now)[0].awaiting.isEmpty)
        var author = try XCTUnwrap(guests[peers[0]])
        try author.post(id,content:VxRosterBook.text("Independent"),now:now,expires:until)
        let copies = try author.nextOutgoing(now:now)
        XCTAssertEqual(copies.count,99)
        XCTAssertEqual(Set(copies.map(\.peer)),Set(peers.dropFirst()+[a]))
        XCTAssertTrue(try author.delivered(copies,now:now))
        XCTAssertTrue(author.groups(now:now)[0].messages[0].confirmed)
    }
}

extension RosterTests {
    func testRosterReplayWindowSurvivesReorderingAndRestart() throws {
        var (_,writer,reader,id) = try joined()
        try writer.post(id,content:VxRosterBook.text("Window"),now:now,expires:until)
        let delivery = try first(writer,c)
        func sequence(_ number: Int64) throws -> Data {
            try changed(delivery) { packet in
                var post = try XCTUnwrap(packet["post"] as? VXJSON)
                post["id"] = UUID().uuidString.lowercased()
                post["sequence"] = number
                packet["post"] = post
            }
        }
        XCTAssertTrue(try reader.receive(sender:b,content:sequence(80),now:now))
        XCTAssertTrue(try reader.receive(sender:b,content:sequence(17),now:now))
        reader = try reopened(reader)
        XCTAssertFalse(try reader.receive(sender:b,content:sequence(16),now:now))
        XCTAssertFalse(try reader.receive(sender:b,content:sequence(17),now:now))
        XCTAssertFalse(try reader.receive(sender:b,content:sequence(80),now:now))
        XCTAssertTrue(try reader.receive(sender:b,content:sequence(79),now:now))
        XCTAssertTrue(try reader.receive(sender:b,content:sequence(150),now:now))
        XCTAssertFalse(try reader.receive(sender:b,content:sequence(81),now:now))
    }

    func testRosterMasterKeysAreCanonicalUniqueAndNeverShared() throws {
        var (_,writer,reader,id) = try joined()
        var keys = Dictionary(uniqueKeysWithValues:[a,b,c].enumerated().map { index,user in
            (user,Data(repeating:UInt8(index+1),count:32).base64EncodedString())
        })
        try writer.post(id,content:VxRosterBook.text("Member keys"),now:now,expires:until,keys:keys)
        let item = try first(writer,c)
        let wire = String(decoding:item.content,as:UTF8.self)
        for key in keys.values { XCTAssertFalse(wire.contains(key)) }
        try move(&writer,&reader)
        let revision = reader.groups(now:now)[0].revision
        let result = try reader.checkKeys(id,revision:revision,keys:keys,now:now)
        XCTAssertEqual(result.matching,1)
        keys[a] = keys[b].map { String($0.dropLast()) }
        XCTAssertThrowsError(try reader.checkKeys(id,revision:revision,keys:keys,now:now))
        keys[a] = "unverified"
        XCTAssertThrowsError(try reader.checkKeys(id,revision:revision,keys:keys,now:now))
    }
}
