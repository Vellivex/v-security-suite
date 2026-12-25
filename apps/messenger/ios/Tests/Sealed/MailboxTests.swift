// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class MailboxTests: XCTestCase {
    private let note = "fixture.test/log\n1\ncheckpoint\n\nsample\n"

    private func connect() throws -> (VxMailbox, VxMailbox) {
        var a = VxMailbox(), b = VxMailbox()
        let local = try vxObject(a.provision()), remote = try vxObject(b.provision())
        let first = try a.introduction(checkpoint: note, reference: "a")
        let second = try b.introduction(checkpoint: note, reference: "b")
        XCTAssertFalse(String(decoding: first, as: UTF8.self).contains(try vxText(local, "read")))
        XCTAssertFalse(String(decoding: second, as: UTF8.self).contains(try vxText(remote, "read")))
        XCTAssertEqual(try a.offered(second), note)
        XCTAssertEqual(try b.offered(first), note)
        a.posted("stale")
        XCTAssertFalse(a.ready())
        b.posted("b")
        a.posted("a")
        XCTAssertTrue(a.ready())
        XCTAssertTrue(b.ready())
        return (a, b)
    }

    func testCredentialsStayOnTheirOwnRoute() throws {
        var (a,b) = try connect()
        let initial = try a.provision()
        let other = try b.provision()
        XCTAssertEqual(try vxObject(initial)["read"] as? String, try vxObject(a.provision())["read"] as? String)
        XCTAssertThrowsError(try VxSealedRoute.check("send", body: initial, authenticated: false))
        XCTAssertThrowsError(try VxSealedRoute.check("provision", body: initial, authenticated: false))
        XCTAssertThrowsError(try VxSealedRoute.check("send", body: initial, authenticated: true))
        var changed = try vxObject(initial)
        changed["read"] = try vxText(vxObject(other), "read")
        XCTAssertThrowsError(try VxSealedRoute.check("provision", body: vxData(changed), authenticated: true))
        XCTAssertNil(try a.poll(roster: vxDigest("changed membership")))
        let request = try XCTUnwrap(a.revoke())
        XCTAssertThrowsError(try VxSealedRoute.check("revoke", body: request, authenticated: false))
        XCTAssertNil(try a.poll())
        XCTAssertThrowsError(try a.provision())
        try a.revoked()
        XCTAssertFalse(a.localReady())
        XCTAssertNotEqual(try vxText(vxObject(initial), "mailbox"), try vxText(vxObject(a.provision()), "mailbox"))
    }

    func testRollbackAndMalformedIntroductionCannotReactivateAnOldDestination() throws {
        var (a,b) = try connect()
        let old = try b.introduction(checkpoint: "second", reference: "old")
        let newest = try b.introduction(checkpoint: "third", reference: "new")
        XCTAssertEqual(try a.offered(newest), "third")
        XCTAssertEqual(try a.offered(old), "third")
        var fields = try XCTUnwrap(try vxObject(newest)[VxSealedRoute.control] as? VXJSON)
        fields["access"] = try vxText(fields, "mailbox")
        XCTAssertThrowsError(try a.offered(vxData([VxSealedRoute.control:fields])))
        XCTAssertFalse(a.ready())
        _ = try a.offered(old)
        XCTAssertFalse(a.ready())
        _ = try a.offered(b.introduction(checkpoint: "fourth", reference: "newer"))
        XCTAssertTrue(a.ready())
    }

    func testTimedPayloadBoundsAndControlSeparation() throws {
        let owner = "@a:example.test"
        let at: Int64 = 1_800_000_000_000
        for duration: Int64 in [1_000,30_000,37_000,300_000,3_600_000,28_800_000,86_400_000,604_800_000,2_419_200_000] {
            XCTAssertEqual(try VxSealedRoute.expiry(timed(duration), at: at, owner: owner), at + duration)
        }
        for duration: Int64 in [-1,0,1,999,1_001,2_419_201_000] {
            XCTAssertThrowsError(try VxSealedRoute.expiry(timed(duration), at: at, owner: owner))
        }
        var ambiguous = try vxObject(timed(30_000))
        var fields = try XCTUnwrap(ambiguous[VxSealedRoute.timed] as? VXJSON)
        fields["extra"] = "unexpected"
        ambiguous[VxSealedRoute.timed] = fields
        XCTAssertThrowsError(try VxSealedRoute.expiry(vxData(ambiguous),at:at,owner:owner))
        XCTAssertThrowsError(try VxSealedRoute.expiry(timed(30_000), at: Int64.max, owner: owner))
        for control in [VxSealedRoute.control, "com.vellivex.call", "com.vellivex.automatic.v1", "com.vellivex.group_call"] {
            let body = try vxData(["msgtype":"m.text","body":"private",control:"control"])
            XCTAssertThrowsError(try VxSealedRoute.expiry(body, at: at, owner: owner))
        }
        let ref = VxMailbox.reference()
        XCTAssertNotEqual(try VxSealedRoute.eventID(room: "!r", sender: owner, reference: ref),
                          try VxSealedRoute.eventID(room: "!r", sender: "@b:example.test", reference: ref))
    }

    private func timed(_ duration: Int64) throws -> Data {
        let timer: VXJSON = ["version":1, "duration_ms":duration, "text":"temporary"]
        return try vxData(["msgtype":"m.text", "body":"Disappearing message · open in an updated Vellivex Messenger",
                           VxSealedRoute.timed:timer] as VXJSON)
    }

    private func sessions() throws -> (VxRatchet, VxRatchet) {
        let one = "@a:example.test", two = "@b:example.test", tag = vxDigest("synthetic")
        var a = try VxRatchet(pair: VxPair(owner:one, peer:two, room:"!room:example.test",
            mine:"A", other:"B", tag:tag, continuity:tag))
        var b = try VxRatchet(pair: VxPair(owner:two, peer:one, room:"!room:example.test",
            mine:"B", other:"A", tag:tag, continuity:tag))
        for _ in 0..<5 {
            if let next = try a.next() {
                a.delivered(next)
                _ = try b.receive(next, from:one)
            }
            if let next = try b.next() {
                b.delivered(next)
                _ = try a.receive(next, from:two)
            }
            if a.ready && b.ready { return (a,b) }
        }
        throw VxFailure.waiting
    }

    private func response(_ deposit: VxDeposit) throws -> Data {
        let post = try vxObject(deposit.body)
        return try vxData(["messages":[["id":deposit.id, "data":vxText(post,"data",limit:100_000)]], "more":false] as VXJSON)
    }

    func testRecoveredDepositCheckpointRejectionAndLostAck() throws {
        var (a,b) = try connect()
        var (sender,receiver) = try sessions()
        let plain = try vxData(["msgtype":"m.text", "body":"synthetic private text"])
        let staged = try a.prepare(plain, checkpoint:note, reference:VxMailbox.reference(), ratchet:&sender)
        XCTAssertFalse(String(decoding: staged.body, as: UTF8.self).contains("synthetic private text"))
        XCTAssertThrowsError(try VxSealedRoute.check("send", body:staged.body, authenticated:true))
        XCTAssertThrowsError(try a.prepare(plain, checkpoint:note, reference:VxMailbox.reference(), ratchet:&sender))
        a = try JSONDecoder().decode(VxMailbox.self, from:JSONEncoder().encode(a))
        XCTAssertEqual(a.pending(), staged)
        let poll = try XCTUnwrap(b.poll())
        let batch = try response(staged)
        XCTAssertThrowsError(try b.receive(batch, request:poll, ratchet:&receiver) { _ in throw VxFailure.changed })
        let receipt = try XCTUnwrap(b.receive(batch, request:poll, ratchet:&receiver) { XCTAssertEqual($0, self.note) })
        XCTAssertEqual(receipt.messages.first?.eventID, staged.eventID)
        XCTAssertEqual(try vxObject(XCTUnwrap(receipt.messages.first).content)["body"] as? String, "synthetic private text")
        b = try JSONDecoder().decode(VxMailbox.self, from:JSONEncoder().encode(b))
        let repeated = try XCTUnwrap(b.receive(batch, request:poll, ratchet:&receiver) { _ in XCTFail("Repeated delivery") })
        XCTAssertTrue(repeated.messages.isEmpty)
        XCTAssertEqual(try vxObject(repeated.ack)["ids"] as? [String], [staged.id])
        try a.sent(staged.id)
        XCTAssertNil(a.pending())
        XCTAssertThrowsError(try a.prepare(plain, checkpoint:note, reference:staged.reference, ratchet:&sender))
    }

    func testContactComparisonRequiredForSealedDeliveryAndRetry() throws {
        let (sender,_) = try sessions()
        var state = try VxConversation(sender.pair)
        state.ratchet = sender
        state.box = try connect().0
        let body = try VxConversation.text("comparison required",timer:0)
        XCTAssertFalse(state.canSend)
        XCTAssertThrowsError(try state.queue(body,checkpoint:note,requiresHardened:false))
        XCTAssertNil(state.box.pending())
        let p = sender.pair
        let other = VxPair(owner:p.owner,peer:p.peer,room:p.room,mine:p.mine,other:"replacement",
                           tag:p.tag,continuity:p.continuity)
        XCTAssertThrowsError(try state.recordComparison(for:other))
        let otherRoom = VxPair(owner:p.owner,peer:p.peer,room:"!other:example.test",mine:p.mine,
                               other:p.other,tag:p.tag,continuity:p.continuity)
        XCTAssertThrowsError(try state.recordComparison(for:otherRoom))
        XCTAssertFalse(state.verified)
        // Pending content from a build that permitted delivery before comparison.
        let queued = try state.box.prepare(body,checkpoint:note,reference:VxMailbox.reference(),ratchet:&state.ratchet)
        state.pendingLine = VxLine(id:queued.eventID,own:true,body:body,at:queued.at,expires:queued.expires)
        state = try JSONDecoder().decode(VxConversation.self, from:JSONEncoder().encode(state))
        XCTAssertThrowsError(try state.checkPendingAccess(true))
        XCTAssertEqual(state.box.pending(),queued)
        try state.recordComparison(for:p)
        XCTAssertNoThrow(try state.checkPendingAccess(false))
        state.discardPending()
        XCTAssertTrue(state.canSend)
    }

    func testPendingAccessSurvivesRestartAndClearsOnDiscardOrDelivery() throws {
        for hardened in [false, true] {
            let (sender, _) = try sessions()
            var chat = try VxConversation(sender.pair)
            chat.ratchet = sender
            chat.box = try connect().0
            try chat.recordComparison(for:sender.pair)
            let body = try VxConversation.text("synthetic courier", timer:0)
            try chat.queue(body, checkpoint:note, requiresHardened:hardened)
            chat = try JSONDecoder().decode(VxConversation.self, from:JSONEncoder().encode(chat))
            let original = try XCTUnwrap(chat.box.pending())
            if hardened {
                XCTAssertThrowsError(try chat.checkPendingAccess(false))
                XCTAssertEqual(chat.box.pending(),original)
            } else {
                XCTAssertNoThrow(try chat.checkPendingAccess(false))
            }
            XCTAssertNoThrow(try chat.checkPendingAccess(true))
            var discarded = chat
            discarded.discardPending()
            XCTAssertNil(discarded.pendingHardened)
            XCTAssertNil(discarded.pendingLine)
            try chat.submitted(original,at:vxNow())
            XCTAssertNil(chat.pendingHardened)
            XCTAssertNil(chat.pendingLine)
            XCTAssertThrowsError(try chat.checkPendingAccess(true))
        }
    }

    func testViewOnceRowsDropKeysOnSubmissionAndOpening() throws {
        var (outbox,inbox) = try connect()
        var (sender,receiver) = try sessions()
        let key: VXJSON = ["kty":"oct","alg":"A256CTR","ext":true,"key_ops":["encrypt","decrypt"],
                           "k":Data(repeating:27,count:32).sealedBase64URL]
        let file: VXJSON = ["v":"v2","url":"mxc://example.test/sample","key":key,
                            "iv":Data(repeating:0,count:16).sealedBase64URL,
                            "hashes":["sha256":Data(repeating:6,count:32).sealedBase64URL]]
        let ordinary = try vxData(["msgtype":"m.image","body":"photo.jpg","filename":"photo.jpg","file":file,
                                   "info":["size":513,"mimetype":"image/jpeg"] as VXJSON] as VXJSON)
        let once = try StudioOnce.wrap(ordinary,epoch:Data(repeating:42,count:32).sealedBase64URL,server:"example.test",timer:0)
        var sent = try VxConversation(sender.pair)
        sent.ratchet = sender
        sent.box = outbox
        XCTAssertThrowsError(try sent.queue(once,checkpoint:note,requiresHardened:true))
        XCTAssertNil(sent.box.pending())
        try sent.recordComparison(for:sender.pair)
        try sent.queue(once,checkpoint:note,requiresHardened:true)
        let deposit = try XCTUnwrap(sent.box.pending())
        XCTAssertThrowsError(try sent.checkPendingAccess(false))
        XCTAssertNil(sent.pendingLine?.text)
        sent = try JSONDecoder().decode(VxConversation.self,from:JSONEncoder().encode(sent))
        try sent.submitted(deposit,at:vxNow())
        let delivered = try XCTUnwrap(sent.receipts.first)
        XCTAssertTrue(delivered.own && delivered.onceClosed == true && delivered.body.isEmpty)
        let request = try XCTUnwrap(inbox.poll())
        let receive = try XCTUnwrap(inbox.receive(response(deposit),request:request,ratchet:&receiver) { XCTAssertEqual($0,self.note) })
        let data = try XCTUnwrap(receive.messages.first)
        XCTAssertEqual(try vxObject(once) as NSDictionary,try vxObject(data.content) as NSDictionary)
        var chat = try VxConversation(receiver.pair)
        let line = VxLine(id:data.eventID,own:false,body:data.content,at:data.at,expires:data.expires)
        chat.insert(line,now:vxNow())
        XCTAssertThrowsError(try chat.finishOpening(line))
        try chat.recordComparison(for:receiver.pair)
        try chat.finishOpening(line)
        XCTAssertThrowsError(try chat.finishOpening(line))
        chat = try JSONDecoder().decode(VxConversation.self,from:JSONEncoder().encode(chat))
        let closed = try XCTUnwrap(chat.receipts.first)
        XCTAssertTrue(!closed.own && closed.onceClosed == true && closed.body.isEmpty)
        XCTAssertNil(closed.text)
        XCTAssertThrowsError(try chat.finishOpening(closed))
    }

    func testExpiredPendingTextReleasesTheComposerAndRemovesTheDeposit() throws {
        let (box,_) = try connect()
        let (sender,_) = try sessions()
        var chat = try VxConversation(sender.pair)
        chat.ratchet = sender
        chat.box = box
        try chat.recordComparison(for:sender.pair)
        let now = vxNow()
        let body = try VxConversation.text("temporary",timer:37_000)
        let deposit = try chat.box.prepare(body,checkpoint:note,reference:VxMailbox.reference(),ratchet:&chat.ratchet,now:now)
        chat.pendingLine = VxLine(id:deposit.eventID,own:true,body:body,at:now,expires:deposit.expires)
        XCTAssertFalse(chat.canSend)
        XCTAssertFalse(chat.pendingExpired(now+36_999))
        XCTAssertTrue(chat.pendingExpired(now+37_000))
        chat.expire(now+37_000)
        XCTAssertNil(chat.pendingLine)
        XCTAssertTrue(chat.canSend)
        // Rolling the clock back cannot make expired ciphertext reappear.
        XCTAssertNil(chat.box.pending(now:now))
    }

    func testPersonalTimerPersistsAndOnlyTheShorterLimitApplies() throws {
        let (sender,_) = try sessions()
        var chat = try VxConversation(sender.pair)
        for input in ["0","-1","1.5"," 9","2419201","9999999999999999999"] {
            XCTAssertNil(VxConversation.customTimer(input))
        }
        XCTAssertEqual(VxConversation.customTimer("2419200"),2_419_200_000)
        try chat.chooseTimer(XCTUnwrap(VxConversation.customTimer("37")))
        chat = try JSONDecoder().decode(VxConversation.self, from:JSONEncoder().encode(chat))
        XCTAssertEqual(try chat.effectiveTimer(0,reference:nil),37_000)
        XCTAssertEqual(try chat.effectiveTimer(300_000,reference:nil),37_000)
        XCTAssertEqual(try chat.effectiveTimer(1_000,reference:nil),1_000)
        XCTAssertThrowsError(try chat.chooseTimer(999))
        XCTAssertEqual(chat.personalTimer,37_000)
        chat.timers = ["$shared":30_000]
        XCTAssertEqual(try chat.effectiveTimer(0,reference:"$shared"),30_000)
        try chat.chooseTimer(0)
        XCTAssertEqual(try chat.effectiveTimer(0,reference:"$shared"),30_000)
    }

    func testCustomSharedTimerCannotRollbackOrDisappear() throws {
        let (sender,_) = try sessions()
        var chat = try VxConversation(sender.pair)
        chat.timers = ["$old":0,"$peer":37_000,"$off":0]
        chat.timerTimestamps = ["$old":91,"$peer":92,"$off":93]
        XCTAssertEqual(try chat.effectiveTimer(0,reference:"$peer"),37_000)
        XCTAssertEqual(try chat.effectiveTimer(30_000,reference:"$peer"),30_000)
        chat = try JSONDecoder().decode(VxConversation.self,from:JSONEncoder().encode(chat))
        XCTAssertThrowsError(try chat.effectiveTimer(0,reference:"$old"))
        XCTAssertThrowsError(try chat.effectiveTimer(0,reference:nil))
        XCTAssertThrowsError(try chat.effectiveTimer(0,reference:"$unknown"))
        XCTAssertEqual(try chat.effectiveTimer(0,reference:"$off"),0)
    }

    func testExpiredTimedMessageIsAcknowledgedWithoutDisplay() throws {
        var (a,b) = try connect()
        var (sender,receiver) = try sessions()
        let now = vxNow()
        let staged = try a.prepare(timed(30_000), checkpoint:note, reference:VxMailbox.reference(),
                                   ratchet:&sender, now:now)
        XCTAssertNil(a.pending(now: now + 30_000))
        let poll = try XCTUnwrap(b.poll())
        let receipt = try XCTUnwrap(b.receive(response(staged), request:poll, ratchet:&receiver,
            now:now + 30_001) { XCTAssertEqual($0, self.note) })
        XCTAssertTrue(receipt.messages.isEmpty)
        XCTAssertEqual(try vxObject(receipt.ack)["ids"] as? [String], [staged.id])
    }
}

