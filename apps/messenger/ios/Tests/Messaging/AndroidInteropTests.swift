// SPDX-License-Identifier: AGPL-3.0-only
#if targetEnvironment(simulator)
import Foundation
import Darwin
import XCTest
@testable import Vellivex

// Deliberately outside the application target. The listener accepts disposable
// fixtures only. No server URL, credentials or user account are ever involved.
final class KotlinPeer {
    private let fd: Int32
    private var starting = true
    private enum FixtureFailure: Error { case socket, setup, write, startupTimeout, replyTimeout, closed }
    init() throws {
        let sock = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP)
        guard sock >= 0 else { throw FixtureFailure.socket }
        var adopted = false
        defer { if !adopted { Darwin.close(sock) } }
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = UInt16(39741).bigEndian
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        // Each connection verifies the pinned jars and loads a fresh JVM. Give
        // only that cold launch extra time. Never resend a packet on timeout.
        var timeout = timeval(tv_sec: 30, tv_usec: 0)
        var yes: Int32 = 1
        guard setsockopt(sock,SOL_SOCKET,SO_SNDTIMEO,&timeout,socklen_t(MemoryLayout.size(ofValue:timeout))) == 0,
              setsockopt(sock,SOL_SOCKET,SO_NOSIGPIPE,&yes,socklen_t(MemoryLayout.size(ofValue:yes))) == 0
        else { throw FixtureFailure.setup }
        let status = withUnsafePointer(to:&address) {
            $0.withMemoryRebound(to:sockaddr.self,capacity:1) {
                Darwin.connect(sock,$0,socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard status == 0 else { throw XCTSkip("Run Scripts/interop.py serve for the Android/JVM peer") }
        fd = sock
        adopted = true
    }
    deinit { Darwin.close(fd) }
    func call(_ op: String, _ extra: [String:String] = [:]) throws -> VXJSON {
        var timeout = timeval(tv_sec: starting ? 110 : 30, tv_usec: 0)
        guard setsockopt(fd,SOL_SOCKET,SO_RCVTIMEO,&timeout,socklen_t(MemoryLayout.size(ofValue:timeout))) == 0
        else { throw FixtureFailure.setup }
        var query = extra
        query["op"] = op
        let row = try vxData(query) + Data([10])
        try row.withUnsafeBytes { raw in
            guard let p = raw.baseAddress else { throw VxFailure.invalid }
            var sent = 0
            while sent < raw.count {
                let written = Darwin.write(fd,p.advanced(by:sent),raw.count-sent)
                if written < 0 && errno == EINTR { continue }
                guard written > 0 else { throw FixtureFailure.write }
                sent += written
            }
        }
        var answer = Data(), buf = [UInt8](repeating:0,count:4096)
        while answer.count < 200_000 && answer.last != 10 {
            let count = buf.withUnsafeMutableBytes { Darwin.read(fd,$0.baseAddress,4096) }
            if count < 0 && errno == EINTR { continue }
            if count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK) {
                throw starting ? FixtureFailure.startupTimeout : FixtureFailure.replyTimeout
            }
            guard count > 0 else { throw FixtureFailure.closed }
            answer.append(contentsOf:buf.prefix(count))
        }
        guard answer.count <= 200_000, answer.last == 10 else { throw VxFailure.invalid }
        let json = try vxObject(answer)
        guard json["ok"] as? Bool == true else { throw VxFailure.invalid }
        starting = false
        return json
    }
}

final class AndroidInteropTests: XCTestCase {
    func testSwiftInitiatesAndroidReplies() throws { try exercise(true) }
    func testAndroidInitiatesSwiftReplies() throws { try exercise(false) }
    private func exercise(_ first: Bool) throws {
        let peer = try KotlinPeer()
        var ratchet = try AutomaticTests.endpoint(first)
        let sender = ratchet.pair.peer
        func packet(_ obj: VXJSON) throws -> VxPacket { try VxPacket.parse(vxText(obj,"packet")) }
        func pass(_ p: VxPacket) throws -> VXJSON {
            let result = try peer.call("receive",["packet":p.wire()])
            ratchet.delivered(p)
            return result
        }
        let offer = try packet(peer.call("start",["side": first ? "b":"a"]))
        let localOffer = try XCTUnwrap(ratchet.next())
        let result = try pass(localOffer)
        _ = try ratchet.receive(offer,from:sender)
        if first {
            let start = try XCTUnwrap(ratchet.next())
            let ack = try packet(pass(start))
            _ = try ratchet.receive(ack,from:sender)
        } else {
            _ = try ratchet.receive(packet(result),from:sender)
            let ack = try XCTUnwrap(ratchet.next())
            _ = try pass(ack)
        }
        XCTAssertTrue(ratchet.ready)
        XCTAssertEqual(try peer.call("reload")["ready"] as? Bool,true)
        ratchet = try JSONDecoder().decode(VxRatchet.self,from:JSONEncoder().encode(ratchet))
        let a = "iPhone → Android • café 🔒", b = "Android → iPhone • hello 📬"
        let outgoing = try ratchet.seal(vxData(["msgtype":"m.text","body":a]))
        XCTAssertFalse(try outgoing.wire().contains(a))
        XCTAssertEqual(try pass(outgoing)["text"] as? String,a)
        let incoming = try packet(peer.call("send",["text":b]))
        let clear = try XCTUnwrap(ratchet.receive(incoming,from:sender))
        XCTAssertEqual(try vxObject(clear)["body"] as? String,b)
        XCTAssertThrowsError(try ratchet.receive(incoming,from:sender))
        try sealed(peer:peer,ratchet:&ratchet)
    }

