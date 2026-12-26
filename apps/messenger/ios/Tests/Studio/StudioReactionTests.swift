// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
import Foundation
@testable import Vellivex

final class StudioReactionTests: XCTestCase {
    func testAndroidCatalogueAndKeywordSearch() {
        let book = StudioStickerBook(owner:UUID())
        XCTAssertEqual(StudioReaction.gifs.compactMap(\.clip),
            ["hello","thanks","love","yes","no","laugh","cheers","wow","bravo","goodnight"])
        XCTAssertEqual(StudioReaction.stickers.map(\.design),Array(0..<24))
        for pack in ["Replies","Feelings","Cheers"] {
            XCTAssertEqual(book.results(gifs:false,pack:pack,query:"").count,8)
        }
        XCTAssertEqual(book.results(gifs:true,pack:"All",query:"  MOÓN  sleep ").first?.label,"Good night")
        XCTAssertEqual(book.results(gifs:false,pack:"Cheers",query:"cake  party").first?.label,"Happy birthday")
        XCTAssertTrue(book.results(gifs:false,pack:"Feelings",query:"cake").isEmpty)
        XCTAssertTrue(book.results(gifs:true,pack:"All",query:"../hello.gif").isEmpty)
    }

    func testCustomStickerAndFavouriteIsolation() throws {
        let owner = UUID()
        var book = StudioStickerBook(owner:owner)
        let a = try XCTUnwrap(StudioReaction.custom("Hello",2))
        let b = try XCTUnwrap(StudioReaction.custom("Thanks",19))
        book.stars = [a,StudioReaction.gifs[0]]
        XCTAssertFalse(book.valid(for:owner))
        book.replace(nil,with:a)
        book.replace(a,with:b)
        XCTAssertTrue(book.valid(for:owner))
        XCTAssertFalse(book.valid(for:UUID()))
        XCTAssertEqual(book.results(gifs:false,pack:"Favourites",query:""),[b])
        XCTAssertEqual(book.results(gifs:true,pack:"Favourites",query:""),[StudioReaction.gifs[0]])
        let encoded = try JSONEncoder().encode(book)
        XCTAssertEqual(try JSONDecoder().decode(StudioStickerBook.self,from:encoded),book)
        book.replace(nil,with:b)
        XCTAssertFalse(book.valid(for:owner))
        book.replace(b,with:nil)
        XCTAssertFalse(book.stars.contains(b))
        book.mine = StudioReaction.gifs
        XCTAssertFalse(book.valid(for:owner))
        book.mine = (0..<129).compactMap { StudioReaction.custom(String($0),1) }
        XCTAssertFalse(book.valid(for:owner))
        for text in [""," hi","bye ","a\nb","hi\u{202e}","a\u{2028}b",String(repeating:"🌙",count:13)] {
            XCTAssertNil(StudioReaction.custom(text,0))
        }
        XCTAssertNil(StudioReaction.custom("Hello",24))
    }

    func testEveryBundledAsset() throws {
        for clip in StudioReaction.gifs.compactMap(\.clip) {
            let url = try XCTUnwrap(Bundle.main.url(forResource:clip,withExtension:"gif",subdirectory:"reaction-gifs"))
            let bytes = try Data(contentsOf:url)
            let gif = try XCTUnwrap(ReactionGIF(bytes))
            XCTAssertEqual(gif.width,160)
            XCTAssertEqual(gif.height,112)
            XCTAssertEqual(gif.delays.count,clip == "goodnight" ? 8 : 12)
            XCTAssertTrue(gif.animates)
            XCTAssertNil(ReactionGIF(bytes.dropLast()))
            XCTAssertNil(ReactionGIF(bytes + Data([0])))
        }
    }

