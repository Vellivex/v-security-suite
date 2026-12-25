// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
#if canImport(AVFoundation)
import AVFoundation
#endif
@testable import Vellivex

final class StudioViewOnceViewerTests: XCTestCase {
    @MainActor func testExpiredInactiveAndAudioNeverAskForAnOpening() async {
        for session in [
            StudioViewOnceSession(kind: .photo, expires: vxNow() - 1, active: { true }),
            StudioViewOnceSession(kind: .video, expires: .max, active: { false }),
            StudioViewOnceSession(kind: .note, expires: .max, active: { true })
        ] {
            await session.open { XCTFail("Unexpected claim"); throw StudioError.input }
            XCTAssertEqual(session.state, .closed)
            XCTAssertFalse(session.permitted)
            XCTAssertThrowsError(try session.lifetime.check())
        }
    }

    @MainActor func testCancellationBeforeAndDuringClaimIsTerminal() async {
        let unopened = StudioViewOnceSession(kind: .photo, expires: .max, active: { true })
        let first = Task { @MainActor in
            withUnsafeCurrentTask { $0?.cancel() }
            await unopened.open { XCTFail("Claimed after cancellation"); throw StudioError.input }
        }
        await first.value
        XCTAssertEqual(unopened.state, .closed)
        let interrupted = StudioViewOnceSession(kind: .video, expires: .max, active: { true })
        let second = Task { @MainActor in
            await interrupted.open {
                withUnsafeCurrentTask { $0?.cancel() }
                return (Data([1, 2, 3]), "video/mp4")
            }
        }
        await second.value
        XCTAssertEqual(interrupted.state, .closed)
        XCTAssertEqual(interrupted.display.submittedFrames, 0)
        XCTAssertEqual(interrupted.lifetime.remaining(), .zero)
        await interrupted.open { XCTFail("Retried cancelled claim"); throw StudioError.input }
    }

    @MainActor func testReentrantOpeningAndLateReplyCannotRestoreDismissedMedia() async {
        let session = StudioViewOnceSession(kind: .photo, expires: .max, active: { true })
        var calls = 0
        await session.open {
            calls += 1
            XCTAssertEqual(session.state, .opening)
            await session.open { calls += 1; throw StudioError.input }
            session.close()
            await Task.yield()
            return (Data([1, 2, 3]), "image/jpeg")
        }
        await session.open { calls += 1; throw StudioError.input }
        XCTAssertEqual(calls, 1)
        XCTAssertEqual(session.state, .closed)
        XCTAssertEqual(session.display.submittedFrames, 0)
        XCTAssertThrowsError(try session.lifetime.check())
    }

    @MainActor func testCaptureAndDeadlineDuringClaimStopBeforeDisplay() async {
        for expire in [true, false] {
            var active = true
            let session = StudioViewOnceSession(kind: .video, expires: vxNow() + 60_000, active: { active })
            await session.open {
                if expire { _ = session.lifetime.remaining(wall: session.lifetime.expires) }
                else { active = false }
                return (Data([1, 2, 3]), "video/mp4")
            }
            XCTAssertEqual(session.state, .closed)
            XCTAssertEqual(session.display.residentBytes, 0)
            XCTAssertEqual(session.display.submittedFrames, 0)
            XCTAssertFalse(session.permitted)
        }
    }

    @MainActor func testRejectedClaimInvalidBytesAndMismatchedTypesAreTerminal() async {
        for index in 0...3 {
            let session = StudioViewOnceSession(kind: .video, expires: .max, active: { true })
            await session.open {
                switch index {
                case 0: throw StudioError.input
                case 1: return (Data("#EXTM3U".utf8), "video/mp4")
                case 2: return (Data([1, 2]), "image/jpeg")
                default: return (Data(), "video/mp4")
                }
            }
            XCTAssertEqual(session.state, .unavailable)
            XCTAssertFalse(session.permitted)
            XCTAssertEqual(session.display.residentBytes, 0)
            await session.open { XCTFail("Retried a failed opening"); throw StudioError.input }
        }
        XCTAssertThrowsError(try StudioViewOnceSession.filename(kind: .photo, mime: "image/png",
                                                               size: StudioAttachment.maximumBytes + 1))
        XCTAssertThrowsError(try StudioViewOnceSession.filename(kind: .video, mime: "audio/mp4", size: 8))
        XCTAssertThrowsError(try StudioViewOnceSession.filename(kind: .photo, mime: "image/svg+xml", size: 8))
        XCTAssertThrowsError(try StudioViewOnceSession.filename(kind: .photo, mime: "image/gif", size: 8))
    }

    @MainActor func testFinalClockCorrectionAndEndNotificationBothCompleteOnlyPlayedVideo() async {
        typealias Stop = StudioOncePlaybackStop
        for event in [Stop.Event.tick, .jump, .boundary, .end] {
            let result = Stop.classify(event, position: 1, previous: 0.98, end: 1, frames: 12,
                                       active: true, healthy: true, expired: false)
            XCTAssertEqual(result, event == .end ? .ended : .reachedBoundary)
            XCTAssertTrue(result?.completed == true)
            XCTAssertEqual(Stop.classify(event, position: 1, previous: 0, end: 1, frames: 0,
                                         active: true, healthy: true, expired: false), .noFrames)
            XCTAssertEqual(Stop.classify(event, position: 1, previous: 0.98, end: 1, frames: 12,
                                         active: false, healthy: true, expired: false), .interrupted)
            XCTAssertEqual(Stop.classify(event, position: 1, previous: 0.98, end: 1, frames: 12,
                                         active: true, healthy: false, expired: false), .playerFailure)
            XCTAssertEqual(Stop.classify(event, position: 1, previous: 0.98, end: 1, frames: 12,
                                         active: true, healthy: true, expired: true), .expired)
        }
    }