    private func sealed(peer: KotlinPeer, ratchet: inout VxRatchet) throws {
        let note = "fixture.test/log\n1\nfixture-checkpoint\n\nsigned note fixture\n"
        var box = VxMailbox()
        _ = try box.provision()
        let ref = "AAAAAAAAAAAAAAAAAAAAAA"
        let intro = try box.introduction(checkpoint:note,roster:"",reference:ref)
        let offer = try ratchet.seal(intro,mailbox:true)
        _ = try peer.call("receive",["packet":offer.wire()])
        ratchet.delivered(offer)
        box.posted(ref)
        let packet = try VxPacket.parse(vxText(peer.call("setup"),"packet"))
        let partner = ratchet.pair.peer
        let body = try XCTUnwrap(ratchet.receive(packet,from:partner))
        XCTAssertEqual(try box.offered(body),note)
        XCTAssertTrue(box.ready(roster:""))
        XCTAssertEqual(try peer.call("reload")["sealed"] as? Bool,true)
        box = try JSONDecoder().decode(VxMailbox.self,from:JSONEncoder().encode(box))
        let a = "Sealed from iPhone • 📬", b = "Sealed from Android • 🔒"
        let outbound = try box.prepare(vxData(["msgtype":"m.text","body":a]),checkpoint:note,
                                      reference:"AQEBAQEBAQEBAQEBAQEBAQ",roster:"",ratchet:&ratchet)
        XCTAssertFalse(String(decoding:outbound.body,as:UTF8.self).contains(a))
        let result = try peer.call("sealedReceive",["packet":String(decoding:outbound.body,as:UTF8.self)])
        XCTAssertEqual(result["text"] as? String,a)
        try box.sent(outbound.id)
        let wire = try vxText(peer.call("sealedSend",["text":b]),"packet",limit:100000)
        let post = try vxObject(Data(wire.utf8))
        let response = try vxData(["messages":[["id":vxText(post,"id"), "data":vxText(post,"data",limit:100000)]],
                                   "more":false] as VXJSON)
        let poll = try XCTUnwrap(box.poll(roster:""))
        let receipt = try XCTUnwrap(box.receive(response,request:poll,roster:"",ratchet:&ratchet) {
            guard $0 == note else { throw VxFailure.changed }
        })
        XCTAssertEqual(receipt.messages.count,1)
        let message = try XCTUnwrap(receipt.messages.first)
        XCTAssertEqual(try vxObject(message.content)["body"] as? String,b)
        XCTAssertEqual(try vxObject(receipt.ack)["ids"] as? [String],[try vxText(post,"id")])

        // Exercise Android's custom durations, including one longer than Int32.max.
        // A retry after reopening the local store must use the same ciphertext.
        for duration: Int64 in [37_000, 2_419_200_000] {
            let timed = try VxConversation.text(a,timer:duration)
            let pending = try box.prepare(timed,checkpoint:note,reference:VxMailbox.reference(),ratchet:&ratchet)
            XCTAssertEqual(pending.expires - pending.at,duration)
            box = try JSONDecoder().decode(VxMailbox.self,from:JSONEncoder().encode(box))
            ratchet = try JSONDecoder().decode(VxRatchet.self,from:JSONEncoder().encode(ratchet))
            let copy = try XCTUnwrap(box.pending())
            XCTAssertEqual(copy,pending)
            let request = String(decoding:copy.body,as:UTF8.self)
            XCTAssertFalse(request.contains(a))
            let reply = try peer.call("sealedReceive",["packet":request])
            XCTAssertEqual(reply["text"] as? String,a)
            XCTAssertEqual(reply["duration"] as? String,String(duration))
            try box.sent(copy.id)
            XCTAssertEqual(try peer.call("reload")["sealed"] as? Bool,true)

            let incoming = try peer.call("sealedSend",["text":b,"duration":String(duration)])
            let payload = try vxObject(Data(vxText(incoming,"packet",limit:100_000).utf8))
            let id = try vxText(payload,"id")
            let batch = try vxData(["messages":[["id":id,"data":vxText(payload,"data",limit:100_000)]],
                                    "more":false] as VXJSON)
            let accepted = try XCTUnwrap(box.receive(batch,request:poll,ratchet:&ratchet) {
                guard $0 == note else { throw VxFailure.changed }
            })
            let saved = try XCTUnwrap(accepted.messages.first)
            XCTAssertEqual(saved.expires - saved.at,duration)
            let line = VxLine(id:saved.eventID,own:false,body:saved.content,at:saved.at,expires:saved.expires)
            XCTAssertEqual(line.text,b)
            let repeated = try XCTUnwrap(box.receive(batch,request:poll,ratchet:&ratchet) { _ in
                XCTFail("Duplicate message reprocessed")
            })
            XCTAssertTrue(repeated.messages.isEmpty)
            XCTAssertEqual(try vxObject(repeated.ack)["ids"] as? [String],[id])
        }
    }
}
#endif
