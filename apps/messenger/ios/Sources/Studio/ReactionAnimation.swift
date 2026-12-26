// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import ImageIO
import UniformTypeIdentifiers

/// No autoplay in chat. Decode only the current frame, with the original
/// authenticated deadline on every read, including after a pause.
actor ReactionFrames {
    private let source: CGImageSource
    nonisolated let first: CGImage
    nonisolated let layout: ReactionGIF
    nonisolated let lifetime: StudioAttachmentLifetime

    init(_ data: Data, lifetime: StudioAttachmentLifetime) throws {
        try lifetime.check()
        let options = [kCGImageSourceShouldCache:false] as CFDictionary
        guard !lifetime.viewOnce, let gif = ReactionGIF(data),
              let reader = CGImageSourceCreateWithData(data as CFData,options),
              let type = CGImageSourceGetType(reader), type as String == UTType.gif.identifier,
              CGImageSourceGetCount(reader) == gif.delays.count else { throw StudioError.input }
        let thumbnail: [CFString:Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways:true,
            kCGImageSourceThumbnailMaxPixelSize:1280,
            kCGImageSourceShouldCacheImmediately:true
        ]
        guard let image = CGImageSourceCreateThumbnailAtIndex(reader,0,thumbnail as CFDictionary),
              image.width <= 1280, image.height <= 1280 else { throw StudioError.input }
        try lifetime.check()
        first = image
        source = reader
        layout = gif
        self.lifetime = lifetime
    }

    static func open(_ data: Data, lifetime: StudioAttachmentLifetime) async throws -> ReactionFrames {
        try ReactionFrames(data,lifetime:lifetime)
    }

    func frame(_ i: Int) throws -> CGImage {
        try lifetime.check()
        let options = [kCGImageSourceShouldCacheImmediately:true] as CFDictionary
        guard layout.animates, layout.delays.indices.contains(i),
              let frame = CGImageSourceCreateImageAtIndex(source,i,options),
              frame.width <= layout.width, frame.height <= layout.height else { throw StudioError.input }
        try lifetime.check()
        return frame
    }
}

struct ReactionAnimation: View {
    let frames: ReactionFrames
    @Environment(\.accessibilityReduceMotion) private var reduced
    @Environment(\.scenePhase) private var phase
    @State private var playing = false
    @State private var image: CGImage?
    @State private var failed = false

    var body: some View {
        VStack {
            if frames.lifetime.remaining() > .zero, phase == .active {
                Image(decorative:image ?? frames.first,scale:1).resizable().scaledToFit()
                    .accessibilityLabel("GIF preview")
                if failed || !frames.layout.animates || reduced {
                    Text("Still preview").font(.footnote)
                } else {
                    Button(playing ? "Pause GIF" : "Play GIF") { playing.toggle() }.buttonStyle(.bordered)
                }
            }
        }
        .task(id: playing && !reduced && phase == .active) {
            guard playing, !reduced, phase == .active else { image = nil; return }
            do {
                var index = 0
                let delays = frames.layout.delays
                while !Task.isCancelled {
                    let next = try await frames.frame(index)
                    try frames.lifetime.check()
                    image = next
                    try await Task.sleep(for:min(.milliseconds(delays[index]),frames.lifetime.remaining()))
                    index = (index + 1) % delays.count
                }
            } catch is CancellationError { return }
            catch { failed = true; image = nil }
        }
    }
}