    @MainActor func testEarlyJumpsRewindsAndPlaybackErrorsRemainTerminal() async {
        typealias Stop = StudioOncePlaybackStop
        func stop(_ event: Stop.Event, _ position: Double) -> Stop? {
            Stop.classify(event, position: position, previous: 0.75, end: 1, frames: 9,
                          active: true, healthy: true, expired: false)
        }
        XCTAssertNil(stop(.tick, 0.80))
        XCTAssertEqual(stop(.jump, Double(1).nextDown), .jump)
        XCTAssertEqual(stop(.jump, 0), .reversed)
        XCTAssertEqual(stop(.tick, 0.74), .reversed)
        XCTAssertEqual(stop(.tick, .nan), .invalidTime)
        XCTAssertEqual(stop(.failure, 1), .playerFailure)
        XCTAssertEqual(stop(.stall, 1), .stall)
        XCTAssertNil(Stop.classify(.jump, position: 0, previous: 0, end: 1, frames: 0,
                                   active: true, healthy: true, expired: false))
    }

    #if canImport(AVFoundation)
    @MainActor func testOnlyVerifiedPhotoCanReachProtectedLayer() async throws {
        let photo = try StudioRendererTests.photo()
        let png = try Data(contentsOf: photo.url)
        let invalid = StudioViewOnceSession(kind: .photo, expires: .max, active: { true })
        await invalid.open { (png, "image/jpeg") }
        XCTAssertEqual(invalid.state, .unavailable)
        XCTAssertEqual(invalid.display.submittedFrames, 0)
        let session = StudioViewOnceSession(kind: .photo, expires: .max, active: { true })
        defer { session.close() }
        await session.open { (png, "image/png") }
        XCTAssertEqual(session.state, .showing)
        let layer = try XCTUnwrap(session.display.layer as? AVSampleBufferDisplayLayer)
        XCTAssertTrue(layer.preventsCapture)
        XCTAssertEqual(session.display.submittedFrames, 1)
        await session.open { XCTFail("Second claim"); throw StudioError.input }
        session.close()
        XCTAssertTrue(session.display.isHidden)
        XCTAssertEqual(session.state, .closed)
        XCTAssertEqual(session.lifetime.remaining(), .zero)
    }

    @MainActor func testNoDeadlineNeedsExplicitSingleUseAndOnlyAcceptsVideo() async throws {
        var bytes = Data([1, 2, 3])
        let ordinary = StudioAttachmentLifetime(expires: .max)
        XCTAssertThrowsError(try StudioTimedResource(bytes: &bytes, filename: "video.mp4", lifetime: ordinary))
        let once = StudioAttachmentLifetime(expires: .max, viewOnce: true)
        XCTAssertThrowsError(try StudioTimedResource(bytes: &bytes, filename: "voice.m4a", lifetime: once))
        let resource = try StudioTimedResource(bytes: &bytes, filename: "video.mp4", lifetime: once)
        XCTAssertFalse(resource.asset.url.isFileURL)
        XCTAssertTrue(bytes.isEmpty)
        XCTAssertEqual(resource.residentBytes, 3)
        resource.revoke()
        XCTAssertEqual(resource.residentBytes, 0)
        XCTAssertEqual(once.remaining(), .zero)
        bytes = Data([3, 4, 5])
        XCTAssertThrowsError(try StudioTimedResource(bytes: &bytes, filename: "video.mp4", lifetime: once))
    }

    @MainActor func testVideoPlaysOnceAndRevokesMemoryOnCompletion() async throws {
        let clip = try await silentClip()
        let bytes = try Data(contentsOf: clip.url)
        let session = StudioViewOnceSession(kind: .video, expires: .max, active: { true })
        defer { session.close() }
        await session.open { (bytes, "video/mp4") }
        XCTAssertEqual(session.state, .showing)
        XCTAssertEqual(session.display.residentBytes, bytes.count)
        for _ in 0..<100 where session.state == .showing { try await Task.sleep(for: .milliseconds(100)) }
        let detail = "stop=\(session.playbackStop?.rawValue ?? "none"), frames=\(session.display.submittedFrames), " +
            "event=\(session.display.lastEvent?.rawValue ?? "none"), position=\(session.display.lastPosition.seconds), " +
            "last=\(session.display.previous.seconds), duration=\(session.display.naturalEnd.seconds)"
        XCTAssertGreaterThan(session.display.submittedFrames, 0, detail)
        XCTAssertEqual(session.state, .closed, detail)
        XCTAssertTrue(session.playbackStop?.completed == true, detail)
        XCTAssertEqual(session.display.residentBytes, 0)
        XCTAssertTrue(session.display.isHidden)
        XCTAssertThrowsError(try session.lifetime.check())
        await session.open { XCTFail("Replayed a finished movie"); throw StudioError.input }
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
    #endif
}
