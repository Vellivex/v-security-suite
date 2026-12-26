// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

private actor CopyTestStore {
    private var uploads = [Data]()
    func save(_ method: String, path: String, data: Data?, type: String) throws -> Data {
        guard method == "POST", path == "/_matrix/media/v3/upload", type == "application/octet-stream",
              let data else { throw VxFailure.invalid }
        uploads.append(data)
        return try vxData(["content_uri":"mxc://fixture.test/copy\(uploads.count)"])
    }
    func list() -> [Data] { uploads }
}

final class SeparateMediaTests: XCTestCase {
    func testEachRecipientGetsIndependentEncryptedFileAndShorterApplicableTimer() async throws {
        let account = UUID()
        let server = "fixture.test"
        let clear = Data("Reviewed synthetic attachment".utf8)
        let output = StudioOutput(document:try StudioDocument(clear,type:"text/plain"))
        let timers: [Int64] = [37_000,0,5_000]
        let targets = timers.enumerated().map { index,timer in
            let pair = VxPair(owner:"@owner:messenger.vellivex.com",peer:"@contact\(index):messenger.vellivex.com",
                              room:"!room\(index):fixture.test",mine:"LOCAL",other:"OTHER",
                              tag:vxDigest("review"),continuity:vxDigest("contact"))
            return VxScheduleTarget(session:account,pair:pair,identities:vxDigest("binding"),
                                    personal:timer,sharedID:nil,sharedDuration:0)
        }
        let copies = VxSeparateCopies(targets:targets)
        let store = CopyTestStore()
        let expected: [Int64] = [37_000,37_000,5_000]
        var urls = Set<String>()
        for (index,target) in targets.enumerated() {
            let wire = try await copies.upload(output,for:target,server:server) {
                try await store.save($0,path:$1,data:$2,type:$3)
            }
            for other in targets { XCTAssertNil(wire.range(of:Data(other.pair.peer.utf8))) }
            let at = vxNow()
            let expiry = try VxSealedRoute.expiry(wire,at:at,owner:"@sender:fixture.test")
            XCTAssertEqual(expiry-at,expected[index])
            let inner = try StudioTimed.view(wire,sentAt:at,expires:expiry,server:server,now:at)
            let file = try XCTUnwrap(vxObject(inner)["file"] as? VXJSON)
            XCTAssertTrue(urls.insert(try vxText(file,"url")).inserted)
            let uploaded = await store.list()
            let encrypted = try XCTUnwrap(uploaded.last)
            XCTAssertNotEqual(encrypted,clear)
            let read = try await StudioAttachment.download(inner,server:server) { _,_,_,_ in encrypted }
            XCTAssertEqual(read,clear)
            XCTAssertThrowsError(try StudioTimed.view(wire,sentAt:at,expires:expiry,server:server,now:expiry))
        }
        let all = await store.list()
        XCTAssertEqual(all.count,targets.count)
        XCTAssertEqual(Set(all).count,targets.count)
    }
}
