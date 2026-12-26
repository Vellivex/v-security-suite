// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import AVKit
import ImageIO
import SwiftUI
import UniformTypeIdentifiers

/// A trusted absolute deadline can shorten the remaining time. The continuous
/// clock includes sleep, so a backward wall-clock adjustment cannot add time.
/// Keep the same instance when pausing, cancelling or re-opening this preview.
final class StudioAttachmentLifetime: @unchecked Sendable {
    let expires: Int64
    var timed: Bool { expires != .max }
    let viewOnce: Bool
    private var revoked = false
    private let lock = NSLock()
    private var last: ContinuousClock.Instant
    private var budget: Duration

    init(expires: Int64, wall: Int64 = vxNow(), instant: ContinuousClock.Instant = .now,
         viewOnce: Bool = false) {
        self.viewOnce = viewOnce
        self.expires = expires
        last = instant
        budget = wall >= 0 && expires > wall ? .milliseconds(expires - wall) : .zero
    }

    /// Revocation is terminal even for a single opening without a wall deadline.
    func revoke() {
        lock.lock()
        revoked = true
        lock.unlock()
    }

    func remaining(wall: Int64? = nil, instant: ContinuousClock.Instant? = nil) -> Duration {
        lock.lock()
        defer { lock.unlock() }
        guard !revoked else { return .zero }
        guard timed else { return .milliseconds(Int64.max) }
        let now = wall ?? vxNow(), tick = instant ?? .now
        guard budget > .zero, now >= 0, expires > now, tick >= last else {
            budget = .zero
            return .zero
        }
        budget = max(.zero, min(budget - last.duration(to: tick), .milliseconds(expires - now)))
        last = tick
        return budget
    }

    func check() throws {
        try Task.checkCancellation()
        guard remaining() > .zero else { throw CancellationError() }
    }

    /// A network request can finish even after the caller asked it to stop.
    /// The authenticated download must recheck time before decryption.
    func fetch(_ request: () async throws -> Data) async throws -> Data {
        try check()
        let result = try await request()
        try check()
        return result
    }

    /// AVFoundation may ask for the remainder of a resource or resume partway
    /// through an earlier request. Validate offsets before integer arithmetic.
    static func byteRange(total: Int, offset: Int64, current: Int64, length: Int, toEnd: Bool) -> Range<Int>? {
        guard total > 0, offset >= 0, current >= offset, current <= Int64(total), toEnd || length >= 0 else { return nil }
        let start = Int(offset), next = Int(current)
        let limit = toEnd ? total : start + min(length, total - start)
        return next <= limit ? next..<limit : nil
    }
}

/// Timed playback and single-use video stay in memory. Only the exact private asset URL can
/// read the buffer. There is no web request, plaintext file or export fallback.
final class StudioTimedResource: NSObject, AVAssetResourceLoaderDelegate {
    let asset: AVURLAsset
    private let type: String
    private let lifetime: StudioAttachmentLifetime
    private var data: Data
    var residentBytes: Int { data.count }

    init(bytes: inout Data, filename: String, lifetime: StudioAttachmentLifetime) throws {
        try lifetime.check()
        let movie = ["video.mov", "video.3gp", "video.mp4"].contains(filename)
        let audio = !lifetime.viewOnce && ["audio.mp3", "audio.aac", "voice.m4a"].contains(filename)
        guard lifetime.timed || lifetime.viewOnce, movie || audio,
              (1...StudioAttachment.maximumBytes).contains(bytes.count),
              let url = URL(string: "vx-private-media://local/" + UUID().uuidString + "/" + filename),
              let uti = UTType(filenameExtension: url.pathExtension)
        else { throw StudioError.input }
        self.lifetime = lifetime
        type = uti.identifier
        data = bytes.startIndex == 0 ? bytes : Data(bytes)
        bytes = Data()
        asset = AVURLAsset(url: url, options: [
            AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
        ])
        super.init()
        // The viewer and every loader callback run on the main queue.
        asset.resourceLoader.setDelegate(self, queue: .main)
    }

