// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class StudioTimedTests: XCTestCase {
    private let server = "fixture.test"
    private let owner = "@alice:fixture.test"
    private let at: Int64 = 1_800_000_000_000
    private let timer = "com.vellivex.timed_text"
    private let forwarded = "com.vellivex.forwarded"
    private let fallback = "Disappearing message · open in an updated Vellivex Messenger"

    // Synthetic descriptors only. No network, account, stored media or real keys.
    private func ordinary(_ type: String = "m.image", mime: String = "image/jpeg",
                          name: String = "photo.jpg", voice: Bool = false) throws -> Data {
        let key: VXJSON = ["kty":"oct", "alg":"A256CTR", "ext":true, "key_ops":["encrypt","decrypt"],
                           "k":Data(repeating:42,count:32).sealedBase64URL]
        let file: VXJSON = ["v":"v2","url":"mxc://fixture.test/sample","key":key,
                            "iv":Data(repeating:0,count:16).sealedBase64URL,
                            "hashes":["sha256":Data(repeating:6,count:32).sealedBase64URL]]
        var info: VXJSON = ["size":513,"mimetype":mime]
        var body: VXJSON = ["msgtype":type,"body":name,"filename":name,"file":file]
        if voice {
            body["org.matrix.msc3245.voice"] = VXJSON()
            body["org.matrix.msc1767.audio"] = ["duration":2000,"waveform":[Int]()] as VXJSON
            info["duration"] = 2000
        }
        body["info"] = info
        return try vxData(body)
    }

    private func packet(_ fields: VXJSON) throws -> Data {
        try vxData(["msgtype":"m.text","body":fallback,timer:fields] as VXJSON)
    }

    func testSharedIndexRechecksExpiryAndOmitsClosedAndInvalidFiles() throws {
        let file = try ordinary("m.file",mime:"text/plain",name:"private.txt")
        let photo = try ordinary()
        let wrapped = try StudioTimed.wrap(file,duration:37_000,server:server)
        let rows = [
            VxLine(id:"first",own:true,body:photo,at:at,expires:.max),
            VxLine(id:"file",own:false,body:wrapped,at:at+1,expires:at+37_001),
            VxLine(id:"stale",own:false,body:wrapped,at:at+1,expires:.max),
            VxLine(id:"closed",own:false,body:photo,at:at,expires:.max,onceClosed:true),
            VxLine(id:"invalid",own:false,body:Data(),at:at,expires:.max)
        ]
        let items = StudioSharedItem.index(rows,now:at+10,server:server)
        XCTAssertEqual(items.map(\.category),[.files,.photos])
        let first = try XCTUnwrap(items.first)
        XCTAssertFalse(first.description.contains("private"))
        XCTAssertNoThrow(try first.open(rows,now:at+37_000,server:server))
        XCTAssertThrowsError(try first.open(rows,now:at+37_001,server:server))
        XCTAssertThrowsError(try first.open(rows+rows,now:at+10,server:server))
        XCTAssertThrowsError(try first.open([],now:at+10,server:server))
        XCTAssertTrue(StudioSharedItem.index(rows,now:at+10,server:"other.test").isEmpty)
        XCTAssertEqual(StudioSharedItem.index(rows,now:at+37_001,server:server).map(\.category),[.photos])
    }

    func testDocumentTimerVersionMustMatchAndroidFileClass() throws {
        for (mime,name,expected) in [("text/plain","document.txt",3),("application/pdf","document.pdf",4)] {
            let media = try ordinary("m.file",mime:mime,name:name)
            let wire = try StudioTimed.wrap(media,duration:37_000,server:server)
            let body = try vxObject(wire)
            var fields = try XCTUnwrap(body[timer] as? VXJSON)
            XCTAssertEqual(try vxInt(fields["version"]),Int64(expected))
            let end = try VxSealedRoute.expiry(wire,at:at,owner:owner)
            XCTAssertEqual(end,at+37_000)
            let opened = try StudioTimed.view(wire,sentAt:at,expires:end,server:server,now:end-1)
            XCTAssertEqual(try vxText(vxObject(opened),"filename"),name)
            XCTAssertThrowsError(try StudioTimed.view(wire,sentAt:at,expires:end,server:server,now:end))
            for variant in 1...5 where variant != expected {
                fields["version"] = variant
                let wrong = try packet(fields)
                XCTAssertTrue(StudioAttachment.recognizes(wrong))
                XCTAssertThrowsError(try VxSealedRoute.expiry(wrong,at:at,owner:owner))
                XCTAssertThrowsError(try StudioTimed.view(wrong,sentAt:at,expires:end,server:server,now:at))
            }
        }
    }

    func testAndroidV2OnlyExposesMediaDuringAuthenticatedInterval() throws {
        let samples = try [
            ordinary(), ordinary("m.video",mime:"video/mp4",name:"video.mp4"),
            ordinary("m.audio",mime:"audio/mp4",name:"voice.m4a",voice:true),
            ordinary("m.audio",mime:"audio/mpeg",name:"clip.mp3")
        ]
        for media in samples {
            XCTAssertEqual(try VxSealedRoute.expiry(media,at:at,owner:owner),.max)
            XCTAssertEqual(try StudioTimed.view(media,sentAt:at,expires:.max,server:server,now:at),media)
            XCTAssertThrowsError(try StudioTimed.view(media,sentAt:at,expires:at+37_000,server:server,now:at))
            for duration: Int64 in [1_000,37_000,2_419_200_000] {
                let content = try StudioTimed.wrap(media,duration:duration,server:server)
                let body = try vxObject(content)
                XCTAssertEqual(Set(body.keys),["msgtype","body",timer])
                XCTAssertEqual(body["body"] as? String,fallback)
                let fields = try XCTUnwrap(body[timer] as? VXJSON)
                XCTAssertEqual(Set(fields.keys),["version","duration_ms","media"])
                XCTAssertEqual(try vxInt(fields["version"]),2)
                XCTAssertEqual(try vxInt(fields["duration_ms"]),duration)
                XCTAssertFalse(try StudioTimed.isForwarded(content))
                XCTAssertTrue(StudioAttachment.recognizes(content))
                XCTAssertThrowsError(try StudioAttachment.validate(content,server:server))
                let end = try VxSealedRoute.expiry(content,at:at,owner:owner)
                XCTAssertEqual(end,at+duration)
                for time in [at,end-1] {
                    let preview = try StudioTimed.view(content,sentAt:at,expires:end,server:server,now:time)
                    XCTAssertEqual(try vxObject(preview) as NSDictionary,try vxObject(media) as NSDictionary)
                }
                for time: Int64 in [-1,0,at-1,end,end+1,.max] {
                    XCTAssertThrowsError(try StudioTimed.view(content,sentAt:at,expires:end,server:server,now:time))
                }
                for stale: Int64 in [end-1,end+1,.max] {
                    XCTAssertThrowsError(try StudioTimed.view(content,sentAt:at,expires:stale,server:server,now:at))
                }
                XCTAssertThrowsError(try StudioTimed.view(content,sentAt:at-1,expires:end,server:server,now:at))
                XCTAssertThrowsError(try StudioTimed.view(content,sentAt:at,expires:end,server:"other.test",now:at))
            }
        }
    }

    func testAndroidForwardedFlagMustBeAnExplicitTrueBoolean() throws {
        var fields: VXJSON = ["version":2,"duration_ms":37_000,"media":try vxObject(ordinary()),forwarded:true]
        let valid = try packet(fields)
        XCTAssertTrue(try StudioTimed.isForwarded(valid))
        XCTAssertEqual(try VxSealedRoute.expiry(valid,at:at,owner:owner),at+37_000)
        _ = try StudioTimed.view(valid,sentAt:at,expires:at+37_000,server:server,now:at)
        for flag: Any in [false,1,"true",NSNull()] as [Any] {
            fields[forwarded] = flag
            let invalid = try packet(fields)
            XCTAssertThrowsError(try StudioTimed.isForwarded(invalid))
            XCTAssertThrowsError(try VxSealedRoute.expiry(invalid,at:at,owner:owner))
        }
    }

    func testInvalidTimerOrFileCannotBecomePermanentMedia() throws {
        let photo = try ordinary()
        let file = try ordinary("m.file",mime:"application/octet-stream",name:"unreviewed.bin")
        for mime in ["application/pdf","text/plain"] {
            let document = try ordinary("m.file",mime:mime,name:"sample")
            let wrapped = try StudioTimed.wrap(document,duration:37_000,server:server)
            XCTAssertEqual(try VxSealedRoute.expiry(wrapped,at:at,owner:owner),at+37_000)
            XCTAssertThrowsError(try StudioTimed.view(wrapped,sentAt:at,expires:at+37_000,server:server,now:at+37_000))
        }
        let base: VXJSON = ["version":2,"duration_ms":37_000,"media":try vxObject(photo)]
        let valid = try packet(base)
        for duration: Int64 in [-1,0,999,1_001,2_419_201_000,.max] {
            XCTAssertThrowsError(try StudioTimed.wrap(photo,duration:duration,server:server))
        }
        XCTAssertThrowsError(try StudioTimed.wrap(file,duration:37_000,server:server))
        XCTAssertThrowsError(try StudioTimed.wrap(valid,duration:37_000,server:server))
        var invalid = [Data]()
        for value: Any in [true,"37000",37_000.25,-1,0,999,1_001,2_419_201_000,NSNull()] as [Any] {
            var fields = base
            fields["duration_ms"] = value
            invalid.append(try packet(fields))
        }
        for version: Any in [true,1,3,4,"2",NSNull()] as [Any] {
            var fields = base
            fields["version"] = version
            invalid.append(try packet(fields))
        }
        for forbidden in ["file","url","m.mentions","com.vellivex.view_once","com.vellivex.call",forwarded] {
            var body = try vxObject(valid)
            body[forbidden] = true
            invalid.append(try vxData(body))
            var nested = try vxObject(photo)
            nested[forbidden] = true
            var fields = base
            fields["media"] = nested
            invalid.append(try packet(fields))
        }
        for nested in [file,valid] {
            var fields = base
            fields["media"] = try vxObject(nested)
            invalid.append(try packet(fields))
        }
        for field in ["body","msgtype",timer] {
            var body = try vxObject(valid)
            body[field] = "invalid"
            invalid.append(try vxData(body))
        }
        for bad in invalid {
            XCTAssertThrowsError(try VxSealedRoute.expiry(bad,at:at,owner:owner))
            XCTAssertThrowsError(try StudioTimed.view(bad,sentAt:at,expires:at+37_000,server:server,now:at))
            XCTAssertThrowsError(try StudioTimed.view(bad,sentAt:at,expires:.max,server:server,now:at))
        }
    }

    func testDeadlineMustNotOverflowOrCollideWithUntimedSentinel() throws {
        let duration: Int64 = 2_419_200_000
        let valid = try StudioTimed.wrap(ordinary(),duration:duration,server:server)
        for stamp: Int64 in [0,-1,Int64.max-duration,Int64.max-duration+1,.max] {
            XCTAssertThrowsError(try VxSealedRoute.expiry(valid,at:stamp,owner:owner))
            XCTAssertThrowsError(try StudioTimed.view(valid,sentAt:stamp,expires:.max,server:server,now:stamp))
        }
    }
}
