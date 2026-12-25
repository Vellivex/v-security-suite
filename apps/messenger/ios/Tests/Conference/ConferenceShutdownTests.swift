// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
import MatrixRustSDK
@testable import Vellivex

// Match the pinned SDK's non-cancellable receive with a local fixture.
private final class WaitingWidget: WidgetDriverHandleProtocol, @unchecked Sendable {
    let waiting = XCTestExpectation(description:"reader blocked")
    private let lock = NSLock()
    private var pending: CheckedContinuation<String?, Never>?
    var request: String?

    func recv() async -> String? {
        await withCheckedContinuation { callback in
            lock.lock()
            pending = callback
            lock.unlock()
            waiting.fulfill()
        }
    }
    func send(msg: String) -> Bool {
        lock.lock()
        request = msg
        let callback = pending
        pending = nil
        lock.unlock()
        callback?.resume(returning:"late reply")
        return true
    }
}

final class ConferenceShutdownTests: XCTestCase {
    @MainActor func testStopWakesBlockedReaderAndDropsLateReply() async throws {
        let fixture = WaitingWidget()
        var received = false
        let task = ConferenceWidgetRead.start(fixture) { _ in received = true }
        await fulfillment(of:[fixture.waiting],timeout:5)
        ConferenceWidgetRead.stop(task,handle:fixture,widget:"fixture")
        let done = expectation(description:"reader finished")
        Task { await task.value; done.fulfill() }
        await fulfillment(of:[done],timeout:5)
        XCTAssertFalse(received)
        let raw = try XCTUnwrap(fixture.request)
        let body = try vxObject(Data(raw.utf8))
        XCTAssertEqual(body["api"] as? String,"fromWidget")
        XCTAssertEqual(body["widgetId"] as? String,"fixture")
        XCTAssertEqual(body["action"] as? String,"supported_api_versions")
        XCTAssertEqual((body["data"] as? VXJSON)?.count,0)
        XCTAssertEqual(body.count,5)
    }
}
