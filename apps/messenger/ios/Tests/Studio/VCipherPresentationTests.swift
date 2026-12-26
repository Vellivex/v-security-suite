// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class VCipherPresentationTests: XCTestCase {
    func testScannerRefusesLatePermissionAfterDismissalOrBackground() throws {
        var access = VCipherCameraAccess()
        XCTAssertNil(access.request(visible: false))
        let first = try XCTUnwrap(access.request(visible: true))
        XCTAssertNil(access.request(visible: true))
        access.stop()
        let second = try XCTUnwrap(access.request(visible: true))
        XCTAssertFalse(access.complete(first, granted: true, visible: true))
        XCTAssertEqual(access.pending, second)
        XCTAssertTrue(access.complete(second, granted: true, visible: false))
        XCTAssertFalse(access.running)
        let denied = try XCTUnwrap(access.request(visible: true))
        XCTAssertTrue(access.complete(denied, granted: false, visible: true))
        XCTAssertFalse(access.running)
        let grant = try XCTUnwrap(access.request(visible: true))
        XCTAssertTrue(access.complete(grant, granted: true, visible: true))
        XCTAssertTrue(access.running)
        access.stop()
        XCTAssertFalse(access.running)
        XCTAssertFalse(access.complete(grant, granted: true, visible: true))
        XCTAssertFalse(access.running)
    }

    func testPlaybackStopsAtLastFrameAndManualNavigationCancelsIt() {
        var playback = VCipherPlayback()
        playback.toggle(total: 1)
        XCTAssertFalse(playback.playing)
        playback.tick(total: 3, visible: true)
        XCTAssertEqual(playback.page, 0)
        playback.toggle(total: 3)
        playback.tick(total: 3, visible: true)
        XCTAssertEqual(playback.page, 1)
        playback.tick(total: 3, visible: true)
        XCTAssertEqual(playback.page, 2)
        XCTAssertFalse(playback.playing)
        playback.toggle(total: 3)
        XCTAssertEqual(playback.page, 0)
        playback.move(to: 2, total: 3)
        XCTAssertFalse(playback.playing)
        playback.move(to: -1, total: 3)
        playback.move(to: 3, total: 3)
        XCTAssertEqual(playback.page, 2)
        playback.toggle(total: 3)
        playback.tick(total: 3, visible: false)
        XCTAssertEqual(playback.page, 0)
        XCTAssertFalse(playback.playing)
    }

    func testPartialTransferIsDiscardedWithoutReceivingAnotherFrame() throws {
        let frames = try VCipherTransfer(VCipherTransferTests.envelope()).frames
        var collecting = VCipherTransfer.Collector()
        XCTAssertNil(try collecting.add(frames[0], now: 10))
        XCTAssertNil(try collecting.add(frames[0], now: 309))
        XCTAssertFalse(collecting.expireIfNeeded(now: 310))
        XCTAssertTrue(collecting.expireIfNeeded(now: 310.1))
        XCTAssertEqual(collecting.total, 0)
        XCTAssertEqual(collecting.received, 0)
        XCTAssertFalse(collecting.expireIfNeeded(now: 311))
        XCTAssertNil(try collecting.add(frames[1], now: 320))
        XCTAssertTrue(collecting.expireIfNeeded(now: 319))
        XCTAssertEqual(collecting.received, 0)
    }
}
