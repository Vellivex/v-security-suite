// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import CoreImage
import ImageIO
import UIKit
import UniformTypeIdentifiers
import Vision

/// A successful exporter status alone does not prove the composition actually
/// asked us to render a mask. Require completed filter callbacks before handoff.
private final class StudioMaskAudit: @unchecked Sendable {
    private let lock = NSLock()
    private var rendered = false
    private var failed = false
    private var earliest = Double.infinity
    private var latest = -Double.infinity

    func record(_ success: Bool, at time: StudioVideoFrame? = nil) {
        lock.lock()
        defer { lock.unlock() }
        if success { rendered = true } else { failed = true }
        if let time {
            earliest = min(earliest, time.seconds)
            latest = max(latest, time.seconds)
        }
    }

    func applied(_ movement: StudioMovement?, frameInterval: Double) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard rendered, !failed else { return false }
        guard let movement else { return true }
        // A single static callback is insufficient for a moving mask. Require
        // both endpoints to be covered to within one composition frame.
        guard let start = movement.start, let end = movement.end, movement.ready,
              frameInterval.isFinite, frameInterval > 0, earliest < latest else { return false }
        return earliest <= start.time.seconds + frameInterval && latest + frameInterval >= end.time.seconds
    }
}

/// The source URL cannot be used as a render result. Only this file can create one.
struct StudioRender: Sendable {
    static let outputLimit = 12 * 1024 * 1024
    let kind: StudioKind
    let url: URL
    private let directory: StudioDirectory

    fileprivate init(kind: StudioKind, directory: StudioDirectory) throws {
        let file = directory.file(kind.filename)
        guard let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              (1...Self.outputLimit).contains(size) else { throw StudioError.output }
        try directory.protect(file)
        self.url = file
        self.kind = kind
        self.directory = directory
    }
}

/// Only the standard composer creates one of these. The Hardened path has no
/// conversion from a failed mask or voice effect to a standard attachment.
struct StandardMediaRender: Sendable {
    let derivative: StudioRender
    let hasAudio: Bool

    fileprivate init(kind: StudioKind, directory: StudioDirectory, hasAudio: Bool) throws {
        derivative = try StudioRender(kind: kind, directory: directory)
        self.hasAudio = hasAudio
    }
}

enum StudioRenderer {
    /// Imported files can be supplied by a third-party picker. Reuse the same
    /// reference policy for their poster, export, and the final playback item.
    static func restrictedAsset(_ url: URL, movie: Bool) throws -> AVURLAsset {
        guard url.isFileURL, url.host == nil || url.host == "" else { throw StudioError.input }
        if movie {
            let file = try FileHandle(forReadingFrom: url)
            defer { try? file.close() }
            guard let bytes = try file.read(upToCount: 12),
                  StudioKind.isMovieContainer(bytes) else { throw StudioError.input }
        }
        return AVURLAsset(url: url, options: [
            AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
        ])
    }

