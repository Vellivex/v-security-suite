// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum StudioError: Error, LocalizedError {
    case large, duration, input, visual, audio, microphone, output, settings, missingAudio

    var errorDescription: String? {
        switch self {
        case .large: return "Choose a photo or clip under 100 MB."
        case .duration: return "Use a recording between half a second and two minutes long."
        case .input: return "Couldn’t read this item. Choose another photo or video."
        case .visual: return "The mask could not be applied. No copy is available."
        case .audio: return "Voice processing failed. Try another take or setting."
        case .microphone: return "Check microphone access in Settings and finish any active call first."
        case .output: return "Couldn’t prepare the protected copy. Try a shorter clip or check free space."
        case .settings: return "Choose a mask or a voice change first."
        case .missingAudio: return "No usable audio track. Choose Mute to make a silent copy."
        }
    }
}

enum StudioKind: Sendable {
    case photo, video, note

    /// The editor and authenticated attachment viewer accept self-contained
    /// ISO media containers only. A playlist must never be opened as a movie.
    static func isMovieContainer(_ header: Data) -> Bool {
        guard header.count >= 12 else { return false }
        let size = header.prefix(4).reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
        return size >= 16 && header.dropFirst(4).prefix(4).elementsEqual("ftyp".utf8)
    }

    var mimeType: String {
        switch self {
        case .photo: return "image/jpeg"
        case .video: return "video/mp4"
        case .note: return "audio/mp4"
        }
    }

    var filename: String {
        switch self {
        case .photo: return "photo.jpg"
        case .video: return "video.mp4"
        case .note: return "voice.m4a"
        }
    }
}

enum StudioVoice: String, CaseIterable, Sendable {
    case lower = "Lower", higher = "Higher", deep = "Deep", bright = "Bright"
    case muted = "Mute", original = "Original"

    var cents: Float? {
        switch self {
        case .lower: return -350
        case .higher: return 400
        case .deep: return -650
        case .bright: return 700
        case .muted, .original: return nil
        }
    }
}

enum StudioMask: String, CaseIterable, Sendable {
    case faces = "Faces", area = "Areas", whole = "All", none = "Off"
}

enum StudioTreatment: String, CaseIterable, Sendable {
    case blur = "Blur", cover = "Solid cover"
}

/// Video time is measured from the first inserted visual sample. A selection
/// cannot be reused for another import, even one of the same duration.
struct StudioVideoFrame: Equatable, Sendable {
    let sourceID: UUID
    let duration: Double
    let seconds: Double

    var valid: Bool {
        duration.isFinite && duration > 0 && seconds.isFinite && seconds >= 0 && seconds < duration
    }

    func precedes(_ other: Self) -> Bool {
        valid && other.valid && sourceID == other.sourceID &&
            duration == other.duration && seconds < other.seconds
    }
}

/// One manually drawn area, in the same upright coordinates as fixed areas.
/// Neither endpoint is optional for export. Keep the endpoint covered before
/// and after the movement instead of briefly revealing it.
struct StudioMovement: Equatable, Sendable {
    struct Keyframe: Equatable, Sendable {
        let time: StudioVideoFrame
        let area: CGRect
    }

    var start: Keyframe?
    var end: Keyframe?

    var ready: Bool {
        guard let start, let end else { return false }
        return start.time.precedes(end.time) &&
            StudioOptions.valid(start.area) && StudioOptions.valid(end.area)
    }

    func canDraw(at time: StudioVideoFrame, editingEnd: Bool) -> Bool {
        guard time.valid else { return false }
        if editingEnd { return start?.time.precedes(time) == true }
        return end.map { time.precedes($0.time) } ?? true
    }

    func area(at time: StudioVideoFrame) throws -> CGRect {
        guard ready, let start, let end, time.valid,
              time.sourceID == start.time.sourceID, time.duration == start.time.duration
        else { throw StudioError.visual }
        if time.seconds <= start.time.seconds { return start.area }
        if time.seconds >= end.time.seconds { return end.area }
        let fraction = CGFloat((time.seconds - start.time.seconds) / (end.time.seconds - start.time.seconds))
        func interpolate(_ a: CGFloat, _ b: CGFloat) -> CGFloat { a + (b - a) * fraction }
        let a = start.area, b = end.area
        let width = interpolate(a.width, b.width)
        let height = interpolate(a.height, b.height)
        // Keep edges touching the unit boundary inside it after rounding.
        let result = CGRect(x: min(1 - width, interpolate(a.minX, b.minX)),
                            y: min(1 - height, interpolate(a.minY, b.minY)),
                            width: width, height: height)
        guard StudioOptions.valid(result) else { throw StudioError.visual }
        return result
    }
}

struct StudioOptions: Equatable, Sendable {
    static let bounds = CGRect(x: 0, y: 0, width: 1, height: 1)
    static let maxRegions = 8
    var mask: StudioMask = .whole
    var treatment: StudioTreatment = .blur
    var voice: StudioVoice = .lower
    /// UIKit-style top-left coordinates, normalized to the upright image.
    var regions: [CGRect] = []
    var movement: StudioMovement?

    func applicable(to kind: StudioKind) -> Bool {
        if let movement {
            return kind == .video && mask == .area && movement.ready &&
                regions.count < Self.maxRegions && regions.allSatisfy(Self.valid)
        }
        if kind == .note { return voice.cents != nil }
        if mask == .none { return kind == .video && voice != .original }
        if mask == .area {
            return (1...Self.maxRegions).contains(regions.count) && regions.allSatisfy(Self.valid)
        }
        return true
    }

    static func valid(_ rect: CGRect) -> Bool {
        rect.origin.x.isFinite && rect.origin.y.isFinite &&
            rect.size.width.isFinite && rect.size.height.isFinite &&
            rect.size.width >= 0.01 && rect.size.height >= 0.01 && bounds.contains(rect)
    }

    /// Convert to the lower-left coordinate system used by Core Image and Vision.
    /// Failed face detection protects the whole frame, even on just one video frame.
    func protectedRects(faces: [CGRect], frame: StudioVideoFrame? = nil) throws -> [CGRect] {
        if movement != nil && mask != .area { throw StudioError.settings }
        switch mask {
        case .none: return []
        case .whole: return [Self.bounds]
        case .area:
            guard applicable(to: movement == nil ? .photo : .video) else { throw StudioError.settings }
            var areas = regions
            if let movement {
                guard let frame else { throw StudioError.visual }
                areas.append(try movement.area(at: frame))
            }
            return areas.map { CGRect(x: $0.minX, y: 1 - $0.maxY, width: $0.width, height: $0.height) }
        case .faces:
            guard (1...32).contains(faces.count), faces.allSatisfy(Self.valid) else { return [Self.bounds] }
            return faces.map { $0.insetBy(dx: -0.36 * $0.width, dy: -0.55 * $0.height).intersection(Self.bounds) }
        }
    }
}
