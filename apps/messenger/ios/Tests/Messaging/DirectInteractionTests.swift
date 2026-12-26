// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class DirectInteractionTests: XCTestCase {
    private let owner = "@alice:messenger.vellivex.com"
    private let peer = "@bob:messenger.vellivex.com"
    private let room = "!private:fixture.test"
    private let start: Int64 = 1_880_000_000_000

    private func line(_ body: Data, _ index: Int64, own: Bool = true) throws -> VxLine {
        let sender = own ? owner : peer
        let id = try VxSealedRoute.eventID(room:room,sender:sender,reference:String(index))
        let at = start + index
        let expires = try VxSealedRoute.expiry(body,at:at,owner:sender)
        return VxLine(id:id,own:own,body:body,at:at,expires:expires)
    }
    private func original(_ index: Int64 = 0, timer: Int64 = 0, own: Bool = true) throws -> VxLine {
        try line(VxConversation.text("Original \(index)",timer:timer),index,own:own)
    }
    private func action(_ target: VxLine, _ kind: VxDirectAction.Kind, _ index: Int64,
                        own: Bool = true, timer: Int64 = 0) throws -> VxLine {
        let change = VxDirectAction(target:target.id,kind:kind)
        let body = try change.packet(in:[target],timer:timer,now:start+index)
        let value = try line(body,index,own:own)
        XCTAssertEqual(try VxDirectAction.parse(value,vxObject(body)),change)
        return value
    }

    func testOnlyOriginalAuthorCanEditAndRepliesDoNotQuoteSource() throws {
        let row = try original()
        let forged = try action(row,.edit("Wrong sender"),1,own:false)
        XCTAssertEqual(VxDirectItem.timeline([row,forged],now:start+2).first?.text,row.text)
        let edit = try action(row,.edit("Corrected"),3)
        let reply = try action(row,.reply("Noted"),4,own:false,timer:37_000)
        let body = try vxObject(reply.body)
        let parent = try XCTUnwrap(body["m.relates_to"] as? VXJSON)
        XCTAssertEqual((parent["m.in_reply_to"] as? VXJSON)?["event_id"] as? String,row.id)
        XCTAssertNil(reply.body.range(of:Data("Original".utf8)))
        XCTAssertNil(reply.body.range(of:Data("Corrected".utf8)))
        let rows = [row,forged,edit,reply]
        let display = VxDirectItem.timeline(rows,now:start+5)
        XCTAssertEqual(display.count,2)
        XCTAssertEqual(display.first?.text,"Corrected")
        XCTAssertEqual(display.first?.row.text,"Original 0")
        XCTAssertEqual(display.last?.replyTo,row.id)
        XCTAssertEqual(display.last?.text,"Noted")
        XCTAssertEqual(VxDirectItem.timeline(rows,now:reply.expires).map(\.id),[row.id])
        XCTAssertTrue(VxDirectItem.timeline([edit],now:start+10).isEmpty)
        XCTAssertThrowsError(try action(original(1,own:false),.edit("No"),5))
    }

    func testEmojiChangesArePerAuthorAndRequireRealBooleans() throws {
        let row = try original()
        let mine = try action(row,.reaction("👍",true),1)
        let theirs = try action(row,.reaction("👍",true),2,own:false)
        let again = try action(row,.reaction("👍",true),3,own:false)
        let remove = try action(row,.reaction("👍",false),4)
        let both = [row,mine,theirs,again]
        XCTAssertEqual(VxDirectItem.timeline(both,now:start+5).first?.reactions,"👍 2")
        var bad = try vxObject(mine.body)
        bad[VxDirectAction.reactionKey] = ["event_id":row.id,"key":"👍","active":1] as VXJSON
        let malformed = try line(vxData(bad),5)
        XCTAssertThrowsError(try VxDirectAction.parse(malformed,vxObject(malformed.body)))
        let final = VxDirectItem.timeline(both+[remove,malformed],now:start+10)
        XCTAssertEqual(final.count,1)
        XCTAssertEqual(final.first?.mine,Set<String>())
        XCTAssertEqual(final.first?.theirs,Set(["👍"]))
        XCTAssertThrowsError(try action(row,.reaction("arbitrary",true),10))
    }

    func testSharedPinsFollowAndroidLimitRemovalAndDuration() throws {
        let messages = try (0..<4).map { try original(Int64($0)) }
        var rows = messages
        for (index,row) in messages.enumerated() {
            rows.append(try action(row,.pin(true,index == 3 ? 86_400_000 : 0),10+Int64(index)))
        }
        func pinned(_ now: Int64) -> [String] {
            VxDirectItem.timeline(rows,now:now).filter(\.pinned).map(\.id)
        }
        XCTAssertEqual(pinned(start+20),messages.dropFirst().map(\.id))
        rows.append(try action(messages[2],.pin(false,0),21,own:false))
        XCTAssertEqual(pinned(start+22),[messages[1].id,messages[3].id])
        XCTAssertEqual(pinned(start+13+86_400_000),[messages[1].id])
        XCTAssertThrowsError(try action(messages[0],.pin(false,86_400_000),30))
        XCTAssertThrowsError(try action(messages[0],.pin(true,1_000),30))
    }

    func testDisappearingMessagesAndProtectedPackagesNeverBecomePermanentControls() throws {
        let package = try line(VxConversation.text("{\"type\":\"VCMESSAGE2\"}",timer:0),1)
        let timed = try original(2,timer:30_000)
        let closed = VxLine(id:timed.id,own:true,body:Data(),at:start,expires:.max,onceClosed:true)
        let original = try self.original()
        let kinds: [VxDirectAction.Kind] = [.edit("edited"),.reaction("👍",true),.pin(true,0)]
        for kind in kinds {
            XCTAssertThrowsError(try action(original,kind,3,timer:30_000))
        }
        for row in [timed,closed,package] {
            XCTAssertFalse(row.canRespond)
            for kind in kinds+[.reply("No")] {
                XCTAssertThrowsError(try action(row,kind,3))
            }
        }
        XCTAssertThrowsError(try action(original,.edit("{\"format\":\"VVAULT\"}"),3))
    }

    func testForwardRechecksVisibleRevisionAndCannotCopySourceMetadata() throws {
        let pair = VxPair(owner:owner,peer:peer,room:room,mine:"LOCAL",other:"OTHER",
                          tag:vxDigest("pair"),continuity:vxDigest("identity"))
        var chat = try VxConversation(pair)
        let row = try original()
        let intent = VxForwardIntent(session:UUID(),source:pair,id:row.id,revision:nil,created:start+1)
        chat.insert(row,now:start)
        XCTAssertThrowsError(try intent.value(in:chat,now:start+2))
        try chat.recordComparison(for:pair)
        XCTAssertEqual(try intent.value(in:chat,now:start+2),row.text)
        XCTAssertThrowsError(try intent.value(in:chat,now:start))
        XCTAssertThrowsError(try intent.value(in:chat,now:intent.created+120_000))
        let edit = try action(row,.edit("Updated"),3)
        chat.insert(edit,now:start+4)
        XCTAssertThrowsError(try intent.value(in:chat,now:start+4))
        let updated = VxForwardIntent(session:intent.session,source:pair,id:row.id,revision:edit.id,created:start+4)
        let visible = try updated.value(in:chat,now:start+5)
        XCTAssertEqual(visible,"Updated")
        let forward = try line(VxForwardIntent.packet(visible,timer:30_000),6)
        XCTAssertTrue(forward.forwarded)
        XCTAssertEqual(forward.text,visible)
        XCTAssertEqual(forward.expires-forward.at,30_000)
        for metadata in [room,owner,peer,row.id,edit.id] {
            XCTAssertNil(forward.body.range(of:Data(metadata.utf8)))
        }
        XCTAssertFalse(forward.canRespond)
        XCTAssertThrowsError(try VxForwardIntent.packet("{\"format\":\"VVAULT\"}",timer:0))
    }

    func testSearchFiltersUseCurrentRevisionAndNeverMatchTemporaryOrClosedRows() throws {
        let row = try original()
        let edit = try action(row,.edit("Visit https://fixture.test"),1)
        let pin = try action(row,.pin(true,0),2)
        let timed = try original(3,timer:30_000,own:false)
        let closed = VxLine(id:"$closed",own:false,body:Data(),at:start,expires:.max,onceClosed:true)
        let hidden = try line(VxConversation.text("{\"type\":\"VCMESSAGE2\"}",timer:0),4)
        let rows = VxDirectItem.timeline([row,edit,pin,timed,closed,hidden],now:start+5)
        func search(_ filter: VxMessageSearch.Filter, _ query: String = "", concealed: Bool = false) -> [String] {
            rows.filter { VxMessageSearch.match($0,now:start+5,query:query,filter:filter,
                                                 sender:$0.row.own ? owner : peer,concealed:concealed) }.map(\.id)
        }
        XCTAssertEqual(search(.sent),[row.id])
        XCTAssertEqual(search(.pinned),[row.id])
        XCTAssertEqual(search(.links,"Visit"),[row.id])
        XCTAssertEqual(search(.all,"fixture"),[row.id])
        XCTAssertEqual(search(.all,"original"),[])
        XCTAssertEqual(search(.received),[])
        XCTAssertEqual(search(.all,peer),[])
        XCTAssertEqual(search(.all,"VCMESSAGE2"),[])
        XCTAssertEqual(search(.links,"visit",concealed:true),[])
        XCTAssertEqual(search(.all),[])
    }
}