    func revoke() {
        if lifetime.viewOnce { lifetime.revoke() }
        data.resetBytes(in: 0..<data.count)
        data = Data()
        asset.resourceLoader.setDelegate(nil, queue: nil)
        asset.cancelLoading()
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader,
                        shouldWaitForLoadingOfRequestedResource request: AVAssetResourceLoadingRequest) -> Bool {
        guard !data.isEmpty, lifetime.remaining() > .zero, request.request.url == asset.url,
              !request.isCancelled else { return false }
        if let info = request.contentInformationRequest {
            info.contentType = type
            info.contentLength = Int64(data.count)
            info.isByteRangeAccessSupported = true
        }
        if let read = request.dataRequest {
            guard let range = StudioAttachmentLifetime.byteRange(total: data.count,
                offset: read.requestedOffset, current: read.currentOffset, length: read.requestedLength,
                toEnd: read.requestsAllDataToEndOfResource) else { return false }
            for start in stride(from: range.lowerBound, to: range.upperBound, by: 65_536) {
                guard !request.isCancelled, lifetime.remaining() > .zero, range.upperBound <= data.count else {
                    request.finishLoading(with: CancellationError())
                    return true
                }
                read.respond(with: data.subdata(in: start..<min(start + 65_536, range.upperBound)))
            }
        }
        request.finishLoading()
        return true
    }
}

/// Inline video layer without system sharing, picture-in-picture, full-screen
/// controls or independently resumable playback.
private struct StudioTimedPicture: UIViewRepresentable {
    let player: AVPlayer
    final class Surface: UIView {
        override class var layerClass: AnyClass { AVPlayerLayer.self }
        var video: AVPlayerLayer { layer as! AVPlayerLayer }
    }
    func makeUIView(context: Context) -> Surface {
        let surface = Surface()
        surface.video.player = player
        surface.video.videoGravity = .resizeAspect
        return surface
    }
    func updateUIView(_ view: Surface, context: Context) { view.video.player = player }
    static func dismantleUIView(_ view: Surface, coordinator: ()) { view.video.player = nil }
}

/// Takes the authenticated, already unwrapped ordinary descriptor. The caller
/// must supply the authenticated row deadline, including .max for ordinary media.
@MainActor
struct StudioAttachmentViewer: View {
    let content: Data
    let server: String
    let expires: Int64
    let transport: StudioTransport
    @State private var lifetime: StudioAttachmentLifetime
    @State private var expired = false
    @State private var resource: StudioTimedResource?
    @Environment(\.scenePhase) private var phase
    @State private var image: CGImage?
    @State private var gif: ReactionFrames?
    @State private var player: AVPlayer?
    @State private var directory: StudioDirectory?
    @State private var job: Task<Void, Never>?
    @State private var failed = false
    @State private var document: StudioDocument?

