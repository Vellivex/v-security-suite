// SPDX-License-Identifier: AGPL-3.0-only
import CoreGraphics
import CoreImage
import Foundation
import Vision
import XCTest
@testable import Vellivex

final class OfflineVaultTests: XCTestCase {
    func testBundledResourcesAndNativeQRPixels() throws {
        let program = try OfflineVaultScript.source()
        XCTAssertFalse(program.contains("import {encryptMessage"))
        XCTAssertThrowsError(try OfflineVaultScript.assemble(vault: "", cipher: ""))
        let envelope = try VCipherTransfer(VCipherTransferTests.envelope())
        // Render the actual production bitmap with the same nearest-neighbour
        // sampling as the UI. Interpolated single-pixel QR modules blur together.
        XCTAssertFalse(envelope.frames.isEmpty)
        var collection = VCipherTransfer.Collector()
        var recovered: VCipherTransfer?
        for (index, qr) in envelope.frames.enumerated() {
            let image = try XCTUnwrap(VCipherQR.image(qr))
            let size = image.width * 8
            let edge = size + 128
            let context = try XCTUnwrap(CGContext(data: nil, width: edge, height: edge,
                bitsPerComponent: 8, bytesPerRow: 4 * edge, space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue))
            context.setFillColor(gray: 1, alpha: 1)
            context.fill(CGRect(x: 0, y: 0, width: edge, height: edge))
            context.interpolationQuality = .none
            context.setShouldAntialias(false)
            context.draw(image, in: CGRect(x: 64, y: 64, width: size, height: size))
            let pixels = try XCTUnwrap(context.makeImage())
            let request = VNDetectBarcodesRequest()
            #if targetEnvironment(simulator)
            // The hosted iOS simulator has no neural accelerator.
            request.revision = VNDetectBarcodesRequestRevision1
            request.usesCPUOnly = true
            #endif
            request.symbologies = [.qr]
            try VNImageRequestHandler(cgImage: pixels, options: [:]).perform([request])
            let decoded = try XCTUnwrap(request.results?.first?.payloadStringValue,
                                        "No native QR payload for frame \(index)")
            XCTAssertEqual(decoded, qr)
            recovered = try collection.add(decoded)
        }
        XCTAssertEqual(recovered?.text, envelope.text)
        XCTAssertNil(VCipherQR.image(String(repeating: "X", count: 471)))
        XCTAssertEqual(StudioOutput(transfer: envelope).data, Data(envelope.text.utf8))
    }

    @MainActor
    func testOriginalOfflineEngineTwoIdentitiesRestoreMessageAndReplay() async throws {
        let root = try StudioDirectory()
        let store = OfflineVaultStore(root: root.url)
        let a = OfflineVaultRuntime(), b = OfflineVaultRuntime(), restored = OfflineVaultRuntime()
        defer { a.close(); b.close(); restored.close() }
        try await a.start()
        try await b.start()
        let first = try await a.identity(password: "Synthetic local identity one", encrypted: nil)
        let second = try await b.identity(password: "Synthetic local identity two", encrypted: nil)
        XCTAssertNotEqual(first.fingerprint, second.fingerprint)
        let checked = try await a.fingerprint(second.card)
        XCTAssertEqual(checked, second.fingerprint)
        let sealed = try await a.seal(card: second.card, message: "A local message 🎈", secret: "Independent test conversation")
        XCTAssertFalse(sealed.text.contains("A local message"))
        let backup = try XCTUnwrap(second.backup)
        XCTAssertThrowsError(try VCipherTransfer(backup))
        XCTAssertThrowsError(try store.saveNew(second.card.text))
        try store.saveNew(backup)
        XCTAssertThrowsError(try store.saveNew(backup))
        b.close()
        try await restored.start()
        let again = try await restored.identity(password: "Synthetic local identity two", encrypted: store.load())
        XCTAssertNil(again.backup)
        XCTAssertEqual(again.fingerprint, second.fingerprint)
        do {
            _ = try await restored.open(card: first.card, transfer: sealed, secret: "Incorrect fixture secret")
            XCTFail("Opened with the wrong conversation secret")
        } catch {}
        let clear = try await restored.open(card: first.card, transfer: sealed, secret: "Independent test conversation")
        XCTAssertEqual(clear, "A local message 🎈")
        do {
            _ = try await restored.open(card: first.card, transfer: sealed, secret: "Independent test conversation")
            XCTFail("Opened a replay in one unlocked session")
        } catch {}
        try store.erase()
        XCTAssertFalse(store.exists)
        restored.close()
        do {
            _ = try await restored.fingerprint(first.card)
            XCTFail("Closed Vault context still accepted work")
        } catch {}
    }
}
