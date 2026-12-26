// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import Combine
import CoreImage
import SwiftUI
import UIKit

/// Only the authenticated repository can grant an opening. It returns bytes
/// after recording the receipt and obtaining the recipient's one-time claim.
typealias StudioViewOnceConsume = @MainActor () async throws -> (bytes: Data, mime: String)

/// A terminal clock correction and the end notification may arrive in either
/// order. Revoke on the first one. Only a real endpoint can complete a movie.
enum StudioOncePlaybackStop: String {
    enum Event: String { case tick, jump, end, boundary, failure, stall }
    case ended, reachedBoundary, expired, interrupted, playerFailure, stall, jump, reversed
    case invalidTime, noFrames, displayFailure

    var completed: Bool { self == .ended || self == .reachedBoundary }

    static func classify(_ event: Event, position: Double, previous: Double, end: Double,
                         frames: Int, active: Bool, healthy: Bool, expired: Bool) -> Self? {
        guard active else { return .interrupted }
        guard healthy, event != .failure else { return .playerFailure }
        guard event != .stall else { return .stall }
        guard !expired else { return .expired }
        guard end.isFinite, end > 0 else { return .invalidTime }
        if event == .end { return frames > 0 ? .ended : .noFrames }
        if event == .boundary { return frames > 0 ? .reachedBoundary : .noFrames }
        guard position.isFinite, position >= 0 else { return .invalidTime }
        if position < previous { return .reversed }
        if position >= end { return frames > 0 ? .reachedBoundary : .noFrames }
        if event == .jump {
            // Initial synchronization at zero occurs before playback starts.
            return previous == 0 && position == 0 && frames == 0 ? nil : .jump
        }
        return nil
    }
}

@MainActor
final class StudioViewOnceSession: ObservableObject {
    enum State { case ready, opening, showing, closed, unavailable }
    @Published private(set) var state = State.ready
    private(set) var playbackStop: StudioOncePlaybackStop?
    let kind: StudioKind
    let lifetime: StudioAttachmentLifetime
    let display = StudioOnceDisplay(frame: .zero)
    private let active: @MainActor () -> Bool

    init(kind: StudioKind, expires: Int64, active: @escaping @MainActor () -> Bool = {
        UIApplication.shared.applicationState == .active && !UIScreen.main.isCaptured
    }) {
        self.kind = kind
        lifetime = StudioAttachmentLifetime(expires: expires, viewOnce: true)
        self.active = active
    }

    var permitted: Bool {
        state != .closed && state != .unavailable && kind != .note && active() && lifetime.remaining() > .zero
    }

    func open(_ consume: StudioViewOnceConsume) async {
        // Transition before any suspension. A second tap, failed grant or
        // delayed completion cannot issue a second claim or restore a preview.
        guard state == .ready else { return }
        guard permitted, !Task.isCancelled else { close(); return }
        guard display.healthy else { close(failed: true); return }
        state = .opening
        do {
            var result = try await consume()
            defer { result.bytes.resetBytes(in: result.bytes.indices) }
            try check()
            let name = try Self.filename(kind: kind, mime: result.mime, size: result.bytes.count)
            if kind == .photo {
                let image = try await StudioAttachmentViewer.decodePhoto(result.bytes, lifetime: lifetime,
                                                                          expectedMime: result.mime)
                try check()
                try display.photo(image)
            } else {
                guard StudioKind.isMovieContainer(result.bytes) else { throw StudioError.input }
                let resource = try StudioTimedResource(bytes: &result.bytes, filename: name, lifetime: lifetime)
                try await display.prepare(resource, lifetime: lifetime)
            }
            try check()
            state = .showing
            if kind == .video {
                display.play(active: active) { [weak self] reason in
                    guard let self, self.state == .showing else { return }
                    self.playbackStop = reason
                    self.close(failed: !reason.completed && reason != .expired)
                }
            }
        } catch {
            close(failed: !Task.isCancelled && permitted)
        }
    }

    private func check() throws {
        try lifetime.check()
        guard state == .opening, permitted else { throw CancellationError() }
    }

