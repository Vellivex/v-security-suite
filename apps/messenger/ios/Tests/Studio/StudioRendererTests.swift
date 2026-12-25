// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import CoreImage
import ImageIO
import UniformTypeIdentifiers
import XCTest
@testable import Vellivex

final class StudioRendererTests: XCTestCase {
    static func photo() throws -> StudioInput {
        let dir = try StudioDirectory()
        let url = dir.file("source-private.png")
        let image = CIImage(color: CIColor.white).cropped(to: CGRect(x: 0, y: 0, width: 192, height: 128))
        let pixels = try XCTUnwrap(CIContext().createCGImage(image, from: image.extent))
        let target = try XCTUnwrap(CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil))
        CGImageDestinationAddImage(target, pixels, nil)
        XCTAssertTrue(CGImageDestinationFinalize(target))
        return StudioInput(directory: dir, url: url, kind: .photo)
    }

    static func tone() throws -> StudioInput {
        let dir = try StudioDirectory()
        let url = dir.file("test.caf")
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 44_100, channels: 1))
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 44_100))
        buffer.frameLength = 44_100
        let samples = try XCTUnwrap(buffer.floatChannelData?[0])
        for index in 0..<44_100 { samples[index] = Float(0.3 * sin(Double(index) * 2 * .pi * 440 / 44_100)) }
        let file = try AVAudioFile(forWriting: url, settings: format.settings)
        try file.write(from: buffer)
        return StudioInput(directory: dir, url: url, kind: .note)
    }

    static func red(_ image: CIImage, x: Int, y: Int) -> UInt8 {
        var rgba = [UInt8](repeating: 0, count: 4)
        rgba.withUnsafeMutableBytes { bytes in
            CIContext().render(image, toBitmap: bytes.baseAddress!, rowBytes: 4,
                               bounds: CGRect(x: x, y: y, width: 1, height: 1),
                               format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB())
        }
        return rgba[0]
    }

    func testProtectedPhotoHasOnlyChosenAreaCoveredAndNoOriginalPath() async throws {
        let input = try Self.photo()
        let topLeft = CGRect(x: 0, y: 0, width: 0.5, height: 0.5)
        let options = StudioOptions(mask: .area, treatment: .cover, regions: [topLeft])
        let result = try await StudioRenderer.render(input, options: options)
        let output = try StudioOutput(render: result)
        XCTAssertEqual(output.filename, "photo.jpg")
        XCTAssertEqual(output.mimeType, "image/jpeg")
        XCTAssertNotEqual(input.url, result.url)
        XCTAssertNotEqual(try Data(contentsOf: input.url), output.data)
        let image = CIImage(cgImage: try StudioRenderer.sourcePhoto(result.url))
        XCTAssertLessThan(Self.red(image, x: 32, y: 100), 10)
        XCTAssertGreaterThan(Self.red(image, x: 32, y: 20), 240)
        let source = try XCTUnwrap(CGImageSourceCreateWithData(output.data as CFData, nil))
        let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]
        XCTAssertNil(info?[kCGImagePropertyGPSDictionary])
        do {
            _ = try await StudioRenderer.render(input, options: StudioOptions(mask: .none))
            XCTFail("Unmasked photo was accepted")
        } catch {}
    }

    func testWholePhotoBlurChangesEdges() throws {
        let white = CIImage(color: CIColor.white).cropped(to: CGRect(x: 0, y: 0, width: 128, height: 128))
        let left = CIImage(color: CIColor.black).cropped(to: CGRect(x: 0, y: 0, width: 64, height: 128))
        let source = left.composited(over: white)
        let blurred = try StudioRenderer.applyMask(source, options: StudioOptions(mask: .whole))
        XCTAssertGreaterThan(Self.red(blurred, x: 60, y: 60), 10)
        XCTAssertLessThan(Self.red(blurred, x: 68, y: 60), 250)
    }

    func testOfflinePitchAltersFrequencyAndCreatesPlayableVoice() async throws {
        let input = try Self.tone()
        for preset in [StudioVoice.lower, .higher, .deep, .bright] {
            let file = input.directory.file(preset.rawValue + ".caf")
            try StudioAudio.shift(source: input.url, to: file, preset: preset)
            let changed = try AVAudioFile(forReading: file)
            let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: changed.processingFormat, frameCapacity: 44_100))
            try changed.read(into: buffer)
            XCTAssertEqual(buffer.frameLength, 44_100)
            let samples = try XCTUnwrap(buffer.floatChannelData?[0])
            let crossings = (11_026..<33_075).filter { samples[$0 - 1] < 0 && samples[$0] >= 0 }.count
            XCTAssertGreaterThan(crossings, 100)
            if (preset.cents ?? 0) < 0 { XCTAssertLessThan(crossings, 208) }
            else { XCTAssertGreaterThan(crossings, 232) }
        }
        XCTAssertThrowsError(try StudioAudio.shift(source: input.url, to: input.directory.file("a.caf"), preset: .original))
        let result = try await StudioRenderer.render(input, options: StudioOptions(voice: .deep))
        let output = try StudioOutput(render: result)
        XCTAssertEqual(output.filename, "voice.m4a")
        XCTAssertEqual(output.mimeType, "audio/mp4")
        XCTAssertGreaterThan(try XCTUnwrap(output.durationMillis), 900)
    }

    private func silentClip() async throws -> StudioInput {
        let dir = try StudioDirectory()
        let url = dir.file("clip.mp4")
        let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
        let track = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 160, AVVideoHeightKey: 96
        ])
        let settings: [String: Any] = [
            kCVPixelBufferPixelFormatTypeKey as String: Int(kCVPixelFormatType_32BGRA),
            kCVPixelBufferWidthKey as String: 160, kCVPixelBufferHeightKey as String: 96
        ]
        let frames = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: track, sourcePixelBufferAttributes: settings)
        guard writer.canAdd(track) else { throw StudioError.input }
        writer.add(track)
        guard writer.startWriting() else { throw StudioError.input }
        writer.startSession(atSourceTime: .zero)
        let pool = try XCTUnwrap(frames.pixelBufferPool)
        for index in 0..<12 {
            var pixelBuffer: CVPixelBuffer?
            XCTAssertEqual(CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pixelBuffer), kCVReturnSuccess)
            let buffer = try XCTUnwrap(pixelBuffer)
            CVPixelBufferLockBaseAddress(buffer, [])
            memset(CVPixelBufferGetBaseAddress(buffer), 255, CVPixelBufferGetBytesPerRow(buffer) * 96)
            CVPixelBufferUnlockBaseAddress(buffer, [])
            for _ in 0..<200 where !track.isReadyForMoreMediaData { try await Task.sleep(for: .milliseconds(10)) }
            guard track.isReadyForMoreMediaData, frames.append(buffer, withPresentationTime: CMTime(value: Int64(index), timescale: 12))
            else { throw StudioError.input }
        }
        track.markAsFinished()
        await writer.finishWriting()
        guard writer.status == .completed else { throw StudioError.input }
        return StudioInput(directory: dir, url: url, kind: .video)
    }

    func testVideoRejectsRemoteInputAndDisguisedPlaylistBeforePlayback() throws {
        let url = try XCTUnwrap(URL(string: "https://fixture.test/clip.mp4"))
        XCTAssertThrowsError(try StudioRenderer.restrictedAsset(url, movie: true))
        let folder = try StudioDirectory()
        let fake = folder.file("clip.mp4")
        try Data("#EXTM3U\ntrack.m4s".utf8).write(to: fake)
        XCTAssertThrowsError(try StudioRenderer.restrictedAsset(fake, movie: true))
    }

    func testVideoMasksEverySampleAndNeverFallsBackToMissingAudio() async throws {
        let input = try await silentClip()
        do {
            _ = try await StudioRenderer.render(input, options: StudioOptions(voice: .lower))
            XCTFail("Silent clip claimed a processed audio track")
        } catch StudioError.missingAudio {}
        let original = try await StudioRenderer.poster(input)
        XCTAssertGreaterThan(Self.red(CIImage(cgImage: original), x: 50, y: 50), 240)
        let result = try await StudioRenderer.render(input, options: StudioOptions(mask: .whole, treatment: .cover, voice: .muted))
        let asset = AVURLAsset(url: result.url)
        let audio = try await asset.loadTracks(withMediaType: .audio)
        XCTAssertTrue(audio.isEmpty)
        let generator = AVAssetImageGenerator(asset: asset)
        for tick in [0, 3, 8] {
            let image = try await generator.image(at: CMTime(value: Int64(tick), timescale: 12)).image
            XCTAssertLessThan(Self.red(CIImage(cgImage: image), x: 50, y: 50), 10)
        }
    }
}
