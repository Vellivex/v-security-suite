// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class VVaultTests: XCTestCase {
    // Public fictional data from tests/fixtures/mobile, generated with Python.
    private let valid = #"{"format":"VVAULT","version":1,"kdf":"PBKDF2-SHA256","iterations":600000,"cipher":"AES-256-GCM","salt":"KWTQ/gpGZQmkpsbLFAQC4g==","iv":"XELHq8Mu7ODfH6hm","ciphertext":"RM9YBqMhvXiM4+AzzzFGVl/PjeF/1e6gGJmxrf5WwH5ulSNoKmUIl44uQfs="}"#
    private let phrase = "synthetic orchard river 42"

    func testPublicFixtureAndStructureOnlyRelay() throws {
        let envelope = try VVaultPackage(" \t" + valid + "\r\n")
        XCTAssertEqual(envelope.text, valid)
        XCTAssertEqual(try VVaultCrypto.decrypt(envelope, passphrase: phrase), "Café 🔐\n<b>plain text</b>")
        XCTAssertThrowsError(try VVaultCrypto.decrypt(envelope, passphrase: "incorrect synthetic phrase 42"))
        let altered = try VVaultPackage(valid.replacingOccurrences(of: "RM9Y", with: "Rc9Y"))
        XCTAssertTrue(altered.fitsChat)
        XCTAssertThrowsError(try VVaultCrypto.decrypt(altered, passphrase: phrase))
        XCTAssertFalse(String(reflecting: envelope).contains("RM9Y"))
    }

    func testWebCryptoFixturePreservesBOMNewlinesNULAndOriginalPassphraseBytes() throws {
        // Produced with the repository's apps/vault/crypto.js using Web Crypto.
        let packet = try VVaultPackage(#"{"format":"VVAULT","version":1,"kdf":"PBKDF2-SHA256","iterations":600000,"cipher":"AES-256-GCM","salt":"hsUUcpLhO+QHFADHBl7w2g==","iv":"/uThpHxcs85B7yEr","ciphertext":"VQKjKkBawQdNhG0ttzYURuOZKwI14MpyaU9Jf3rGAliPsGgnO8pKvNO4xkUeaDd444MuTdQ="}"#)
        let raw = try XCTUnwrap(Data(base64Encoded: "ICBGw61jdGlvbmFsIGNsw6nMgSDwn6WdACAg"))
        let expected = try XCTUnwrap(Data(base64Encoded: "77u/IFRoaXMgaXMgYSBmaXh0dXJlDQrZodmiIPCflJAAIGXMgQ=="))
        let result = try VVaultCrypto.decrypt(packet, passphrase: String(decoding: raw, as: UTF8.self))
        XCTAssertEqual(Data(result.utf8), expected)
    }

    func testRoundTripUsesFreshSaltAndNonceAndChecksUTF8Limit() throws {
        let message = String(repeating: "📬", count: 32_768)
        let password = String(repeating: "🐾", count: 512)
        let first = try VVaultCrypto.encrypt(message, passphrase: password)
        let second = try VVaultCrypto.encrypt(message, passphrase: password)
        XCTAssertNotEqual(first.salt, second.salt)
        XCTAssertNotEqual(first.iv, second.iv)
        XCTAssertNotEqual(first.ciphertext, second.ciphertext)
        XCTAssertEqual(first.ciphertext.count, VVaultPackage.plaintextLimit + 16)
        XCTAssertEqual(try VVaultCrypto.decrypt(VVaultPackage(first.text), passphrase: password), message)
        XCTAssertFalse(first.fitsChat)
        XCTAssertThrowsError(try VVaultCrypto.encrypt(message + "x", passphrase: password))
        XCTAssertThrowsError(try VVaultCrypto.encrypt("", passphrase: phrase))
        XCTAssertThrowsError(try VVaultCrypto.encrypt("test", passphrase: password + "x"))
        XCTAssertThrowsError(try VVaultCrypto.encrypt("test", passphrase: String(repeating: "a", count: 13)))
        XCTAssertThrowsError(try VVaultCrypto.decrypt(first, passphrase: password + "x"))
    }

    func testStrictEnvelopeRejectsAmbiguitiesAndNonCanonicalBase64() throws {
        func edit(_ old: String, _ new: String) -> String { valid.replacingOccurrences(of: old, with: new) }
        let android = edit("/", "\\/").replacingOccurrences(of: "600000", with: "6e5")
            .replacingOccurrences(of: #""version":1"#, with: #""version":1.00"#)
        XCTAssertEqual(try VVaultPackage(android).text, valid)
        for invalid in [
            "", "[]", "{}", valid + "{}", String(valid.dropLast()), valid + "\u{0}",
            edit("{", #"{"other":0,"#), edit("{", #"{"version":1,"#),
            edit("{", #"{"\u0076ersion":1,"#), edit("{", #"{"f\u006frmat":"VVAULT","#),
            edit(#""version":1"#, #""version":true"#), edit(#""version":1"#, #""version":"1""#),
            edit("600000", "599999"), edit("600000", "600000.00000000000001"),
            edit("600000", "0600000"), edit("600000", "6e102400"), edit("600000", "[600000]"),
            edit("PBKDF2-SHA256", "pbkdf2-sha256"), edit("AES-256-GCM", "AES-128-GCM"),
            edit("KWTQ/", "KWTQ_"), edit("C4g==", "C4h=="), edit("C4g==", "C4g"),
            edit("XELH", "XEL"), edit("XELH", "XELHAAAA"), edit("RM9Y", "R M9Y"),
            edit("RM9Y", "RM9Y\n"), String(repeating: " ", count: 200_000) + valid
        ] {
            XCTAssertThrowsError(try VVaultPackage(invalid))
        }
    }

    func testSeparatesVCipherVaultIdentityAndOrdinaryMessages() throws {
        let cipher = VCipherTransferTests.envelope()
        let identity = #"{"type":"VCVAULT2","card":{},"cipher":"x","iv":"x","salt":"x"}"#
        XCTAssertThrowsError(try VVaultPackage(cipher))
        XCTAssertThrowsError(try VCipherTransfer(valid))
        XCTAssertThrowsError(try StudioCourier.chatContent(identity))
        XCTAssertThrowsError(try StudioCourier.chatContent("ordinary message"))
        XCTAssertFalse(StudioCourier.recognizes(identity))
        XCTAssertFalse(StudioCourier.recognizes("ordinary message"))
        XCTAssertTrue(StudioCourier.recognizes(valid))
        XCTAssertTrue(StudioCourier.recognizes(cipher))
        let data = try StudioCourier.chatContent(valid)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: data) as? [String: String],
                       ["msgtype": "m.text", "body": valid])
        let vault = try VVaultPackage(valid)
        let big = try VVaultPackage(salt: vault.salt, iv: vault.iv, ciphertext: Data(repeating: 1, count: 18_500))
        XCTAssertFalse(big.fitsChat)
        XCTAssertNil(VVaultPackage.chatPackage(big.text))
        XCTAssertThrowsError(try StudioCourier.chatContent(big.text))
        let usable = try VVaultPackage(salt: vault.salt, iv: vault.iv, ciphertext: Data(repeating: 1, count: 10_000))
        XCTAssertTrue(usable.fitsChat)
        XCTAssertGreaterThan(try StudioCourier.chatContent(usable.text).count, 4_096)
        #if canImport(UIKit)
        let output = try StudioOutput(vault: vault)
        XCTAssertTrue(output.isCourier)
        XCTAssertTrue(output.requiresHardened)
        XCTAssertFalse(output.allowsOnce)
        XCTAssertThrowsError(try StudioOutput(vault: big))
        XCTAssertFalse(VGuardMaximum.canDisplay(valid))
        XCTAssertFalse(VGuardMaximum.canDisplay(cipher))
        XCTAssertFalse(VxScheduledText.valid(valid))
        XCTAssertEqual(try VxConversation.text(usable.text, timer: 0).count, try StudioCourier.chatContent(usable.text).count)
        XCTAssertThrowsError(try VxConversation.text(usable.text, timer: 30_000))
        #endif
    }
}

extension VVaultTests {
    func testImportRejectsUnreadableOversizedAndLinkedFiles() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let file = directory.appendingPathComponent("test.json")
        let link = directory.appendingPathComponent("link")
        try Data(valid.utf8).write(to: file)
        XCTAssertEqual(try VVaultPackage.readFile(file).text, valid)
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: file)
        XCTAssertThrowsError(try VVaultPackage.readFile(link))
        XCTAssertThrowsError(try VVaultPackage.readFile(directory))
        for bytes in [Data(), Data([255, 254]), Data("fictional plaintext".utf8),
                      Data(repeating: 32, count: VVaultPackage.inputLimit + 1)] {
            try bytes.write(to: file)
            XCTAssertThrowsError(try VVaultPackage.readFile(file))
        }
    }

    func testRelayNeverAcceptsPassphrasesAndClearsPreviousResultOnEdit() throws {
        var tool = VVaultWorkspace(relay: true)
        let session = UUID()
        tool.start(session, initial: try VVaultPackage(valid), now: 100)
        tool.select(.decrypt)
        tool.setPassphrase(phrase, now: 101)
        XCTAssertEqual(tool.mode, .relay)
        XCTAssertTrue(tool.passphrase.isEmpty)
        let job = try XCTUnwrap(tool.begin(session: session, now: 103))
        tool.finish(job, result: try job.run(), session: session, now: 104)
        XCTAssertEqual(tool.package(session: session, now: 105)?.text, valid)
        tool.setInput("{}", now: 106)
        XCTAssertNil(tool.package(session: session, now: 106))
        let bad = try XCTUnwrap(tool.begin(session: session, now: 107))
        XCTAssertThrowsError(try bad.run())
        tool.finish(bad, result: nil, session: session, now: 108)
        XCTAssertFalse(tool.busy)
        XCTAssertNil(tool.result)
        XCTAssertNotNil(tool.notice)
    }

    func testStaleCompletionsAndWrongAccountCannotRestoreContents() throws {
        var tool = VVaultWorkspace(relay: false)
        let session = UUID()
        let package = try VVaultPackage(valid)
        tool.start(session, initial: package, now: 0)
        tool.setPassphrase(phrase, now: 1)
        let job = try XCTUnwrap(tool.begin(session: session, now: 2))
        XCTAssertTrue(tool.passphrase.isEmpty)
        XCTAssertNil(tool.begin(session: session, now: 2))
        tool.clear()
        tool.finish(job, result: .plaintext("Stale"), session: session, now: 3)
        XCTAssertNil(tool.result)
        let token = try XCTUnwrap(tool.beginFile(now: 4))
        tool.select(.encrypt)
        tool.finishFile(token, package: package, session: session, now: 5)
        XCTAssertTrue(tool.input.isEmpty)
        tool.setInput("Private message", now: 6)
        tool.setPassphrase(phrase, now: 7)
        let stale = try XCTUnwrap(tool.begin(session: session, now: 8))
        tool.finish(stale, result: .encrypted(package), session: UUID(), now: 9)
        XCTAssertNil(tool.result)
        XCTAssertNil(tool.owner)
        XCTAssertTrue(tool.input.isEmpty)
        XCTAssertTrue(tool.passphrase.isEmpty)
    }

    func testTimeoutAndClockReversalInvalidatePendingReadsAndDecryptedOutput() throws {
        let owner = UUID()
        let package = try VVaultPackage(valid)
        for end in [49.0, 170.0] {
            var tool = VVaultWorkspace(relay: false)
            tool.start(owner, initial: package, now: 10)
            tool.setPassphrase(phrase, now: 11)
            let job = try XCTUnwrap(tool.begin(session: owner, now: 12))
            tool.finish(job, result: .plaintext("Only visible in this session"), session: owner, now: 50)
            XCTAssertNotNil(tool.result)
            XCTAssertNil(tool.package(session: owner, now: 51))
            XCTAssertFalse(tool.check(owner, now: end))
            XCTAssertNil(tool.result)
            XCTAssertTrue(tool.input.isEmpty)
            let read = try XCTUnwrap(tool.beginFile(now: 200))
            tool.finishFile(read, package: package, session: owner, now: 320)
            XCTAssertTrue(tool.input.isEmpty)
            XCTAssertFalse(tool.busy)
        }
    }

    func testExporterOnlySuppliesReviewedCiphertextUntilRevokedOrExpired() throws {
        let owner = UUID()
        var tool = VVaultWorkspace(relay: true)
        tool.start(owner, initial: try VVaultPackage(valid), now: 0)
        XCTAssertNil(VVaultExport(workspace: tool, session: owner, now: 1, accessRemaining: 60))
        let job = try XCTUnwrap(tool.begin(session: owner, now: 1))
        tool.finish(job, result: try job.run(), session: owner, now: 2)
        XCTAssertNil(VVaultExport(workspace: tool, session: UUID(), now: 2, accessRemaining: 60))
        XCTAssertNil(VVaultExport(workspace: tool, session: owner, now: 2, accessRemaining: 0))
        let short = try XCTUnwrap(VVaultExport(workspace: tool, session: owner, now: 5, accessRemaining: 5))
        XCTAssertEqual(try short.contents(now: 9), Data(valid.utf8))
        XCTAssertThrowsError(try short.contents(now: 10))
        XCTAssertThrowsError(try short.contents(now: 9))
        let long = try XCTUnwrap(VVaultExport(workspace: tool, session: owner, now: 5, accessRemaining: 600))
        XCTAssertEqual(try long.contents(now: 121), Data(valid.utf8))
        XCTAssertThrowsError(try long.contents(now: 122))
        let cancelled = try XCTUnwrap(VVaultExport(workspace: tool, session: owner, now: 5, accessRemaining: 600))
        cancelled.invalidate()
        XCTAssertThrowsError(try cancelled.contents(now: 6))
    }
}

extension VVaultTests {
    func testAndroidCompatibleJCAEnvelopeAndEscapedSlashes() throws {
        // Synthetic fixture produced separately with the JCA algorithms and
        // parameters from MessengerVVault.kt, then escaped as Android JSON.
        let packet = try VVaultPackage(#"{"format":"VVAULT","version":1,"kdf":"PBKDF2-SHA256","iterations":600000,"cipher":"AES-256-GCM","salt":"stn0NmUGJaf9\/2wX1ylZuQ==","iv":"VfqhzZuTk\/3NSB5x","ciphertext":"cb+z9IYaGcAorQwZrBlSyLcaFSRpTkfD7PtAeICXAgrT7n8IxNVIHK3wDM8="}"#)
        let bytes = try XCTUnwrap(Data(base64Encoded: "ICBzeW50aGV0aWMgcPCfkq3DsSBxdcOpzIEgACA="))
        let expected = try XCTUnwrap(Data(base64Encoded: "77u/IENhZsOpIPCfk6wNCkxpbmUgMiAAIGXMgQ=="))
        let message = try VVaultCrypto.decrypt(packet, passphrase: String(decoding: bytes, as: UTF8.self))
        XCTAssertEqual(Data(message.utf8), expected)
    }
}