    static func filename(kind: StudioKind, mime: String, size: Int) throws -> String {
        guard (1...StudioAttachment.maximumBytes).contains(size) else { throw StudioError.input }
        switch (kind, mime) {
        case (.photo, "image/jpeg"), (.photo, "image/png"),
             (.photo, "image/webp"), (.photo, "image/heic"), (.photo, "image/heif"),
             (.photo, "image/avif"): return "photo"
        case (.video, "video/mp4"): return "video.mp4"
        case (.video, "video/quicktime"): return "video.mov"
        case (.video, "video/3gpp"): return "video.3gp"
        default: throw StudioError.input
        }
    }

    func close(failed: Bool = false) {
        guard state != .closed && state != .unavailable else { return }
        lifetime.revoke()
        display.clear()
        state = failed ? .unavailable : .closed
    }
}

/// Both stills and movies use the protected layer. No system player controls,
/// image drag target, file URL, external playback or unprotected fallback.
@MainActor
final class StudioOnceDisplay: UIView {
    override class var layerClass: AnyClass { AVSampleBufferDisplayLayer.self }
    private var screen: AVSampleBufferDisplayLayer { layer as! AVSampleBufferDisplayLayer }
    private var resource: StudioTimedResource?
    private var player: AVPlayer?
    private var output: AVPlayerItemVideoOutput?
    private var updates: Any?
    private var boundary: Any?
    private(set) var naturalEnd = CMTime.invalid
    private var observers: [NSObjectProtocol] = []
    private var deadline: StudioAttachmentLifetime?
    private(set) var previous = CMTime.zero
    private(set) var lastEvent: StudioOncePlaybackStop.Event?
    private(set) var lastPosition = CMTime.invalid
    private(set) var submittedFrames = 0

    var residentBytes: Int { resource?.residentBytes ?? 0 }

    var healthy: Bool {
        screen.preventsCapture && screen.sampleBufferRenderer.status != .failed &&
            player?.status != .failed && player?.currentItem?.status != .failed &&
            player?.isExternalPlaybackActive != true
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        screen.preventsCapture = true
        screen.videoGravity = .resizeAspect
        backgroundColor = .black
        isUserInteractionEnabled = false
    }

    required init?(coder: NSCoder) { nil }

    func photo(_ image: CGImage) throws {
        let options = [kCVPixelBufferIOSurfacePropertiesKey as String: [:] as [String: Any]] as CFDictionary
        var pixels: CVPixelBuffer?
        guard CVPixelBufferCreate(nil, image.width, image.height, kCVPixelFormatType_32BGRA,
                                  options, &pixels) == kCVReturnSuccess, let pixels else { throw StudioError.input }
        CIContext(options: [.cacheIntermediates: false]).render(CIImage(cgImage: image), to: pixels)
        try enqueue(pixels)
    }