    static func sourcePhoto(_ url: URL) throws -> CGImage {
        guard url.isFileURL else { throw StudioError.input }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 2_048
        ]
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
        else { throw StudioError.input }
        return image
    }

    static func poster(_ input: StudioInput, time: Double = 0) async throws -> CGImage {
        try await reference(input, time: time).image
    }

    /// Decode the same upright, zero-based picture track used for export.
    /// The slider requests a frame. Only the time actually returned by the
    /// decoder can be saved as an endpoint.
    static func reference(_ input: StudioInput, time: Double = 0) async throws
        -> (image: CGImage, frame: StudioVideoFrame?) {
        if input.kind == .photo { return (try sourcePhoto(input.url), nil) }
        guard input.kind == .video, time.isFinite, (0...1).contains(time) else { throw StudioError.input }
        let asset = try restrictedAsset(input.url, movie: true)
        let duration = try await durationOf(asset)
        let composition = AVMutableComposition()
        let range = try await insertPicture(asset, into: composition, duration: duration)
        let length = range.duration.seconds
        let generator = AVAssetImageGenerator(asset: composition)
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: 960, height: 960)
        generator.requestedTimeToleranceBefore = .zero
        generator.requestedTimeToleranceAfter = .zero
        let point = CMTime(seconds: min(time * length, max(0, length - 0.001)), preferredTimescale: 60_000)
        let picture = try await generator.image(at: point)
        try Task.checkCancellation()
        let frame = StudioVideoFrame(sourceID: input.sourceID, duration: length, seconds: picture.actualTime.seconds)
        guard frame.valid else { throw StudioError.input }
        return (picture.image, frame)
    }

    static func applyMask(_ input: CIImage, options: StudioOptions, frame: StudioVideoFrame? = nil) throws -> CIImage {
        if options.mask == .none {
            guard options.movement == nil else { throw StudioError.settings }
            return input
        }
        let extent = input.extent
        guard !extent.isEmpty, !extent.isInfinite else { throw StudioError.visual }
        // An alpha-bearing image must not let any original pixels show through
        // the blur when the masked areas are composited over the picture.
        let source = input.composited(over: CIImage(color: CIColor.black).cropped(to: extent))
        var faces = [CGRect]()
        if options.mask == .faces {
            let request = VNDetectFaceRectanglesRequest()
            do {
                try VNImageRequestHandler(ciImage: source, options: [:]).perform([request])
                faces = request.results?.map(\.boundingBox) ?? []
            } catch {
                faces = [] // The policy applies a whole-frame mask.
            }
        }
        let areas = try options.protectedRects(faces: faces, frame: frame)
        guard !areas.isEmpty else { throw StudioError.visual }
        let protected: CIImage
        switch options.treatment {
        case .blur:
            let radius = max(18, min(extent.width, extent.height) * 0.055)
            protected = source.clampedToExtent().applyingFilter("CIGaussianBlur", parameters: [
                kCIInputRadiusKey: radius
            ]).cropped(to: extent)
        case .cover:
            protected = CIImage(color: CIColor.black).cropped(to: extent)
        }
        var result = source
        for area in areas {
            let rect = CGRect(x: extent.minX + extent.width * area.minX,
                              y: extent.minY + extent.height * area.minY,
                              width: extent.width * area.width,
                              height: extent.height * area.height).integral.intersection(extent)
            guard !rect.isEmpty else { throw StudioError.visual }
            result = protected.cropped(to: rect).composited(over: result)
        }
        return result.cropped(to: extent)
    }

    static func render(_ input: StudioInput, options: StudioOptions) async throws -> StudioRender {
        guard options.applicable(to: input.kind) else { throw StudioError.settings }
        try Task.checkCancellation()
        let directory = try StudioDirectory()
        let output = directory.file(input.kind.filename)
        switch input.kind {
        case .photo:
            let source = CIImage(cgImage: try sourcePhoto(input.url))
            let masked = try applyMask(source, options: options)
            try writePhoto(masked, to: output)
        case .note, .video:
            try await exportMedia(input, options: options, directory: directory, output: output)
        }
        try Task.checkCancellation()
        return try StudioRender(kind: input.kind, directory: directory)
    }

    private static func writePhoto(_ masked: CIImage, to output: URL) throws {
        guard let rendered = CIContext().createCGImage(masked, from: masked.extent),
              let destination = CGImageDestinationCreateWithURL(output as CFURL,
                                UTType.jpeg.identifier as CFString, 1, nil) else { throw StudioError.visual }
        // Fresh pixel encoding without copying the source's EXIF, name or location.
        CGImageDestinationAddImage(destination, rendered,
                                   [kCGImageDestinationLossyCompressionQuality: 0.91] as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { throw StudioError.visual }
    }

    /// A separate, explicit choice in chat. Export only fresh photo pixels or
    /// one video and one audio track, never the source file or metadata tracks.
    static func standardCopy(_ input: StudioInput) async throws -> StandardMediaRender {
        try Task.checkCancellation()
        let dir = try StudioDirectory()
        let output = dir.file(input.kind.filename)
        var hasAudio = false
        if input.kind == .photo {
            let image = CIImage(cgImage: try sourcePhoto(input.url))
            let opaque = image.composited(over: CIImage(color: CIColor.black).cropped(to: image.extent))
            try writePhoto(opaque, to: output)
        } else {
            let movie = input.kind == .video
            let asset = try restrictedAsset(input.url, movie: movie)
            let duration = try await durationOf(asset)
            let composition = AVMutableComposition()
            var start = CMTime.zero
            if movie {
                guard let track = try await asset.loadTracks(withMediaType: .video).first else { throw StudioError.input }
                let size = try await track.load(.naturalSize)
                guard size.width > 0, size.height > 0, max(size.width, size.height) <= 4_096 else { throw StudioError.large }
                start = try await track.load(.timeRange).start
                let copy = try await insert(track, into: composition, type: .video, duration: duration)
                copy.preferredTransform = try await track.load(.preferredTransform)
            }
            if let audio = try await asset.loadTracks(withMediaType: .audio).first {
                let range = try await audio.load(.timeRange)
                let offset = CMTimeMaximum(.zero, CMTimeSubtract(range.start, start))
                try await insert(audio, into: composition, type: .audio, duration: duration, at: offset)
                hasAudio = true
            } else if !movie { throw StudioError.input }
            try await export(composition, to: output, movie: movie)
            let assetCopy = try restrictedAsset(output, movie: movie)
            _ = try await durationOf(assetCopy)
            let sound = try await assetCopy.loadTracks(withMediaType: .audio)
            let pictures = try await assetCopy.loadTracks(withMediaType: .video)
            guard sound.count == (hasAudio ? 1 : 0), pictures.count == (movie ? 1 : 0),
                  try await assetCopy.load(.isPlayable) else { throw StudioError.output }
        }
        try Task.checkCancellation()
        return try StandardMediaRender(kind: input.kind, directory: dir, hasAudio: hasAudio)
    }

    private static func durationOf(_ asset: AVAsset) async throws -> CMTime {
        let duration = try await asset.load(.duration)
        guard duration.seconds.isFinite, duration.seconds >= 0.5,
              duration.seconds <= StudioInput.durationLimit + 0.2 else { throw StudioError.duration }
        return duration
    }

    @discardableResult
    private static func insert(_ source: AVAssetTrack, into composition: AVMutableComposition,
                               type: AVMediaType, duration: CMTime, at start: CMTime = .zero) async throws -> AVMutableCompositionTrack {
        let range = try await source.load(.timeRange)
        guard let track = composition.addMutableTrack(withMediaType: type, preferredTrackID: kCMPersistentTrackID_Invalid),
              range.duration.seconds > 0, duration.seconds > 0 else { throw StudioError.input }
        let available = CMTimeMinimum(range.duration, duration)
        try track.insertTimeRange(CMTimeRange(start: range.start, duration: available), of: source, at: start)
        return track
    }

    private static func insertPicture(_ asset: AVAsset, into composition: AVMutableComposition,
                                      duration: CMTime) async throws -> CMTimeRange {
        guard let source = try await asset.loadTracks(withMediaType: .video).first else { throw StudioError.input }
        let size = try await source.load(.naturalSize)
        guard size.width > 0, size.height > 0, max(size.width, size.height) <= 4_096 else { throw StudioError.large }
        let range = try await source.load(.timeRange)
        let available = CMTimeMinimum(range.duration, duration)
        guard range.start.seconds.isFinite, range.duration.seconds.isFinite, available.seconds > 0
        else { throw StudioError.input }
        let track = try await insert(source, into: composition, type: .video, duration: duration)
        track.preferredTransform = try await source.load(.preferredTransform)
        return CMTimeRange(start: range.start, duration: available)
    }

    private static func exportMedia(_ input: StudioInput, options: StudioOptions,
                                    directory: StudioDirectory, output: URL) async throws {
        let asset = try restrictedAsset(input.url, movie: input.kind == .video)
        let duration = try await durationOf(asset)
        let composition = AVMutableComposition()
        let isMovie = input.kind == .video
        var videoStart = CMTime.zero
        let movementDuration: Double?
        if isMovie {
            let range = try await insertPicture(asset, into: composition, duration: duration)
            videoStart = range.start
            if let movement = options.movement {
                // Reject stale or mismatched selections before processing audio.
                _ = try movement.area(at: StudioVideoFrame(sourceID: input.sourceID,
                                                           duration: range.duration.seconds, seconds: 0))
                movementDuration = range.duration.seconds
            } else { movementDuration = nil }
        } else { movementDuration = nil }
        if options.voice != .muted {
            guard let audio = try await asset.loadTracks(withMediaType: .audio).first else { throw StudioError.missingAudio }
            let range = try await audio.load(.timeRange)
            let offset = CMTimeMaximum(.zero, CMTimeSubtract(range.start, videoStart))
            if options.voice == .original {
                guard isMovie && options.mask != .none else { throw StudioError.settings }
                try await insert(audio, into: composition, type: .audio, duration: duration, at: offset)
            } else {
                var sourceURL = input.url
                if isMovie {
                    let sound = AVMutableComposition()
                    try await insert(audio, into: sound, type: .audio, duration: duration)
                    sourceURL = directory.file("isolated.m4a")
                    try await export(sound, to: sourceURL, movie: false)
                    try directory.protect(sourceURL)
                }
                try Task.checkCancellation()
                let processed = directory.file("effect.caf")
                try StudioAudio.shift(source: sourceURL, to: processed, preset: options.voice)
                try directory.protect(processed)
                let changed = try restrictedAsset(processed, movie: false)
                guard let processedTrack = try await changed.loadTracks(withMediaType: .audio).first else {
                    throw StudioError.audio
                }
                try await insert(processedTrack, into: composition, type: .audio, duration: duration, at: offset)
            }
        }

        let filters: AVVideoComposition?
        let audit = StudioMaskAudit()
        if isMovie, options.mask != .none {
            let context = CIContext(options: [.cacheIntermediates: false])
            filters = AVVideoComposition(asset: composition, applyingCIFiltersWithHandler: { request in
                autoreleasepool {
                    do {
                        // Export may ask for frames out of order. Resolve each
                        // mask independently, with no previous-frame fallback.
                        let time = movementDuration.map {
                            StudioVideoFrame(sourceID: input.sourceID, duration: $0,
                                             seconds: request.compositionTime.seconds)
                        }
                        let frame = try applyMask(request.sourceImage, options: options, frame: time)
                        audit.record(true, at: time)
                        request.finish(with: frame, context: context)
                    } catch {
                        audit.record(false)
                        request.finish(with: StudioError.visual)
                    }
                }
            })
        } else {
            filters = nil
        }
        try await export(composition, to: output, movie: isMovie, filters: filters)
        if let filters, !audit.applied(options.movement, frameInterval: filters.frameDuration.seconds) {
            throw StudioError.visual
        }
        let result = try restrictedAsset(output, movie: isMovie)
        _ = try await durationOf(result)
        let audioCount = try await result.loadTracks(withMediaType: .audio).count
        let videoCount = try await result.loadTracks(withMediaType: .video).count
        guard audioCount == (options.voice == .muted ? 0 : 1), videoCount == (isMovie ? 1 : 0)
        else { throw StudioError.output }
        // Keep only the derivative for review.
        for name in ["isolated.m4a", "effect.caf"] {
            let file = directory.file(name)
            if FileManager.default.fileExists(atPath: file.path) { try FileManager.default.removeItem(at: file) }
        }
    }

    private static func export(_ asset: AVAsset, to output: URL, movie: Bool,
                               filters: AVVideoComposition? = nil) async throws {
        let preset = movie ? AVAssetExportPreset1280x720 : AVAssetExportPresetAppleM4A
        guard let exporter = AVAssetExportSession(asset: asset, presetName: preset) else { throw StudioError.output }
        exporter.outputURL = output
        exporter.outputFileType = movie ? .mp4 : .m4a
        exporter.videoComposition = filters
        exporter.metadata = []
        exporter.fileLengthLimit = Int64(StudioRender.outputLimit)
        try Task.checkCancellation()
        await withTaskCancellationHandler(operation: {
            await withCheckedContinuation { (done: CheckedContinuation<Void, Never>) in
                exporter.exportAsynchronously { done.resume() }
            }
        }, onCancel: { exporter.cancelExport() })
        try Task.checkCancellation()
        guard exporter.status == .completed else { throw StudioError.output }
    }
}

