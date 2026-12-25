// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
#if canImport(AVFoundation)
import AVFoundation
#endif
@testable import Vellivex

final class StudioAttachmentLifetimeTests: XCTestCase {
    func testBackwardClockAndPausedPlaybackCannotExtendLifetime() throws {
        let start = ContinuousClock.now
        let item = StudioAttachmentLifetime(expires: 14_000, wall: 10_000, instant: start)
        XCTAssertEqual(item.remaining(wall: 11_000, instant: start + .seconds(1)), .seconds(3))
        XCTAssertEqual(item.remaining(wall: 1, instant: start + .seconds(2)), .seconds(2))
        XCTAssertEqual(item.remaining(wall: 2, instant: start + .seconds(4)), .zero)
        XCTAssertEqual(item.remaining(wall: 0, instant: start + .seconds(5)), .zero)
        XCTAssertThrowsError(try item.check())
    }

    func testForwardClockShortensDeadlinePermanentlyIncludingDuringDownload() {
        let start = ContinuousClock.now
        let item = StudioAttachmentLifetime(expires: 20_000, wall: 10_000, instant: start)
        XCTAssertEqual(item.remaining(wall: 19_800, instant: start + .seconds(1)), .milliseconds(200))
        XCTAssertEqual(item.remaining(wall: 12_000, instant: start + .milliseconds(1_100)), .milliseconds(100))
        XCTAssertEqual(item.remaining(wall: 20_000, instant: start + .milliseconds(1_150)), .zero)
        XCTAssertEqual(item.remaining(wall: 11_000, instant: start + .milliseconds(1_180)), .zero)
    }

    func testExpiredDataCannotReopenAndOrdinaryMediaHasNoDeadline() throws {
        let start = ContinuousClock.now
        for value in [Int64.min, 0, 80, 100] {
            let item = StudioAttachmentLifetime(expires: value, wall: 100, instant: start)
            XCTAssertTrue(item.timed)
            XCTAssertEqual(item.remaining(wall: 0, instant: start), .zero)
            XCTAssertThrowsError(try item.check())
        }
        let ordinary = StudioAttachmentLifetime(expires: .max, wall: 100, instant: start)
        XCTAssertFalse(ordinary.timed)
        XCTAssertGreaterThan(ordinary.remaining(wall: Int64.max, instant: start + .seconds(86_400)), .zero)
        try ordinary.check()
    }

    func testMediaRangesClampAtEOFAndRejectInvalidOffsets() {
        let range = StudioAttachmentLifetime.byteRange
        XCTAssertEqual(range(512, 32, 40, 16, false), 40..<48)
        XCTAssertEqual(range(512, 32, 40, Int.max, false), 40..<512)
        XCTAssertEqual(range(512, 32, 40, -1, true), 40..<512)
        XCTAssertEqual(range(512, 512, 512, 1, false), 512..<512)
        XCTAssertNil(range(512, 32, 40, 7, false))
        XCTAssertNil(range(512, 32, 4, 16, false))
        XCTAssertNil(range(512, Int64.max, Int64.max, 1, false))
        XCTAssertNil(range(512, -1, 0, 1, false))
        XCTAssertNil(range(0, 0, 0, 1, true))
    }

    func testDownloadFinishingAtDeadlineCannotReachDecoderOrMakeAnotherRequest() async throws {
        let deadline = StudioAttachmentLifetime(expires: vxNow() + 60_000)
        var requests = 0
        do {
            _ = try await deadline.fetch {
                requests += 1
                await Task.yield()
                _ = deadline.remaining(wall: deadline.expires)
                return Data([1, 2, 3])
            }
            XCTFail("A response arriving after expiry reached the decoder")
        } catch is CancellationError {}
        do {
            _ = try await deadline.fetch {
                requests += 1
                return Data()
            }
            XCTFail("Reopened an expired transfer")
        } catch is CancellationError {}
        XCTAssertEqual(requests, 1)
        let plain = StudioAttachmentLifetime(expires: .max)
        let received = try await plain.fetch { Data([7]) }
        XCTAssertEqual(received, Data([7]))
    }

    #if canImport(AVFoundation)
    @MainActor func testTimedVoiceUsesRevocableMemoryWithoutAFileURL() async throws {
        let take = try StudioRendererTests.tone()
        let standard = try await StudioRenderer.standardCopy(take)
        var bytes = try StudioOutput(standard: standard).data
        let length = bytes.count
        let lifetime = StudioAttachmentLifetime(expires: vxNow() + 60_000)
        let media = try StudioTimedResource(bytes: &bytes, filename: "voice.m4a", lifetime: lifetime)
        defer { media.revoke() }
        XCTAssertTrue(bytes.isEmpty)
        XCTAssertFalse(media.asset.url.isFileURL)
        XCTAssertEqual(media.asset.url.scheme, "vx-private-media")
        XCTAssertEqual(media.residentBytes, length)
        let audio = try await media.asset.loadTracks(withMediaType: .audio)
        let playable = try await media.asset.load(.isPlayable)
        XCTAssertTrue(playable)
        XCTAssertEqual(audio.count, 1)
        XCTAssertEqual(lifetime.remaining(wall: lifetime.expires), .zero)
        media.revoke()
        XCTAssertEqual(media.residentBytes, 0)
        var second = try StudioOutput(standard: standard).data
        XCTAssertThrowsError(try StudioTimedResource(bytes: &second, filename: "voice.m4a", lifetime: lifetime))
    }
    #endif
}
