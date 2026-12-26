// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// A foreground permission to open an already verified, sealed conversation.
/// No destination, IP, contact or traffic log. Loss of proof always stops a new
/// operation. A changed interface also closes the current conversation.
struct VGuardMaximum {
    enum Status: Equatable {
        case standard, unavailable, checking, offline, dns, proxy, unknown, stale, text
        case checkingDevice, otherDevice, deviceUnavailable
        var explanation: String {
            switch self {
            case .standard: return "Standard Messenger settings"
            case .unavailable: return "Chats paused. Check Hardened access, App Lock and your connection."
            case .checking: return "Chats paused while checking this connection."
            case .offline: return "Chats paused. No route is available."
            case .dns: return "Chats paused. DNS is unavailable."
            case .proxy: return "Chats paused. iOS reports a proxy for Messenger."
            case .unknown: return "Chats paused. The current route or proxy could not be checked."
            case .stale: return "Chats paused. Waiting for a fresh network check."
            case .checkingDevice: return "Chats paused while checking signed-in devices."
            case .otherDevice: return "Chats paused. Review unexpected devices signed in to this account."
            case .deviceUnavailable: return "Chats paused. Waiting for a fresh device check."
            case .text: return "Verified chats · Text and relay calls"
            }
        }
    }

    enum Action: CaseIterable {
        case text, call, privateGroup, conference, attachment, retry, confirmContact, profileChange, newChat, contactLookup, accountReplacement
    }

    private let grant: VGuardScope
    let run = UUID()
    var linked = VGuardLinkedDevice()
    private var reading: (path: VGuardRoute, proxy: VGuardProxy, time: TimeInterval)?
    private var lastSampleTime: TimeInterval = 0
    init(grant: VGuardScope) { self.grant = grant }

    @discardableResult
    mutating func update(path: VGuardRoute, proxy: VGuardProxy, time: TimeInterval,
                         run: UUID, scope: VGuardScope?) -> Bool {
        guard run == self.run, grant == scope else { return false }
        // An invalid sample must revoke a previous direct route. Retain the
        // last valid time so an older observation cannot reopen the chat.
        guard time.isFinite, time >= lastSampleTime else {
            let hadReading = reading != nil
            reading = nil
            linked = VGuardLinkedDevice()
            return hadReading
        }
        let changed = reading.map { $0.path != path || $0.proxy != proxy ||
            time - $0.time > 18 } ?? false
        if changed { linked = VGuardLinkedDevice() }
        lastSampleTime = time
        reading = (path, proxy, time)
        return changed
    }

    func status(scope: VGuardScope?, time: TimeInterval) -> Status {
        let route = routeStatus(scope: scope, time: time)
        guard route == .text else { return route }
        return linked.status(at: time)
    }

    func routeStatus(scope: VGuardScope?, time: TimeInterval) -> Status {
        guard grant == scope else { return .unavailable }
        guard let reading else { return .checking }
        guard time.isFinite, time >= reading.time, time - reading.time <= 18 else { return .stale }
        switch reading.path {
        case .offline: return .offline
        case .unknown: return .unknown
        case .connected(_, false): return .dns
        case .connected(_, true):
            switch reading.proxy {
            case .direct: return .text
            case .configured: return .proxy
            case .unknown: return .unknown
            }
        }
    }

    static func allows(_ action: Action, mode: Status, previouslyCompared: Bool,
                       trustedRoom: Bool, conflict: Bool) -> Bool {
        guard mode != .standard else { return true } // existing Messenger checks still apply
        return mode == .text && (action == .text || action == .call) && previouslyCompared && trustedRoom && !conflict
    }

    static func canDisplay(_ text: String) -> Bool {
        !text.isEmpty && text.utf8.count <= 4_096 && !StudioCourier.recognizes(text)
    }

    static func mayEnable(scope: VGuardScope?, expected: VGuardScope?, pin: Bool,
                          conflict: Bool, idle: Bool, replacement: Bool) -> Bool {
        expected != nil && scope == expected && pin && !conflict && idle && !replacement
    }
}
