// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif
@testable import Vellivex

final class VCipherTransferTests: XCTestCase {
    static func envelope(count: Int = 40) -> String {
        func field(_ size: Int) -> String { Data(repeating: 0, count: size).base64EncodedString() }
        return """
        {"type":"VCMESSAGE2","id":"00000000000000000000000000000000","from":"\(field(32))","to":"\(field(32))","iv":"\(field(12))","wrapped":"\(field(384))","cipher":"\(field(count))","signature":"\(field(64))"}
        """
    }

    private func card() throws -> String {
        func field(_ data: Data) -> String {
            data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
                .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        }
        let publicKey = P256.Signing.PrivateKey().publicKey.x963Representation
        let rsa: [String: Any] = ["kty": "RSA", "e": "AQAB", "alg": "RSA-OAEP-256",
                                  "n": field(Data(repeating: 0xff, count: 384)), "ext": true, "key_ops": ["encrypt"]]
        let ec: [String: Any] = ["kty": "EC", "crv": "P-256", "ext": true, "key_ops": ["verify"],
                                 "x": field(publicKey.dropFirst().prefix(32)), "y": field(publicKey.suffix(32))]
        let raw = try JSONSerialization.data(withJSONObject: ["type": "PLCONTACT1", "enc": rsa, "sig": ec])
        return String(decoding: raw, as: UTF8.self)
    }

    func testStrictPublicCardAndEncryptedOnly() throws {
        let good = Self.envelope()
        XCTAssertEqual(try VCipherTransfer("\n \(good) \r").text, good)
        XCTAssertEqual(try VCipherTransfer(good).kind, .message)
        let publicCard = try card()
        XCTAssertEqual(try VCipherTransfer(publicCard).kind, .card)
        for bad in [
            "a secret", "[]", "{}", good + " extra",
            good.replacingOccurrences(of: "VCMESSAGE2", with: "VCVAULT2"),
            good.replacingOccurrences(of: "{", with: "{\"private\":true,"),
            good.replacingOccurrences(of: "{", with: "{\"\\u0069d\":\"hidden\","),
            good.replacingOccurrences(of: "}", with: ",}"),
            String(repeating: " ", count: VCipherTransfer.byteLimit) + good,
            publicCard.replacingOccurrences(of: "encrypt", with: "decrypt"),
            publicCard.replacingOccurrences(of: "true", with: "1"),
            Self.envelope(count: 15), Self.envelope(count: 6001)
        ] {
            XCTAssertThrowsError(try VCipherTransfer(bad))
        }
    }

    func testReverseOrderDuplicateAndMaximumSize() throws {
        let item = try VCipherTransfer(Self.envelope(count: 6000))
        let inner = try VCipherTransfer.chatContent(item.text)
        XCTAssertTrue(inner.count > 4_096 && inner.count <= VCipherTransfer.byteLimit)
        let content = try JSONSerialization.jsonObject(with: inner) as? [String: String]
        XCTAssertEqual(content?["body"], item.text)
        XCTAssertEqual(content?["msgtype"], "m.text")
        XCTAssertThrowsError(try VCipherTransfer.chatContent(String(repeating: "a", count: 5_000)))
        XCTAssertTrue(item.frames.count > 20)
        let reversed = Array(item.frames.reversed())
        var collector = VCipherTransfer.Collector()
        XCTAssertNil(try collector.add(reversed[0], now: 0))
        XCTAssertNil(try collector.add(reversed[0], now: 1))
        XCTAssertEqual(collector.received, 1)
        for frame in reversed.dropFirst().dropLast() { XCTAssertNil(try collector.add(frame, now: 2)) }
        XCTAssertEqual(try collector.add(try XCTUnwrap(reversed.last), now: 300)?.text, item.text)
        XCTAssertEqual(collector.received, 0)
    }

    func testRejectsClockReversalMixesCorruptionAndInvalidSequence() throws {
        let frames = try VCipherTransfer(Self.envelope()).frames
        let different = try VCipherTransfer(Self.envelope(count: 41)).frames
        var collector = VCipherTransfer.Collector()
        XCTAssertNil(try collector.add(frames[0], now: 7))
        XCTAssertThrowsError(try collector.add(different[1], now: 8))
        XCTAssertThrowsError(try collector.add(frames[1], now: 6))
        XCTAssertNil(try collector.add(frames[0], now: 0))
        XCTAssertThrowsError(try collector.add(frames[1], now: 301))
        XCTAssertThrowsError(try collector.add(frames[0] + "A"))
        XCTAssertThrowsError(try collector.add(frames[0].replacingOccurrences(of: "|0|", with: "|00|")))
        let wrong = frames.map { String($0.prefix(6)) + String(repeating: "0", count: 64) + String($0.dropFirst(70)) }
        for frame in wrong.dropLast() { XCTAssertNil(try collector.add(frame)) }
        XCTAssertThrowsError(try collector.add(try XCTUnwrap(wrong.last)))
        XCTAssertEqual(collector.received, 0)
    }
}
