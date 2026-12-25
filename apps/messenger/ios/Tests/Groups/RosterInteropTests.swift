// SPDX-License-Identifier: AGPL-3.0-only
#if targetEnvironment(simulator)
import Foundation
import XCTest
@testable import Vellivex

final class RosterInteropTests: XCTestCase {
    // Two separate Swift accounts and the actual Android creator. No direct
    // channel may assert another member's identity, even the creator's.
    func testAndroidPrivateRosterInteroperability() throws {
        let peer = try KotlinPeer()
        let a = "@alpha:fixture.test", b = "@bravo:fixture.test", c = "@charlie:fixture.test"
        var writer = try VxRosterBook(owner:a), reader = try VxRosterBook(owner:c)
        let id = try vxText(peer.call("roster",["action":"create"]),"id")
        let keys = Dictionary(uniqueKeysWithValues:[a,b,c].enumerated().map { index,user in
            (user,String(Data(repeating:UInt8(index+3),count:32).base64EncodedString().dropLast()))
        })
        func pull(_ target: inout VxRosterBook) throws {
            let sent = try peer.call("roster",["action":"next","peer":target.owner])
            let content = Data(try vxText(sent,"packet").utf8)
            XCTAssertTrue(try target.receive(sender:b,content:content))
            XCTAssertFalse(try target.receive(sender:b,content:content))
            target = try JSONDecoder().decode(VxRosterBook.self,from:JSONEncoder().encode(target))
        }
        func push(_ source: inout VxRosterBook) throws {
            let next = try XCTUnwrap(source.nextOutgoing().first { $0.peer == b })
            let response = try peer.call("roster",["action":"receive","peer":source.owner,
                                                   "packet":String(decoding:next.content,as:UTF8.self)])
            XCTAssertEqual(response["accepted"] as? Bool,true)
            XCTAssertEqual(try vxText(response,"expires"),String(try VxRosterBook.expiry(next.content)))
            XCTAssertTrue(try source.delivered(next))
        }
        try pull(&writer)
        try pull(&reader)
        try writer.accept(id)
        try reader.accept(id)
        try push(&writer)
        try push(&reader)
        try pull(&writer)
        try pull(&reader)
        try push(&writer)
        try push(&reader)
        let expiry = vxNow() + 60_000
        try writer.post(id,content:VxRosterBook.text("Swift group • 📬"),expires:expiry,keys:keys)
        let separate = try XCTUnwrap(writer.nextOutgoing().first { $0.peer == c })
        XCTAssertEqual(separate.authority,b)
        XCTAssertFalse(try reader.receive(sender:b,content:separate.content))
        XCTAssertTrue(try reader.receive(sender:a,content:separate.content))
        XCTAssertTrue(try writer.delivered(separate))
        try push(&writer)
        let view = try peer.call("roster",["action":"view","id":id])
        let digest = try vxText(view,"local")
        XCTAssertEqual(view["claims"] as? [String],[digest])
        XCTAssertEqual((view["messages"] as? [VXJSON])?.first?["body"] as? String,"Swift group • 📬")
        XCTAssertEqual(view["awaiting"] as? [String],[])
        _ = try peer.call("roster",["action":"post","id":id,"text":"Android group • 🔒"])
        try pull(&writer)
        try pull(&reader)
        let snapshot = try XCTUnwrap(reader.groups().first)
        XCTAssertEqual(snapshot.members,[a,b,c])
        XCTAssertEqual(snapshot.messages.last?.text,"Android group • 🔒")
        let check = try reader.checkKeys(id,revision:snapshot.revision,keys:keys)
        XCTAssertTrue(check.available)
        XCTAssertEqual(check.matching,2)
        XCTAssertFalse(check.different)
        _ = try peer.call("roster",["action":"admin","id":id,"peer":a])
        try pull(&writer)
        try pull(&reader)
        try push(&writer)
        try push(&reader)
        try writer.readOnly(id,peer:c,value:true)
        try push(&writer)
        try pull(&reader)
        let revised = try peer.call("roster",["action":"view","id":id])
        XCTAssertEqual(revised["readOnly"] as? [String],[c])
        XCTAssertEqual(reader.groups().first?.canPost(c),false)
    }