    func prepare(_ buffer: StudioTimedResource, lifetime: StudioAttachmentLifetime) async throws {
        resource = buffer
        deadline = lifetime
        let asset = buffer.asset
        try lifetime.check()
        let playable = try await asset.load(.isPlayable)
        try lifetime.check()
        let videos = try await asset.loadTracks(withMediaType: .video)
        try lifetime.check()
        let duration = try await asset.load(.duration)
        try lifetime.check()
        guard playable, videos.count == 1, let track = videos.first,
              duration.seconds.isFinite, duration.seconds > 0, duration.seconds <= 86_400
        else { throw StudioError.input }
        naturalEnd = duration
        let transform = try await track.load(.preferredTransform)
        try lifetime.check()
        let item = AVPlayerItem(asset: asset)
        if !transform.isIdentity {
            item.videoComposition = try await AVVideoComposition.videoComposition(withPropertiesOf: asset)
            try lifetime.check()
        }
        let video = AVPlayerItemVideoOutput(pixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: Int(kCVPixelFormatType_32BGRA)
        ])
        video.suppressesPlayerRendering = true
        item.add(video)
        output = video
        let current = AVPlayer(playerItem: item)
        current.allowsExternalPlayback = false
        current.audiovisualBackgroundPlaybackPolicy = .pauses
        current.actionAtItemEnd = .pause
        player = current
    }

    fileprivate func play(active: @escaping @MainActor () -> Bool,
                          finish: @escaping @MainActor (StudioOncePlaybackStop) -> Void) {
        guard let player, let item = player.currentItem, let deadline, let output,
              previous == .zero, updates == nil, boundary == nil, healthy, active()
        else { finish(.playerFailure); return }
        let left = deadline.remaining()
        guard left > .milliseconds(1) else { finish(.expired); return }
        if deadline.timed {
            let time = left.components
            let seconds = Double(time.seconds) + Double(time.attoseconds) / 1e18
            item.forwardPlaybackEndTime = CMTime(seconds: min(seconds, 86_400), preferredTimescale: 1_000)
        }
        let events: [(Notification.Name, StudioOncePlaybackStop.Event)] = [
            (AVPlayerItem.didPlayToEndTimeNotification, .end),
            (AVPlayerItem.failedToPlayToEndTimeNotification, .failure),
            (AVPlayerItem.playbackStalledNotification, .stall),
            (AVPlayerItem.timeJumpedNotification, .jump)
        ]
        for (name, event) in events {
            observers.append(NotificationCenter.default.addObserver(forName: name, object: item, queue: .main) {
                [weak self] _ in
                MainActor.assumeIsolated {
                    guard let self, let current = self.player else { return }
                    if let stop = self.check(event, at: current.currentTime(), active: active()) { finish(stop) }
                }
            })
        }
        // Register an exact boundary. No polling tolerance and no grace period
        // after a jump, expiration or capture event.
        boundary = player.addBoundaryTimeObserver(forTimes: [NSValue(time: naturalEnd)], queue: .main) {
            [weak self] in
            MainActor.assumeIsolated {
                guard let self, self.player != nil else { return }
                if let stop = self.check(.boundary, at: self.naturalEnd, active: active()) { finish(stop) }
            }
        }
        updates = player.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 60), queue: .main) {
            [weak self] time in
            MainActor.assumeIsolated {
                guard let self, self.player != nil else { return }
                if !time.isNumeric, self.player?.currentItem?.status == .unknown, self.submittedFrames == 0,
                   active(), self.healthy, deadline.remaining() > .zero { return }
                if let stop = self.check(.tick, at: time, active: active()) { finish(stop); return }
                self.previous = time
                guard output.hasNewPixelBuffer(forItemTime: time),
                      let frame = output.copyPixelBuffer(forItemTime: time, itemTimeForDisplay: nil) else { return }
                do { try self.enqueue(frame) } catch { finish(.displayFailure) }
            }
        }
        player.play()
    }

    private func check(_ event: StudioOncePlaybackStop.Event, at time: CMTime,
                       active: Bool) -> StudioOncePlaybackStop? {
        lastEvent = event
        lastPosition = time
        guard let deadline else { return .expired }
        guard screen.sampleBufferRenderer.status != .failed else { return .displayFailure }
        return StudioOncePlaybackStop.classify(event, position: time.seconds, previous: previous.seconds,
            end: naturalEnd.seconds, frames: submittedFrames, active: active, healthy: healthy,
            expired: deadline.remaining() == .zero)
    }

    private func enqueue(_ pixels: CVPixelBuffer) throws {
        var format: CMVideoFormatDescription?
        var sample: CMSampleBuffer?
        var timing = CMSampleTimingInfo(duration: .invalid,
                                        presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()),
                                        decodeTimeStamp: .invalid)
        guard healthy, CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: pixels,
                formatDescriptionOut: &format) == noErr, let format,
              CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: pixels,
                formatDescription: format, sampleTiming: &timing, sampleBufferOut: &sample) == noErr,
              let sample, let entries = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true),
              let entry = (entries as NSArray).firstObject as? NSMutableDictionary
        else { throw StudioError.input }
        entry[kCMSampleAttachmentKey_DisplayImmediately as String] = true
        screen.sampleBufferRenderer.enqueue(sample)
        submittedFrames += 1
    }

    func clear() {
        isHidden = true
        for observer in observers { NotificationCenter.default.removeObserver(observer) }
        observers.removeAll()
        if let updates { player?.removeTimeObserver(updates) }
        updates = nil
        if let boundary { player?.removeTimeObserver(boundary) }
        boundary = nil
        player?.pause()
        if let output { player?.currentItem?.remove(output) }
        output = nil
        player?.replaceCurrentItem(with: nil)
        player = nil
        screen.sampleBufferRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
        resource?.revoke()
        resource = nil
        deadline = nil
    }
}

