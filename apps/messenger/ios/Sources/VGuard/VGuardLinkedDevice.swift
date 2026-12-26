// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Keeps only the outcome and a monotonic timestamp. Bind requests to a single
/// run of the unlocked, signed-in account and discard late replies on changes.
struct VGuardLinkedDevice {
    enum Outcome: Equatable {
        case onlyCurrent, unexpected, unavailable

        static func inspect(_ response: Data?, current: String) -> Self {
            guard VxMatrixRules.device(current), let response,
                  let body = try? vxObject(response, limit: 262_144),
                  body["errcode"] == nil, body["next_batch"] == nil,
                  let devices = body["devices"] as? [[String: Any]], !devices.isEmpty else {
                return .unavailable
            }
            guard devices.count == 1 else { return .unexpected }
            guard let id = devices[0]["device_id"] as? String, VxMatrixRules.device(id) else {
                return .unavailable
            }
            return id == current ? .onlyCurrent : .unexpected
        }
    }

    struct Request: Equatable {
        let id = UUID()
        fileprivate let started: TimeInterval
    }
    private var last: (outcome: Outcome, stamp: TimeInterval)?
    private(set) var pending: Request?

    /// Four-minute refresh, five-minute hard stop, shorter retry after failure.
    /// Using the beginning of the check prevents a slow reply extending access.
    mutating func begin(at time: TimeInterval, retry: Bool = false) -> Request? {
        guard time.isFinite, time >= 0, pending == nil else { return nil }
        if let last {
            let interval: TimeInterval = retry ? 10 : (last.outcome == .onlyCurrent ? 240 : 60)
            guard time - last.stamp >= interval else { return nil }
        }
        let request = Request(started: time)
        pending = request
        return request
    }

    @discardableResult mutating func finish(_ request: Request, outcome: Outcome, at time: TimeInterval) -> Bool {
        guard pending == request else { return false }
        pending = nil
        guard time.isFinite, time >= request.started, time - request.started < 300 else {
            last = nil
            return true
        }
        last = (outcome, request.started)
        return true
    }

    func status(at time: TimeInterval) -> VGuardMaximum.Status {
        guard let last else { return .checkingDevice }
        guard time.isFinite, time >= last.stamp, time - last.stamp < 300 else { return .deviceUnavailable }
        switch last.outcome {
        case .onlyCurrent: return .text
        case .unexpected: return .otherDevice
        case .unavailable: return .deviceUnavailable
        }
    }
}
