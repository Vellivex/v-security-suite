// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class HistoryArchiveTests: XCTestCase {
    private let owner = "@first:messenger.vellivex.com"
    private let sender = "@second:messenger.vellivex.com"
    private let code = String(repeating:"01",count:32)
    // Both fixtures produced by Android Alpha 59 HistoryWriter, Tink 1.24.0.
    private let fixture = "KLup+jpW2Bl6Ruvey/FZQXs5kRXoMQZScip+aa9GYrjVi+PJlfRoCYpQZmzgaq0C1D3lP5k30ruYliGNkufinE04aULlljfZG+0eoKWwTFLGQxCPElvWLXNtLq1BvbV8nLTShSAtXbMV2mOZRymoa6rop0sPwDnvbgCIQjSxKMWgQ8+YdJv0tex/f0OmzHjYNmmizCo0o4XBYOU/EdqT2b5ov36+6PQ="
    private let media = "KIr5JAV8b8tN6sgmArxUXUB+Y+2o73V6iNOOqHCb6rGWwWKG2paq4jyi71dLJDwq7XIgSs1GDHc9OZBWsFmBVsiJSLnEzu81yA9yValIosaJoQCrsp5bLD6LlcHEURuIE935brxeMyGwKRvZlgGPD9vi3VXxtzT/EILISvJSQvqBnhn7zIZcoGH8+Ecc9kx9hGZ+fdoUkRQKC59LV0dKPeup6YWqnJbLx3CzvqmKDE4lJJVvjGI35txe1NighRCzw00ENQsigjvFqC863riW883N5ihO4MU="
    func testAuthenticatedAndroidHistoryWithUnicodeAndClosedMedia() throws {
        let plain = try HistoryArchive.open(XCTUnwrap(Data(base64Encoded:fixture)),owner:owner,code:code)
        XCTAssertEqual(plain.rows,[HistoryArchive.Row(room:"!room:test",title:"Chat 🔒",event:"$evt0",
                                                        sender:sender,at:1000,text:"Hello café 🌙")])
        let files = try HistoryArchive.open(XCTUnwrap(Data(base64Encoded:media)),owner:owner,code:code)
        XCTAssertEqual(files.rows.first?.attachment,"sample.txt")
        XCTAssertEqual(files.media,1)
        XCTAssertEqual(files.unavailable,1)
        XCTAssertThrowsError(try HistoryArchive.export(files,owner:owner,code:code))
    }
    func testHistoryNeverAcceptsPartialOrDifferentAccount() throws {
        let bytes = try XCTUnwrap(Data(base64Encoded:fixture))
        for i in [0,1,11,36,40,73,bytes.count-1] {
            var changed = bytes
            changed[i] ^= 64
            XCTAssertThrowsError(try HistoryArchive.open(changed,owner:owner,code:code))
            XCTAssertThrowsError(try HistoryArchive.open(bytes.prefix(i),owner:owner,code:code))
        }
        XCTAssertThrowsError(try HistoryArchive.open(bytes,owner:sender,code:code))
        XCTAssertThrowsError(try HistoryArchive.open(bytes,owner:owner,code:HistoryArchive.newCode()))
        XCTAssertThrowsError(try HistoryArchive.open(bytes,owner:owner,code:""))
        XCTAssertThrowsError(try HistoryArchive.open(bytes + Data([0]),owner:owner,code:code))
    }
    func testHistoryMultipleSegmentsAndUniqueRows() throws {
        let text = String(repeating:"🌙á\0",count:370)
        let rows = (0..<320).map { n in HistoryArchive.Row(room:"!room:test",title:"Test",event:"$evt\(n)",
                                                            sender:sender,at:Int64(n),text:text) }
        let book = HistoryArchive.Snapshot(rows:rows,media:0,unavailable:0)
        let key = HistoryArchive.newCode()
        XCTAssertEqual(key.count,64)
        let data = try HistoryArchive.export(book,owner:owner,code:key)
        XCTAssertGreaterThan(data.count,1024*1024)
        XCTAssertEqual(try HistoryArchive.open(data,owner:owner,code:key),book)
        XCTAssertThrowsError(try HistoryArchive.open(data.prefix(1024*1024),owner:owner,code:key))
        let duplicate = HistoryArchive.Snapshot(rows:[rows[0],rows[0]],media:0,unavailable:0)
        XCTAssertThrowsError(try HistoryArchive.export(duplicate,owner:owner,code:key))
    }
    func testHistorySelectionStaysBoundToEveryReviewedChat() throws {
        let rooms = (0..<17).map {
            VxMatrixRoom(id:"!room\($0):test",title:"Room \($0)",peer:"@peer\($0):messenger.vellivex.com",
                         invited:false,trusted:true)
        }
        func saved(_ room: VxMatrixRoom, key: String = "B") throws -> VxConversation {
            let pair = VxPair(owner:owner,peer:room.peer,room:room.id,mine:"A",other:key,
                              tag:Data(repeating:0,count:32).base64EncodedString(),continuity:"test")
            var chat = try VxConversation(pair)
            try chat.recordComparison(for:pair)
            chat.receipts = [VxLine(id:"$identical",own:true,body:try VxConversation.text("Hello",timer:0),
                                    at:500,expires:.max)]
            return chat
        }
        let chosen = [rooms[0],rooms[2]]
        var state = [String:VxConversation]()
        for room in rooms { state[room.id] = try saved(room) }
        func review(_ ids: [VxMatrixRoom], _ current: [VxMatrixRoom],
                    _ excluded: Set<String> = []) throws -> HistorySelection.Review {
            try HistorySelection.review(ids,current:current,blocked:excluded,owner:owner) { state[$0] }
        }
        let original = try review(chosen,rooms)
        XCTAssertEqual(original.snapshot.rows.map(\.room),chosen.map(\.id))
        let bytes = try HistoryArchive.export(original.snapshot,owner:owner,code:code)
        XCTAssertEqual(try HistoryArchive.open(bytes,owner:owner,code:code),original.snapshot)
        XCTAssertEqual(try review(Array(rooms.prefix(16)),rooms).snapshot.rows.count,16)
        XCTAssertThrowsError(try review(rooms,rooms))
        XCTAssertThrowsError(try review([],rooms))
        XCTAssertThrowsError(try review(chosen+chosen,rooms))
        XCTAssertThrowsError(try review(chosen,rooms+[rooms[2]]))
        XCTAssertThrowsError(try review(chosen,[rooms[0]]))
        XCTAssertThrowsError(try review(chosen,rooms,[rooms[2].peer]))
        XCTAssertEqual(try review(chosen,rooms,[rooms[1].peer]),original)
        state[rooms[2].id] = try saved(rooms[2],key:"C")
        XCTAssertNotEqual(try review(chosen,rooms),original)
        state[rooms[2].id] = nil
        XCTAssertThrowsError(try review(chosen,rooms))
    }
    func testHistoryRequiresComparedPermanentText() throws {
        let room = VxMatrixRoom(id:"!room:test",title:"Sample",peer:sender,invited:false,trusted:true)
        let pair = VxPair(owner:owner,peer:sender,room:room.id,mine:"A",other:"B",
                          tag:Data(repeating:0,count:32).base64EncodedString(),continuity:"test")
        let clear = try VxConversation.text("Visible",timer:0)
        var chat = try VxConversation(pair)
        chat.receipts = [VxLine(id:"$saved",own:false,body:clear,at:500,expires:.max),
                         VxLine(id:"$gone",own:true,body:clear,at:600,expires:700),
                         VxLine(id:"$opened",own:true,body:clear,at:700,expires:.max,onceClosed:true),
                         VxLine(id:"$file",own:false,body:try vxData(["msgtype":"m.file","body":"file"]),at:300,expires:.max),
                         VxLine(id:"$limited",own:false,body:try VxConversation.text("Timed",timer:30_000),at:200,expires:.max)]
        XCTAssertThrowsError(try HistorySelection.snapshot(room,conversation:chat,owner:owner))
        try chat.recordComparison(for:pair)
        let clean = try HistorySelection.snapshot(room,conversation:chat,owner:owner)
        XCTAssertEqual(clean.rows.map(\.event),["$saved"])
        XCTAssertThrowsError(try HistorySelection.snapshot(room,conversation:chat,owner:sender))
        let id = try VxSealedRoute.eventID(room:room.id,sender:owner,reference:"first")
        let original = VxLine(id:id,own:true,body:clear,at:501,expires:.max)
        let revision = try VxDirectAction(target:id,kind:.edit("Edited")).packet(in:[original],timer:0,now:502)
        chat.receipts = [original,VxLine(id:"$revision",own:true,body:revision,at:502,expires:.max)]
        let updated = try HistorySelection.snapshot(room,conversation:chat,owner:owner)
        XCTAssertEqual(updated.rows.map(\.text),["Edited"])
    }
}
