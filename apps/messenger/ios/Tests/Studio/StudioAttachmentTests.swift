// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
import UIKit
@testable import Vellivex

private actor StudioTestTransport {
    private var ciphertext = Data()
    var calls = 0

    func upload(_ method: String, _ path: String, _ data: Data?, _ type: String) throws -> Data {
        calls += 1
        XCTAssertEqual(method, "POST")
        XCTAssertEqual(path, "/_matrix/media/v3/upload")
        XCTAssertEqual(type, "application/octet-stream")
        ciphertext = try XCTUnwrap(data)
        return Data(#"{"content_uri":"mxc://fixture.test/sample"}"#.utf8)
    }

    func bytes() -> Data { ciphertext }
}

final class StudioAttachmentTests: XCTestCase {
    func testPrivateDocumentBoundariesAndContentChecks() throws {
        let prefix = String(repeating:"a",count:4095)
        for suffix in ["🌍", "\r\nNext"] {
            let document = try StudioDocument(Data((prefix+suffix).utf8),type:"text/plain")
            XCTAssertEqual(document.count,2)
            XCTAssertEqual(document.text(at:0),prefix)
            XCTAssertEqual(document.text(at:1),suffix)
            XCTAssertNil(document.text(at:2))
            XCTAssertNil(document.text(at:-1))
            XCTAssertThrowsError(try document.image(at:0))
            let output = StudioOutput(document:document)
            XCTAssertFalse(output.isCourier)
            XCTAssertFalse(output.allowsOnce)
            XCTAssertEqual(output.filename,"document.txt")
        }
        for separator in ["\r","\n","\r\n","\u{2028}","\u{2029}"] {
            let content = String(repeating:"Row"+separator,count:256)
            let doc = try StudioDocument(Data((content+"End").utf8),type:"text/csv")
            XCTAssertEqual(doc.count,2)
            XCTAssertEqual(doc.text(at:1),"End")
        }
        for bytes in [Data(),Data([0xff]),Data([65,0]),Data("  \n".utf8),Data("report\u{202e}txt".utf8)] {
            XCTAssertThrowsError(try StudioDocument(bytes,type:"text/plain"))
        }
        XCTAssertThrowsError(try StudioDocument(Data("markup".utf8),type:"text/html"))
        XCTAssertFalse(StudioDocument.accepts("text/plain",StudioAttachment.maximumBytes+1))
        XCTAssertFalse(StudioDocument.accepts("application/pdf",4_194_305))
        XCTAssertThrowsError(try StudioDocument(Data(repeating:65,count:128),type:"application/pdf"))
    }

    @MainActor
    func testRasterisedPDFPreviewAndLimits() throws {
        let writer = UIGraphicsPDFRenderer(bounds:CGRect(x:0,y:0,width:300,height:400))
        let data = writer.pdfData { output in
            for _ in 0..<2 {
                output.beginPage()
                output.cgContext.fill(CGRect(x:5,y:5,width:175,height:99))
            }
        }
        let doc = try StudioDocument(data,type:"application/pdf")
        XCTAssertEqual(doc.count,2)
        XCTAssertNil(doc.text(at:0))
        XCTAssertEqual(try doc.image(at:1).width,1152)
        XCTAssertThrowsError(try doc.image(at:2))
        XCTAssertEqual(StudioOutput(document:doc).filename,"document.pdf")
        XCTAssertThrowsError(try StudioDocument(data.prefix(75),type:"application/pdf"))
    }

    private func photo() async throws -> StudioOutput {
        let source = try StudioRendererTests.photo()
        let rendered = try await StudioRenderer.render(source, options: StudioOptions(mask: .whole, treatment: .cover))
        return try StudioOutput(render: rendered)
    }

    func testOnlyCiphertextUploadedAndDownloadRejectsCorruptedOrTruncatedBytes() async throws {
        let input = try await photo()
        let storage = StudioTestTransport()
        let content = try await StudioAttachment.upload(input, server: "fixture.test") {
            try await storage.upload($0, $1, $2, $3)
        }
        let cipher = await storage.bytes()
        XCTAssertNotEqual(input.data, cipher)
        XCTAssertEqual(input.data.count, cipher.count)
        XCTAssertTrue(StudioAttachment.recognizes(content))
        let recovered = try await StudioAttachment.download(content, server: "fixture.test") { method, path, body, _ in
            XCTAssertEqual(method, "GET")
            XCTAssertEqual(path, "/_matrix/client/v1/media/download/fixture.test/sample?allow_redirect=false")
            XCTAssertNil(body)
            return cipher
        }
        XCTAssertEqual(recovered, input.data)
        var mutated = cipher
        mutated[0] ^= 1
        for damaged in [mutated, cipher.dropLast(), cipher + Data([0])] {
            do {
                _ = try await StudioAttachment.download(content, server: "fixture.test") { _, _, _, _ in damaged }
                XCTFail("Accepted damaged ciphertext")
            } catch {}
        }
        XCTAssertThrowsError(try StudioAttachment.validate(content, server: "other.test"))
    }

    func testBlockedControlsAndForeignReferencesFailBeforeTransport() async throws {
        let source = try await photo()
        let stub = StudioTestTransport()
        let content = try await StudioAttachment.upload(source, server: "fixture.test") {
            try await stub.upload($0, $1, $2, $3)
        }
        let body = try vxObject(content)
        var variants = [Data]()
        for key in ["com.vellivex.view_once", "com.vellivex.timed_text", "url", "m.mentions",
                    "com.vellivex.profile.v1", "thumbnail_file"] {
            var changed = body
            changed[key] = VXJSON()
            variants.append(try vxData(changed))
        }
        for url in ["https://fixture.test/file", "mxc://other.test/document", "mxc://fixture.test/../item",
                    "mxc://fixture.test/path%2Fid", "mxc://fixture.test/sample?redirect"] {
            var changed = body
            var file = try XCTUnwrap(body["file"] as? VXJSON)
            file["url"] = url
            changed["file"] = file
            variants.append(try vxData(changed))
        }
        for invalid in variants {
            XCTAssertTrue(StudioAttachment.recognizes(invalid))
            do {
                _ = try await StudioAttachment.download(invalid, server: "fixture.test") { _, _, _, _ in
                    XCTFail("Invalid media made a request")
                    throw VxFailure.invalid
                }
                XCTFail("Invalid media was displayed")
            } catch {}
        }
        let calls = await stub.calls
        XCTAssertEqual(calls, 1)
    }

    #if targetEnvironment(simulator)
    @MainActor func testAndroidViewOnceInteroperability() async throws {
        let server = "fixture.test", account = "@receiver:fixture.test", room = "!test:fixture.test"
        let epoch = Data(repeating:42,count:32).sealedBase64URL
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:directory,withIntermediateDirectories:true)
        defer { try? FileManager.default.removeItem(at:directory) }
        let receipts = StudioOnceReceipts(directory:directory)
        let peer = try KotlinPeer()
        let input = try await photo()
        let storage = StudioTestTransport()
        let inner = try await StudioAttachment.upload(input,server:server) {
            try await storage.upload($0,$1,$2,$3)
        }
        let encrypted = await storage.bytes()
        let envelope = try StudioOnce.wrap(inner,epoch:epoch,server:server,timer:0)
        let result = try peer.call("mediaOpen", [
            "once":"yes","packet":String(decoding:envelope,as:UTF8.self),"bytes":encrypted.base64EncodedString()
        ])
        XCTAssertEqual(try vxText(result,"bytes"),input.data.base64EncodedString())
        for kind in ["photo","video"] {
            let sample = Data((0..<513).map { UInt8(truncatingIfNeeded:$0) })
            let sealed = try peer.call("mediaSeal",["kind":kind,"bytes":sample.base64EncodedString(),"once":"yes"])
            let packet = Data(try vxText(sealed,"packet").utf8)
            let ciphertext = try XCTUnwrap(Data(base64Encoded:try vxText(sealed,"bytes")))
            XCTAssertNotEqual(ciphertext,sample)
            let row = VxLine(id:"$"+kind,own:false,body:packet,at:vxNow(),expires:.max)
            XCTAssertNil(row.text)
            let limit = try VxSealedRoute.expiry(packet,at:row.at,owner:account)
            XCTAssertEqual(limit,.max)
            XCTAssertThrowsError(try StudioTimed.view(packet,sentAt:row.at,expires:limit,server:server,now:row.at))
            var operations = [String]()
            let transport: StudioTransport = { method,path,body,_ in
                operations.append(method)
                if method == "GET" {
                    XCTAssertTrue(path.hasPrefix("/_matrix/client/v1/media/download/"))
                    return ciphertext
                }
                XCTAssertEqual(path,StudioOnce.path)
                let grant = try vxObject(XCTUnwrap(body))
                XCTAssertEqual(try vxText(grant,"action"),"claim")
                XCTAssertEqual(try vxText(grant,"epoch"),epoch)
                XCTAssertEqual(try vxText(grant,"token"),try vxText(sealed,"claim"))
                return try vxData(["granted":true])
            }
            let read = try await StudioOnce.open(row,room:room,account:account,server:server,
                receipts:receipts,transport:transport,stillCurrent:{true})
            XCTAssertEqual(read,sample)
            XCTAssertEqual(operations,["GET","POST"])
            XCTAssertTrue(try receipts.contains(room:room,event:row.id))
            do {
                _ = try await StudioOnce.open(row,room:room,account:account,server:server,
                    receipts:StudioOnceReceipts(directory:directory),transport:transport,stillCurrent:{true})
                XCTFail("Reopened consumed media")
            } catch { }
            XCTAssertEqual(operations,["GET","POST"])
        }
    }

    @MainActor
    func testAndroidPDFTimerInteroperability() async throws {
        let writer = UIGraphicsPDFRenderer(bounds:CGRect(x:0,y:0,width:160,height:160))
        let data = writer.pdfData { output in
            output.beginPage()
            output.cgContext.fill(CGRect(x:4,y:4,width:60,height:100))
        }
        let input = StudioOutput(document:try StudioDocument(data,type:"application/pdf"))
        let storage = StudioTestTransport()
        let original = try await StudioAttachment.upload(input,server:"fixture.test") {
            try await storage.upload($0, $1, $2, $3)
        }
        let bytes = await storage.bytes()
        let peer = try KotlinPeer()
        let wire = try StudioTimed.wrap(original,duration:37_000,server:"fixture.test")
        let result = try peer.call("mediaOpen",[
            "bytes":bytes.base64EncodedString(),"packet":String(decoding:wire,as:UTF8.self),"duration":"37000"
        ])
        XCTAssertEqual(result["bytes"] as? String,data.base64EncodedString())
        let response = try peer.call("mediaSeal",[
            "kind":"pdf","bytes":data.base64EncodedString(),"duration":"37000"
        ])
        let packet = Data(try vxText(response,"packet").utf8)
        let sent = vxNow(), deadline = sent + 37_000
        XCTAssertEqual(try VxSealedRoute.expiry(packet,at:sent,owner:"@bravo:fixture.test"),deadline)
        let open = try StudioTimed.view(packet,sentAt:sent,expires:deadline,server:"fixture.test",now:sent)
        let secret = try XCTUnwrap(Data(base64Encoded:try vxText(response,"bytes")))
        let decoded = try await StudioAttachment.download(open,server:"fixture.test") { _,_,_,_ in secret }
        XCTAssertEqual(decoded,data)
        XCTAssertEqual(try StudioDocument(decoded,type:"application/pdf").count,1)
        XCTAssertThrowsError(try StudioTimed.view(packet,sentAt:sent,expires:deadline,server:"fixture.test",now:deadline))
    }

    func testAndroidAttachmentInteroperability() async throws {
        let input = try await photo()
        let storage = StudioTestTransport()
        let inner = try await StudioAttachment.upload(input, server: "fixture.test") {
            try await storage.upload($0, $1, $2, $3)
        }
        let encrypted = await storage.bytes()
        let peer = try KotlinPeer()
        let reply = try peer.call("mediaOpen", [
            "bytes": encrypted.base64EncodedString(), "packet": String(decoding: inner, as: UTF8.self)
        ])
        XCTAssertEqual(reply["bytes"] as? String, input.data.base64EncodedString())
        let wrapped = try StudioTimed.wrap(inner, duration:37_000, server:"fixture.test")
        let short = try peer.call("mediaOpen", [
            "bytes": encrypted.base64EncodedString(), "packet": String(decoding:wrapped, as:UTF8.self),
            "duration":"37000"
        ])
        XCTAssertEqual(short["bytes"] as? String, input.data.base64EncodedString())
        XCTAssertEqual(short["duration"] as? String, "37000")
        let text = Data("Reviewed document • test content".utf8)
        let inputText = StudioOutput(document:try StudioDocument(text,type:"text/plain"))
        let document = try await StudioAttachment.upload(inputText,server:"fixture.test") {
            try await storage.upload($0, $1, $2, $3)
        }
        let bytes = await storage.bytes()
        XCTAssertNotEqual(bytes,text)
        for timer in [false,true] {
            let value = timer ? try StudioTimed.wrap(document,duration:37_000,server:"fixture.test") : document
            var request = ["bytes":bytes.base64EncodedString(),"packet":String(decoding:value,as:UTF8.self)]
            if timer { request["duration"] = "37000" }
            let result = try peer.call("mediaOpen",request)
            XCTAssertEqual(result["bytes"] as? String,text.base64EncodedString())
        }
        for kind in ["photo", "video", "voice", "document"] {
            let sample = kind == "document" ? text : Data((0..<513).map { UInt8(truncatingIfNeeded: $0) })
            let response = try peer.call("mediaSeal", ["kind": kind, "bytes": sample.base64EncodedString()])
            let ciphertext = try XCTUnwrap(Data(base64Encoded: try vxText(response, "bytes")))
            let envelope = Data(try vxText(response, "packet").utf8)
            XCTAssertNotEqual(sample, ciphertext)
            let result = try await StudioAttachment.download(envelope, server: "fixture.test") { _, _, _, _ in ciphertext }
            XCTAssertEqual(result, sample)
            let other = try peer.call("mediaSeal", [
                "kind":kind, "bytes":sample.base64EncodedString(), "duration":"2419200000"
            ])
            let box = Data(try vxText(other,"packet").utf8)
            let sent = vxNow(), deadline = sent + 2_419_200_000
            XCTAssertEqual(try VxSealedRoute.expiry(box,at:sent,owner:"@bravo:fixture.test"),deadline)
            let live = try StudioTimed.view(box,sentAt:sent,expires:deadline,server:"fixture.test",now:deadline-1)
            let secret = try XCTUnwrap(Data(base64Encoded:try vxText(other,"bytes")))
            let decoded = try await StudioAttachment.download(live,server:"fixture.test") { _,_,_,_ in secret }
            XCTAssertEqual(decoded,sample)
            XCTAssertThrowsError(try StudioTimed.view(box,sentAt:sent,expires:deadline,server:"fixture.test",now:deadline))
        }
    }
    #endif
}