    // Complete a real automatic session and sealed exchange. Transfer each
    // control and post through the encrypted mailbox used by direct chats.
    func testAndroidPrivateRosterSealedDelivery() throws {
        let peer = try KotlinPeer()
        var ratchet = try AutomaticTests.endpoint(true)
        let own = ratchet.pair.owner, partner = ratchet.pair.peer
        func accept(_ value: VXJSON) throws -> Data? {
            try ratchet.receive(VxPacket.parse(vxText(value,"packet")),from:partner)
        }
        func submit(_ packet: VxPacket) throws -> VXJSON {
            let reply = try peer.call("receive",["packet":packet.wire()])
            ratchet.delivered(packet)
            return reply
        }
        let offered = try peer.call("start",["side":"b"])
        _ = try submit(XCTUnwrap(ratchet.next()))
        _ = try accept(offered)
        let response = try submit(XCTUnwrap(ratchet.next()))
        _ = try accept(response)
        XCTAssertTrue(ratchet.ready)
        let note = "fixture.test/log\n1\nfixture-checkpoint\n\nsigned note fixture\n"
        var box = VxMailbox()
        _ = try box.provision()
        let ref = VxMailbox.reference()
        let intro = try box.introduction(checkpoint:note,reference:ref)
        _ = try submit(ratchet.seal(intro,mailbox:true))
        box.posted(ref)
        let body = try XCTUnwrap(accept(peer.call("setup")))
        XCTAssertEqual(try box.offered(body),note)
        var host = try VxRosterBook(owner:own)
        let title = "Sealed fixture"
        let id = try host.create(title:title,peers:[partner])
        func deposit() throws {
            let next = try XCTUnwrap(host.nextOutgoing().first)
            let deposit = try box.prepare(next.content,checkpoint:note,reference:VxMailbox.reference(),ratchet:&ratchet)
            let wire = String(decoding:deposit.body,as:UTF8.self)
            XCTAssertFalse(wire.contains(id) || wire.contains(title) || wire.contains(VxRosterBook.field))
            let received = try peer.call("sealedReceive",["packet":wire])
            XCTAssertEqual(received["accepted"] as? Bool,true)
            XCTAssertEqual(try vxText(received,"expires"),String(deposit.expires))
            try box.sent(deposit.id)
            XCTAssertTrue(try host.delivered(next))
        }
        func poll() throws {
            let wire = try vxText(peer.call("sealedRoster"),"packet",limit:100_000)
            XCTAssertFalse(wire.contains(id) || wire.contains(title) || wire.contains(VxRosterBook.field))
            let post = try vxObject(Data(wire.utf8))
            let response = try vxData(["messages":[["id":vxText(post,"id"),"data":vxText(post,"data",limit:100_000)]],
                                       "more":false] as VXJSON)
            let request = try XCTUnwrap(box.poll(roster:""))
            let receipt = try XCTUnwrap(box.receive(response,request:request,roster:"",ratchet:&ratchet) {
                guard $0 == note else { throw VxFailure.changed }
            })
            let item = try XCTUnwrap(receipt.messages.first)
            XCTAssertEqual(item.expires,try VxRosterBook.expiry(item.content,now:item.at))
            XCTAssertTrue(try host.receive(sender:partner,content:item.content))
        }
        try deposit()
        _ = try peer.call("roster",["action":"accept","id":id])
        try poll()
        try deposit()
        try poll()
        XCTAssertEqual(host.groups().first?.awaiting,[])
        let text = "Through the sealed mailbox"
        try host.post(id,content:VxRosterBook.text(text),expires:vxNow() + 90_000)
        try deposit()
        let view = try peer.call("roster",["action":"view","id":id])
        XCTAssertEqual((view["messages"] as? [VXJSON])?.first?["body"] as? String,text)
        _ = try peer.call("roster",["action":"post","id":id,"text":"Android reply"])
        try poll()
        XCTAssertEqual(host.groups().first?.messages.last?.text,"Android reply")
    }
}
#endif