enum StudioAudio {
    /// Offline PCM rendering, no real-time monitor or unprocessed track in the output.
    static func shift(source: URL, to destination: URL, preset: StudioVoice) throws {
        guard let cents = preset.cents, cents != 0, source != destination else { throw StudioError.settings }
        let file = try AVAudioFile(forReading: source)
        let format = file.processingFormat
        let length = file.length
        guard format.sampleRate > 0, format.sampleRate <= 96_000,
              (1...2).contains(format.channelCount), length > 0,
              Double(length) / format.sampleRate <= StudioInput.durationLimit + 0.5 else { throw StudioError.audio }
        let engine = AVAudioEngine()
        let player = AVAudioPlayerNode()
        let effect = AVAudioUnitTimePitch()
        effect.pitch = cents
        effect.rate = 1
        effect.bypass = false
        engine.attach(player)
        engine.attach(effect)
        engine.connect(player, to: effect, format: format)
        engine.connect(effect, to: engine.mainMixerNode, format: format)
        try engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: 4096)
        defer {
            player.stop()
            engine.stop()
            engine.disableManualRenderingMode()
        }
        guard let buffer = AVAudioPCMBuffer(pcmFormat: engine.manualRenderingFormat,
                                            frameCapacity: engine.manualRenderingMaximumFrameCount)
        else { throw StudioError.audio }
        let sink = try AVAudioFile(forWriting: destination, settings: engine.manualRenderingFormat.settings)
        player.scheduleFile(file, at: nil)
        try engine.start()
        player.play()
        var written: AVAudioFramePosition = 0
        var retries = 0
        while written < length {
            try Task.checkCancellation()
            let count = AVAudioFrameCount(min(length - written, AVAudioFramePosition(buffer.frameCapacity)))
            switch try engine.renderOffline(count, to: buffer) {
            case .success:
                guard buffer.frameLength > 0, !effect.bypass, effect.pitch == cents else { throw StudioError.audio }
                try sink.write(from: buffer)
                written += AVAudioFramePosition(buffer.frameLength)
                retries = 0
            case .cannotDoInCurrentContext:
                retries += 1
                if retries > 12 { throw StudioError.audio }
            default: throw StudioError.audio
            }
        }
    }
}
