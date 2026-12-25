// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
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
        for kind in ["photo", "video", "voice"] {
            let sample = Data((0..<513).map { UInt8(truncatingIfNeeded: $0) })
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