    func testGIFStructureAndFrameBudgets() throws {
        // Tiny synthetic 1×1 image records. The decoder must reject offsets
        // outside the logical screen and malformed data sub-blocks.
        func stream(_ n: Int, side: Int = 1) -> Data {
            let word = [UInt8(side%256),UInt8(side/256)]
            var bytes = Data("GIF89a".utf8) + Data(word+word+[0,0,0])
            for _ in 0..<n { bytes.append(contentsOf:[44,0,0,0,0,1,0,1,0,0,2,2,68,1,0]) }
            bytes.append(59)
            return bytes
        }
        let valid = stream(2)
        for n in 0..<valid.count { XCTAssertNil(ReactionGIF(valid.prefix(n))) }
        for (i,b): (Int,UInt8) in [(0,0),(6,0),(13,0),(14,1),(18,2),(22,128),(23,9),(24,255)] {
            var invalid = valid
            invalid[i] = b
            XCTAssertNil(ReactionGIF(invalid))
        }
        XCTAssertNil(ReactionGIF(stream(0)))
        XCTAssertNil(ReactionGIF(stream(181)))
        XCTAssertNil(ReactionGIF(stream(2,side:65535)))
        XCTAssertTrue(try XCTUnwrap(ReactionGIF(stream(180))).animates)
        XCTAssertTrue(try XCTUnwrap(ReactionGIF(stream(29,side:1280))).animates)
        XCTAssertFalse(try XCTUnwrap(ReactionGIF(stream(30,side:1280))).animates)
        XCTAssertFalse(try XCTUnwrap(ReactionGIF(stream(2,side:1281))).animates)
    }
}

#if canImport(UIKit)
import UIKit

final class StudioReactionMediaTests: XCTestCase {
    @MainActor func testArtworkAndSealedTimerRoundTrip() async throws {
        let custom = try XCTUnwrap(StudioReaction.custom("Private / label",2))
        let server = "fixture.test", at: Int64 = 1_800_000_000_000
        for (item,moving,name) in [(custom,false,"Sticker.png"),(custom,true,"Sticker.gif"),
                                   (StudioReaction.gifs[0],false,"hello.gif")] {
            let output = try StudioOutput(reaction:item,animated:moving)
            XCTAssertEqual(output.filename,name)
            XCTAssertFalse(output.requiresHardened || output.isCourier || output.allowsOnce)
            var encrypted = Data()
            let raw = try await StudioAttachment.upload(output,server:server) { method,_,body,type in
                XCTAssertEqual(method,"POST")
                XCTAssertEqual(type,"application/octet-stream")
                encrypted = try XCTUnwrap(body)
                return try vxData(["content_uri":"mxc://fixture.test/sample"])
            }
            XCTAssertNotEqual(encrypted,output.data)
            XCTAssertEqual(try vxText(vxObject(raw),"msgtype"),"m.image")
            let wrapped = try StudioTimed.wrap(raw,duration:37_000,server:server)
            let end = try VxSealedRoute.expiry(wrapped,at:at,owner:"@alice:fixture.test")
            XCTAssertEqual(end,at+37_000)
            XCTAssertThrowsError(try StudioTimed.view(wrapped,sentAt:at,expires:end,server:server,now:end))
            let content = try StudioTimed.view(wrapped,sentAt:at,expires:end,server:server,now:end-1)
            let data = try await StudioAttachment.download(content,server:server) { _,_,_,_ in encrypted }
            XCTAssertEqual(output.data,data)
            if name.hasSuffix(".png") {
                XCTAssertEqual(UIImage(data:data)?.cgImage?.width,512)
            } else {
                let deadline = StudioAttachmentLifetime(expires:.max)
                let frames = try ReactionFrames(data,lifetime:deadline)
                XCTAssertEqual(frames.layout.width,moving ? 192 : 160)
                XCTAssertEqual(frames.layout.delays.count,moving ? 10 : 12)
                for i in frames.layout.delays.indices { _ = try await frames.frame(i) }
                deadline.revoke()
                do { _ = try await frames.frame(1); XCTFail("Read after revocation") }
                catch is CancellationError {}
                XCTAssertThrowsError(try ReactionFrames(data,lifetime:.init(expires:.max,viewOnce:true)))
            }
        }
    }
}
#endif
