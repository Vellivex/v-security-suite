// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import AVFoundation
import SwiftUI
import UIKit

/// Only an exported derivative, or the already-validated public courier payload.
/// The receiving composer still needs an explicit destination and send action.
struct StudioOutput: Sendable {
    let data: Data
    let filename: String
    let mimeType: String
    let durationMillis: Int?
    let requiresHardened: Bool
    var allowsOnce: Bool { mimeType == StudioKind.photo.mimeType || mimeType == StudioKind.video.mimeType }

    var isCourier: Bool { requiresHardened && mimeType == "text/plain" }

    @MainActor init(reaction: StudioReaction, animated: Bool) throws {
        requiresHardened = false
        durationMillis = nil
        if let clip = reaction.clip {
            data = try reaction.shippedGIF()
            filename = clip + ".gif"
            mimeType = "image/gif"
        } else {
            data = try reaction.stickerData(animated:animated)
            filename = (reaction.custom ? "Sticker" : reaction.label) + (animated ? ".gif" : ".png")
            mimeType = animated ? "image/gif" : "image/png"
        }
        guard (1...StudioAttachment.maximumBytes).contains(data.count) else { throw StudioError.output }
    }

    init(document: StudioDocument) {
        requiresHardened = false
        data = document.data
        filename = document.type == "application/pdf" ? "document.pdf" : "document.txt"
        mimeType = document.type
        durationMillis = nil
    }

    init(vault: VVaultPackage) throws {
        guard vault.fitsChat else { throw VxFailure.size }
        requiresHardened = true
        data = Data(vault.text.utf8)
        filename = "message.vvault.json"
        mimeType = "text/plain"
        durationMillis = nil
    }

    init(transfer: VCipherTransfer) {
        requiresHardened = true
        data = Data(transfer.text.utf8)
        filename = "v-cipher.txt"
        mimeType = "text/plain"
        durationMillis = nil
    }

    init(render: StudioRender) throws {
        try self.init(copy: render, hardened: true)
    }

    init(standard: StandardMediaRender) throws {
        try self.init(copy: standard.derivative, hardened: false)
    }

    private init(copy render: StudioRender, hardened: Bool) throws {
        requiresHardened = hardened
        let bytes = try Data(contentsOf: render.url)
        guard !bytes.isEmpty, bytes.count <= StudioRender.outputLimit else { throw StudioError.output }
        data = bytes
        filename = render.url.lastPathComponent
        mimeType = render.kind.mimeType
        if render.kind == .note {
            let duration = try AVAudioPlayer(data: bytes).duration
            guard duration.isFinite, duration > 0, duration < 121 else { throw StudioError.output }
            durationMillis = Int((duration * 1_000).rounded())
        } else { durationMillis = nil }
    }
}

struct StudioActivity: UIViewControllerRepresentable, Identifiable {
    let id = UUID()
    private let item: Any
    private let retained: StudioRender?

    init(transfer: VCipherTransfer) {
        item = transfer.text
        retained = nil
    }
    init(render: StudioRender) {
        item = render.url
        retained = render
    }

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: [item], applicationActivities: nil)
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}