extension MailboxTests {
    func testSealedGroupQueueSurvivesReopenAndNeverLeaksIntoDirectChat() throws {
        let (leftBox,rightBox) = try connect()
        let (left,right) = try sessions()
        let now = vxNow()
        var a = try VxConversation(left.pair), b = try VxConversation(right.pair)
        a.ratchet = left; a.box = leftBox
        b.ratchet = right; b.box = rightBox
        var sender = try VxRosterBook(owner:left.pair.owner)
        var receiver = try VxRosterBook(owner:right.pair.owner)
        let id = try sender.create(title:"Fixture group",peers:[right.pair.owner,"@third:example.test"])
        let writes = try sender.nextOutgoing(now:now)
        let item = try XCTUnwrap(writes.first { $0.peer == right.pair.owner })
        let other = try XCTUnwrap(writes.first { $0.peer != right.pair.owner })
        XCTAssertThrowsError(try a.prepareGroup(item,book:sender,checkpoint:note,now:now))
        try a.recordComparison(for:left.pair)
        XCTAssertThrowsError(try a.prepareGroup(other,book:sender,checkpoint:note,now:now))
        let mail = try a.prepareGroup(item,book:sender,checkpoint:note,now:now)
        XCTAssertNil(a.pendingLine)
        XCTAssertFalse(a.canSend)
        XCTAssertFalse(mail.reference == item.id)
        let publicBody = String(decoding:mail.body,as:UTF8.self)
        for forbidden in [id,item.id,left.pair.owner,right.pair.owner,"Fixture group",VxRosterBook.field] {
            XCTAssertFalse(publicBody.contains(forbidden))
        }
        a = try JSONDecoder().decode(VxConversation.self,from:JSONEncoder().encode(a))
        a.discardPending()
        XCTAssertEqual(try a.prepareGroup(item,book:sender,checkpoint:note,now:now),mail)
        let poll = try XCTUnwrap(b.box.poll())
        let batch = try response(mail)
        let result = try XCTUnwrap(b.box.receive(batch,request:poll,ratchet:&b.ratchet,now:now) {
            XCTAssertEqual($0,self.note)
        })
        let received = try XCTUnwrap(result.messages.first)
        let line = VxLine(id:received.eventID,own:false,body:received.content,at:received.at,expires:received.expires)
        try b.receivedLine(line,now:now)
        try b.receivedLine(line,now:now)
        XCTAssertTrue(b.receipts.isEmpty)
        XCTAssertEqual(b.groupInbox?.count,1)
        b = try JSONDecoder().decode(VxConversation.self,from:JSONEncoder().encode(b))
        XCTAssertThrowsError(try b.consumeGroupInbox(into:&receiver,now:now))
        try b.recordComparison(for:right.pair)
        try b.consumeGroupInbox(into:&receiver,now:now)
        XCTAssertNil(b.groupInbox)
        XCTAssertEqual(receiver.groups().first?.id,id)
        XCTAssertEqual(receiver.groups().first?.status,.invited)
        try b.receivedLine(line,now:now)
        try b.consumeGroupInbox(into:&receiver,now:now)
        XCTAssertEqual(receiver.groups().count,1)
        XCTAssertTrue(try sender.delivered(item))
        try a.retireGroupFlight(queued:sender.nextOutgoing(),now:now)
        XCTAssertNil(a.box.pending())
        XCTAssertTrue(a.canSend)
        XCTAssertTrue(a.receipts.isEmpty)
    }
}