private struct StudioOnceSurface: UIViewRepresentable {
    let display: StudioOnceDisplay
    func makeUIView(context: Context) -> StudioOnceDisplay { display }
    func updateUIView(_ view: StudioOnceDisplay, context: Context) {}
    static func dismantleUIView(_ view: StudioOnceDisplay, coordinator: ()) { view.clear() }
}

@MainActor
struct StudioViewOnceViewer: View {
    let kind: StudioKind
    let expires: Int64
    let consume: StudioViewOnceConsume
    @StateObject private var session: StudioViewOnceSession
    @State private var opening: Task<Void, Never>?
    @Environment(\.scenePhase) private var phase

    init(kind: StudioKind, expires: Int64, consume: @escaping StudioViewOnceConsume) {
        self.kind = kind
        self.expires = expires
        self.consume = consume
        _session = StateObject(wrappedValue: StudioViewOnceSession(kind: kind, expires: expires))
    }

    private var allowed: Bool {
        phase == .active && kind == session.kind && expires == session.lifetime.expires && session.permitted
    }

    private var prompt: some View {
        VStack(spacing: 16) {
            Image(systemName: kind == .photo ? "photo" : "video").font(.largeTitle)
            Text(kind == .photo ? "View-once photo" : "View-once video").font(.title2.bold())
            Text(kind == .photo ? "Leaving this screen closes the photo." :
                "The video plays once, starting immediately. You can’t pause or replay it.")
            Text("Opening needs a connection. If interrupted, you may lose your only view.")
                .font(.footnote).foregroundStyle(.secondary)
            Button("Open once", systemImage: "1.circle") {
                guard opening == nil, allowed else { return }
                opening = Task { await session.open(consume) }
            }.buttonStyle(.borderedProminent)
        }
    }

    var body: some View {
        VStack(spacing: 16) {
            if session.state == .unavailable {
                Label("This item couldn’t be opened.", systemImage: "lock.fill")
                Text("It may already have been opened, or your connection may have changed.")
            } else if !allowed {
                Label("This view has closed.", systemImage: "lock.fill")
            } else {
                switch session.state {
                case .ready:
                    ViewThatFits(in: .vertical) {
                        prompt
                        ScrollView { prompt }
                    }
                case .opening:
                    ProgressView("Opening securely…")
                case .showing:
                    StudioOnceSurface(display: session.display)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .accessibilityLabel(kind == .photo ? "View-once photo" : "View-once video")
                case .unavailable, .closed: EmptyView()
                }
            }
        }
        .multilineTextAlignment(.center)
        .padding()
        .navigationTitle("View once")
        .navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .task {
            while !Task.isCancelled {
                guard allowed else { close(); return }
                guard session.display.healthy else { close(failed: true); return }
                do { try await Task.sleep(for: min(.milliseconds(150), session.lifetime.remaining())) }
                catch { return }
            }
        }
        .onChange(of: phase) { _, value in if value != .active { close() } }
        .onChange(of: kind) { _, _ in close() }
        .onChange(of: expires) { _, _ in close() }
        .onDisappear { close() }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willResignActiveNotification)) { _ in close() }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)
            .receive(on: DispatchQueue.main)) { _ in
            if kind == .video && session.state == .showing { close() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.userDidTakeScreenshotNotification)) { _ in close() }
        .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in close() }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in
            if session.lifetime.remaining() == .zero { close() }
        }
    }

    private func close(failed: Bool = false) {
        opening?.cancel()
        opening = nil
        session.close(failed: failed)
    }
}