    init(content: Data, server: String, expires: Int64, transport: @escaping StudioTransport) {
        _lifetime = State(initialValue: StudioAttachmentLifetime(expires: expires))
        self.expires = expires
        self.content = content
        self.server = server
        self.transport = transport
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                if expired || expires != lifetime.expires || lifetime.remaining() == .zero {
                    Label("Attachment expired", systemImage: "timer")
                } else if phase != .active {
                    Label("Preview paused", systemImage: "lock.fill")
                } else if let info = try? StudioAttachment.descriptor(content, server: server) {
                    Label(label(info.kind), systemImage: symbol(info.kind)).font(.headline)
                    Text(ByteCountFormatter.string(fromByteCount: Int64(info.byteCount), countStyle: .file))
                        .foregroundStyle(.secondary)
                    if let document {
                        StudioDocumentPages(file:document)
                    } else if let gif {
                        ReactionAnimation(frames:gif)
                    } else if let image {
                        Image(decorative: image, scale: 1).resizable().scaledToFit()
                            .accessibilityLabel("Verified photo")
                            .clipShape(RoundedRectangle(cornerRadius: 14))
                    } else if let player {
                        if lifetime.timed {
                            if info.kind == .video {
                                StudioTimedPicture(player: player)
                                    .frame(height: 380)
                                    .clipShape(RoundedRectangle(cornerRadius: 14))
                            }
                            Text("Playback stops when this message expires.").font(.footnote)
                        } else {
                            StudioPlayer(player: player)
                                .frame(height: info.kind == .video ? 380 : 130)
                                .clipShape(RoundedRectangle(cornerRadius: 14))
                        }
                        HStack {
                            Button("Play", systemImage: "play.fill") { play(player) }
                            Button("Pause", systemImage: "pause.fill") { player.pause() }
                            if lifetime.timed {
                                Button("Restart", systemImage: "backward.end.fill") { play(player, restart: true) }
                            }
                        }.buttonStyle(.bordered)
                    } else if job != nil {
                        ProgressView("Downloading and verifying…")
                        Button("Cancel", role: .cancel) { close() }
                    } else {
                        if failed { Text("Couldn’t verify or open this attachment. No preview was loaded.") }
                        Button("Download and open", systemImage: "arrow.down.circle") { open(info) }
                            .buttonStyle(.borderedProminent)
                    }
                    if !info.caption.isEmpty { ProtectedMessageText(text:info.caption).font(.callout).textSelection(.disabled) }
                    if document != nil || image != nil || gif != nil || player != nil { Button("Clear preview", role: .destructive) { close() } }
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
        .task(id: expires) {
            guard expires == lifetime.expires else { expire(); return }
            guard lifetime.timed else { return }
            while !Task.isCancelled {
                let left = lifetime.remaining()
                guard left > .zero else { expire(); return }
                do { try await Task.sleep(for: min(left, .milliseconds(250))) }
                catch { return }
            }
        }
        .onDisappear { close() }
        .onChange(of: phase) { _, value in
            if lifetime.remaining() == .zero { expire() }
            else if value != .active { close() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in
            if lifetime.remaining() == .zero { expire() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willResignActiveNotification)) { _ in close() }
        .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in
            if UIScreen.main.isCaptured { close() }
        }
        .onChange(of: content) { _, _ in close() }
        .onChange(of: server) { _, _ in close() }
    }

    private func label(_ kind: StudioAttachment.Kind) -> String {
        switch kind { case .photo: return "Photo"; case .video: return "Video"; case .note: return "Audio"; case .document: return "Document" }
    }

    private func symbol(_ kind: StudioAttachment.Kind) -> String {
        switch kind { case .photo: return "photo"; case .video: return "video"; case .note: return "waveform"; case .document: return "doc.text" }
    }

    private var active: Bool {
        !expired && expires == lifetime.expires && phase == .active &&
            UIApplication.shared.applicationState == .active && !UIScreen.main.isCaptured
    }

    private func check() throws {
        try lifetime.check()
        guard active else { throw CancellationError() }
    }

    private func play(_ current: AVPlayer, restart: Bool = false) {
        guard current === player, active else { return }
        let remaining = lifetime.remaining()
        guard remaining > .milliseconds(1) else { expire(); return }
        if lifetime.timed {
            guard let item = current.currentItem else { return }
            let parts = remaining.components
            let seconds = Double(parts.seconds) + Double(parts.attoseconds) / 1e18
            let position = restart ? 0 : max(0, current.currentTime().seconds)
            guard position.isFinite else { close(); return }
            // The native player also has a hard playback boundary in case the
            // UI queue is busy at the deadline. Pause never extends the budget.
            item.forwardPlaybackEndTime = CMTime(seconds: position + min(seconds, 86_400),
                                                 preferredTimescale: 1_000)
            if restart { current.seek(to: .zero) }
        }
        current.play()
    }

    nonisolated static func decodePhoto(_ bytes: Data, lifetime: StudioAttachmentLifetime,
                                        expectedMime: String? = nil) async throws -> CGImage {
        try lifetime.check()
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: 2_048
        ]
        guard let source = CGImageSourceCreateWithData(bytes as CFData, nil) else { throw StudioError.input }
        if let expectedMime {
            guard let identifier = CGImageSourceGetType(source), let type = UTType(identifier as String),
                  type.conforms(to: .image), let actual = type.preferredMIMEType else { throw StudioError.input }
            let heif = ["image/heif", "image/heic"]
            guard actual == expectedMime || heif.contains(actual) && heif.contains(expectedMime)
            else { throw StudioError.input }
        }
        guard let decoded = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
        else { throw StudioError.input }
        try lifetime.check()
        return decoded
    }

