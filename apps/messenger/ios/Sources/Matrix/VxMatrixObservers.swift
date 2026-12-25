// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import MatrixRustSDK

/// SDK callbacks can arrive on worker threads. Preserve the registration
/// generation and feed the main actor in FIFO order without logging contents.
enum VxMatrixUpdate {
    case rejected
    case sync(SyncServiceState)
    case device(ToDeviceMessage)
}

final class VxMatrixObserver: ClientDelegate, SyncServiceStateObserver, ToDeviceMessageListener, @unchecked Sendable {
    private let output: AsyncStream<VxMatrixUpdate>.Continuation
    init(_ output: AsyncStream<VxMatrixUpdate>.Continuation) { self.output = output }
    func didReceiveAuthError(isSoftLogout: Bool) { output.yield(.rejected) }
    func onBackgroundTaskErrorReport(taskName: String, error: BackgroundTaskFailureReason) {}
    func onUpdate(state: SyncServiceState) { output.yield(.sync(state)) }
    func onMessage(message: ToDeviceMessage) {
        if message.eventType == VxMatrixRules.setup && message.content.utf8.count < 41_000 {
            output.yield(.device(message))
        }
    }
}

enum VxMatrixRoomUpdate {
    case live(RoomMessageLikeEvent)
    case timeline([TimelineDiff])
}

final class VxMatrixRoomObserver: RoomMessageLikeEventsListener, TimelineListener, @unchecked Sendable {
    private let output: AsyncStream<VxMatrixRoomUpdate>.Continuation
    init(_ output: AsyncStream<VxMatrixRoomUpdate>.Continuation) { self.output = output }
    func onUpdate(diff: [TimelineDiff]) { output.yield(.timeline(diff)) }
    func onEvent(event: RoomMessageLikeEvent) {
        if event.eventType == .roomMessage && event.contentJson.utf8.count < 45_000 {
            output.yield(.live(event))
        }
    }
}

final class VxRecoveryObserver: EnableRecoveryProgressListener, @unchecked Sendable {
    func onUpdate(status: EnableRecoveryProgress) {}
}

final class VxForegroundListener: RoomMessageLikeEventsListener, @unchecked Sendable {
    private let output: AsyncStream<RoomMessageLikeEvent>.Continuation
    init(_ output: AsyncStream<RoomMessageLikeEvent>.Continuation) { self.output = output }
    func onEvent(event: RoomMessageLikeEvent) {
        if event.eventType == .roomMessage && event.contentJson.utf8.count < 45_000 {
            output.yield(event)
        }
    }
}
