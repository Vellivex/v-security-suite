// SPDX-License-Identifier: AGPL-3.0-only
import AVKit
import SwiftUI

/// Ordinary authenticated media only. Never substitute a Matrix URL or a thumbnail
/// when the encrypted descriptor, digest or local decoder fails.
@MainActor
struct StudioAttachmentViewer: View {
    let content: Data
    let server: String
    let transport: StudioTransport
    @Environment(\.scenePhase) private var phase
    @State private var image: CGImage?
    @State private var player: AVPlayer?
    @State private var directory: StudioDirectory?
    @State private var job: Task<Void, Never>?
    @State private var failed = false

    init(content: Data, server: String, transport: @escaping StudioTransport) {
        self.content = content
        self.server = server
        self.transport = transport
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                if let info = try? StudioAttachment.descriptor(content, server: server) {
                    Label(label(info.kind), systemImage: symbol(info.kind)).font(.headline)
                    Text(ByteCountFormatter.string(fromByteCount: Int64(info.byteCount), countStyle: .file))
                        .foregroundStyle(.secondary)
                    if let image {
                        Image(decorative: image, scale: 1).resizable().scaledToFit()
                            .accessibilityLabel("Verified photo")
                            .clipShape(RoundedRectangle(cornerRadius: 14))
                        if info.mime == "image/gif" { Text("Still preview of the first frame.").font(.footnote) }
                    } else if let player {
                        StudioPlayer(player: player)
                            .frame(height: info.kind == .video ? 380 : 130)
                            .clipShape(RoundedRectangle(cornerRadius: 14))
                        HStack {
                            Button("Play", systemImage: "play.fill") { player.play() }
                            Button("Pause", systemImage: "pause.fill") { player.pause() }
                        }.buttonStyle(.bordered)
                    } else if job != nil {
                        ProgressView("Downloading and verifying…")
                        Button("Cancel", role: .cancel) { close() }
                    } else {
                        if failed { Text("Couldn’t verify or open this attachment. No preview was loaded.") }
                        Button("Download and open", systemImage: "arrow.down.circle") { open(info) }
                            .buttonStyle(.borderedProminent)
                    }
                    if !info.caption.isEmpty { Text(verbatim: info.caption).font(.callout) }
                    if image != nil || player != nil { Button("Clear preview", role: .destructive) { close() } }
                } else {
                    Label("This protected item can’t be opened here.", systemImage: "lock.fill")
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding()
        }
        .navigationTitle("Attachment")
        .navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .onDisappear { close() }
        .onChange(of: phase) { _, value in if value != .active { close() } }
        .onChange(of: content) { _, _ in close() }
        .onChange(of: server) { _, _ in close() }
    }

    private func label(_ kind: StudioKind) -> String {
        switch kind { case .photo: return "Photo"; case .video: return "Video"; case .note: return "Audio" }
    }

    private func symbol(_ kind: StudioKind) -> String {
        switch kind { case .photo: return "photo"; case .video: return "video"; case .note: return "waveform" }
    }

    private func open(_ info: StudioAttachment.Descriptor) {
        guard job == nil, phase == .active else { return }
        failed = false
        job = Task {
            defer { if !Task.isCancelled { job = nil } }
            do {
                var bytes = try await StudioAttachment.download(content, server: server, transport: transport)
                defer { bytes.resetBytes(in: 0..<bytes.count) }
                try Task.checkCancellation()
                let dir = try StudioDirectory()
                let ext: String
                switch info.mime {
                case "audio/mpeg": ext = "audio.mp3"
                case "audio/aac": ext = "audio.aac"
                case "video/quicktime": ext = "video.mov"
                case "video/3gpp": ext = "video.3gp"
                default: ext = info.kind.filename
                }
                let file = dir.file(ext)
                try bytes.write(to: file, options: .completeFileProtection)
                if info.kind == .photo {
                    image = try StudioRenderer.sourcePhoto(file)
                } else {
                    // Treat authenticated content as untrusted media. Reject playlists,
                    // prohibit external references and never play a URL from the sender.
                    if info.kind == .video || info.mime == "audio/mp4" {
                        guard bytes.count >= 12, bytes[4..<8].elementsEqual("ftyp".utf8) else { throw VxFailure.invalid }
                    } else {
                        guard bytes.starts(with: "ID3".utf8) || bytes.first == 0xff else { throw VxFailure.invalid }
                    }
                    let source = AVURLAsset(url: file, options: [
                        AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
                    ])
                    let playable = try await source.load(.isPlayable)
                    let video = try await source.loadTracks(withMediaType: .video)
                    let audio = try await source.loadTracks(withMediaType: .audio)
                    guard playable, info.kind == .video ? !video.isEmpty : (video.isEmpty && !audio.isEmpty)
                    else { throw VxFailure.unsupported }
                    try Task.checkCancellation()
                    let preview = AVPlayer(playerItem: AVPlayerItem(asset: source))
                    preview.allowsExternalPlayback = false
                    directory = dir
                    player = preview
                }
            } catch { if !Task.isCancelled { failed = true } }
        }
    }

    private func close() {
        job?.cancel()
        job = nil
        image = nil
        player?.pause()
        player = nil
        directory = nil
        failed = false
    }
}

struct StudioPlayer: UIViewControllerRepresentable {
    let player: AVPlayer

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let view = AVPlayerViewController()
        view.allowsPictureInPicturePlayback = false
        view.player = player
        return view
    }

    func updateUIViewController(_ view: AVPlayerViewController, context: Context) {
        if view.player !== player { view.player = player }
    }

    static func dismantleUIViewController(_ view: AVPlayerViewController, coordinator: ()) {
        view.player?.pause()
        view.player = nil
    }
}
