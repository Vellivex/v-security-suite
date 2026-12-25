// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class AutomaticTests: XCTestCase {
    static func endpoint(_ first: Bool, room: String = "!room:fixture.test") throws -> VxRatchet {
        let a = "@alpha:fixture.test", b = "@bravo:fixture.test"
        return try VxRatchet(pair:VxPair(owner:first ? a:b,peer:first ? b:a,room:room,mine:first ? "A":"B",other:first ? "B":"A",
             tag:Data(repeating:0,count:32).base64EncodedString(),continuity:"test"))
    }
    func restore(_ source: VxRatchet) throws -> VxRatchet {
        try JSONDecoder().decode(VxRatchet.self,from:JSONEncoder().encode(source))
    }
    @discardableResult
    func pass(_ source: inout VxRatchet, _ target: inout VxRatchet, _ kind: String) throws -> Data? {
        let p = try XCTUnwrap(source.next())
        XCTAssertEqual(p.kind,kind)
        source = try restore(source)
        XCTAssertEqual(try source.next(),p)
        let result = try target.receive(VxPacket.parse(p.wire()),from:source.pair.owner)
        source.delivered(p)
        target = try restore(target)
        return result
    }
    func testBoundHandshakeAndOutOfOrder() throws {
        var a = try Self.endpoint(true), b = try Self.endpoint(false)
        try pass(&a,&b,"offer")
        try pass(&b,&a,"offer")
        try pass(&a,&b,"start")
        try pass(&b,&a,"ack")
        XCTAssertTrue(a.ready && b.ready)
        let body = try vxData(["body":"A synthetic reply 🔒"])
        let one = try a.seal(body)
        a.delivered(one)
        let two = try a.seal(body)
        a.delivered(two)
        for p in [two,one] {
            let opened = try XCTUnwrap(b.receive(p,from:a.pair.owner))
            XCTAssertEqual(try vxObject(opened)["body"] as? String,"A synthetic reply 🔒")
        }
        XCTAssertThrowsError(try b.receive(one,from:a.pair.owner))
        let reply = try b.seal(body)
        let sender = b.pair.owner
        XCTAssertThrowsError(try a.receive(reply,from:"@other:fixture.test"))
        let bad = VxPacket(kind:"data",sender:sender,recipient:a.pair.owner,tag:a.pair.tag,data:Data(repeating:1,count:80).base64EncodedString())
        XCTAssertThrowsError(try a.receive(bad,from:sender))
        XCTAssertEqual(try a.receive(reply,from:sender),body)
    }
    func testCrossRoomAndNoDowngrade() throws {
        var a = try Self.endpoint(true), b = try Self.endpoint(false,room:"!other:fixture.test")
        XCTAssertThrowsError(try a.seal(vxData(["body":"blocked"])))
        let offer = try XCTUnwrap(a.next())
        XCTAssertThrowsError(try b.receive(offer,from:a.pair.owner))
        XCTAssertNil(b.remoteWire)
        XCTAssertThrowsError(try VxPacket.parse("{\"msgtype\":\"m.text\",\"body\":\"plain\"}"))
        let ready = try restore(a)
        XCTAssertEqual(ready.pending,offer)
        XCTAssertFalse(ready.ready)
    }
    func testDeviceEncodingAndCanonicalJSON() throws {
        XCTAssertEqual(try vxArray(["a/b"]), #"["a\/b"]"#)
        let row: VXJSON = ["unsigned":["ignored":1],"b":true,"a":["/","£"],"signatures":["x":"y"]]
        XCTAssertEqual(String(decoding:try VxDirectory.signedBytes(row),as:UTF8.self),#"{"a":["/","£"],"b":true}"#)
        XCTAssertThrowsError(try vxInt(true))
        XCTAssertEqual(try vxInt(try vxObject(vxData(["n":Int64.max]))["n"]),Int64.max)
    }
}