    private func open(_ info: StudioAttachment.Descriptor) {
        guard job == nil, active else { return }
        let deadline = lifetime, fetch = transport
        guard deadline.remaining() > .zero else { expire(); return }
        failed = false
        job = Task {
            defer { if !Task.isCancelled { job = nil } }
            do {
                try check()
                var bytes = try await StudioAttachment.download(content, server: server) { method, path, body, type in
                    try await deadline.fetch { try await fetch(method, path, body, type) }
                }
                defer { bytes.resetBytes(in: 0..<bytes.count) }
                try check()
                if info.kind == .document {
                    let payload = bytes
                    let decoded = try await Task.detached(priority:.userInitiated) {
                        try StudioDocument(payload,type:info.mime)
                    }.value
                    try check()
                    document = decoded
                    return
                }
                if info.kind == .photo {
                    if info.mime == "image/gif" {
                        let frames = try await ReactionFrames.open(bytes,lifetime:deadline)
                        try check()
                        gif = frames
                        return
                    }
                    let decoded = try await Self.decodePhoto(bytes,lifetime:deadline,expectedMime:info.mime)
                    try check()
                    image = decoded
                    return
                }
                let filename: String
                switch info.mime {
                case "audio/mpeg": filename = "audio.mp3"
                case "audio/aac": filename = "audio.aac"
                case "video/quicktime": filename = "video.mov"
                case "video/3gpp": filename = "video.3gp"
                default: filename = info.kind.filename
                }
                let container = info.kind == .video || info.mime == "audio/mp4"
                if container {
                    guard StudioKind.isMovieContainer(bytes) else { throw VxFailure.invalid }
                } else {
                    guard bytes.starts(with: "ID3".utf8) || bytes.first == 0xff else { throw VxFailure.invalid }
                }
                let source: AVURLAsset
                if deadline.timed {
                    let buffer = try StudioTimedResource(bytes: &bytes, filename: filename, lifetime: deadline)
                    resource = buffer
                    source = buffer.asset
                } else {
                    let dir = try StudioDirectory()
                    directory = dir
                    let file = dir.file(filename)
                    try bytes.write(to: file, options: .completeFileProtection)
                    source = try StudioRenderer.restrictedAsset(file, movie: container)
                }
                try check()
                let playable = try await source.load(.isPlayable)
                try check()
                let video = try await source.loadTracks(withMediaType: .video)
                try check()
                let audio = try await source.loadTracks(withMediaType: .audio)
                try check()
                guard playable, info.kind == .video ? !video.isEmpty : (video.isEmpty && !audio.isEmpty)
                else { throw VxFailure.unsupported }
                let preview = AVPlayer(playerItem: AVPlayerItem(asset: source))
                preview.allowsExternalPlayback = false
                preview.audiovisualBackgroundPlaybackPolicy = .pauses
                try check()
                player = preview
            } catch {
                guard !Task.isCancelled else { return }
                if deadline.remaining() == .zero { expire() }
                else { close(); failed = active }
            }
        }
    }

    private func expire() {
        expired = true
        close()
    }

    private func close() {
        job?.cancel()
        job = nil
        image = nil
        gif = nil
        document = nil
        player?.pause()
        player?.replaceCurrentItem(with: nil)
        player = nil
        resource?.revoke()
        resource = nil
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
