// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Only the current visit to call review may use a readiness result. No
/// credentials or endpoints survive the check. Starting still needs a new grant.
enum CallRelayReadiness: Equatable {
    case idle, checking(UUID), available, unavailable

    var message: String {
        switch self {
        case .idle, .checking: return "Checking relay settings…"
        case .available: return "Relay settings available. The call will check the connection."
        case .unavailable: return "No usable relay settings. Relay-only calls cannot start."
        }
    }

    func permits(_ route: CallRoute?) -> Bool {
        guard let route else { return false }
        return route != .relay || self == .available
    }

    mutating func complete(_ check: UUID, ok: Bool) {
        guard self == .checking(check) else { return }
        self = ok ? .available : .unavailable
    }
}

/// An opaque revision is replaced on every path notification. Never retain
/// an interface, network name, address, account, contact or server identifier.
struct CallRelayMemory {
    typealias Instant = ContinuousClock.Instant
    private(set) var path: UUID?
    private var heardTCP: Instant?

    mutating func changed(available: Bool) {
        path = available ? UUID() : nil
        heardTCP = nil
    }

    mutating func heard(tcp: Bool, started: UUID?, now: Instant = .now) {
        heardTCP = tcp && started != nil && started == path ? now : nil
    }

    func preferTCP(now: Instant = .now) -> Bool {
        guard let heardTCP, path != nil, now >= heardTCP else { return false }
        return now < heardTCP.advanced(by: .seconds(600))
    }
}

/// Values originate in the bundled media client. No bridge text is rendered.
/// A hint can explain a delay, never establish a call or extend a deadline.
enum CallRouteHint: String, CaseIterable {
    case audio, mic, nosend, sent, arrived, stats, relay, mixed, secure, busy, local, pairing

    init?(_ value: String?, route: CallRoute?) {
        guard let route, let value, value.utf8.count <= 8, let hint = Self(rawValue:value) else { return nil }
        switch hint {
        case .relay, .mixed, .secure, .busy:
            guard route == .relay else { return nil }
            self = hint
        case .local: self = route == .relay ? .pairing : .local
        default: self = hint
        }
    }

    var progress: String {
        switch self {
        case .audio: return "Waiting for audio from the other phone."
        case .mic: return "Microphone input is paused on this iPhone."
        case .nosend: return "This iPhone hasn’t sent audio yet."
        case .sent: return "This iPhone sent audio. Waiting for the other phone."
        case .arrived: return "Audio arrived. Waiting for playback to start."
        case .stats: return "Checking incoming audio."
        case .relay: return "Relay assigned. Checking the connection between phones."
        case .mixed: return "Trying both relay routes. Direct calling stays off."
        case .secure: return "The relay connected. Setting up encrypted audio."
        case .busy: return "The relay is busy."
        case .local: return "One phone offered only local network names. Guest Wi-Fi can block this route."
        case .pairing: return "Testing a network route between the phones."
        }
    }

    func recovery(_ route: CallRoute?) -> String {
        switch self {
        case .audio: return "The network connected but audio didn’t arrive. Check microphone access on both phones."
        case .mic: return "Microphone input paused. Check microphone access and close other recording apps."
        case .nosend: return "This iPhone didn’t send audio. Check Messenger’s microphone permission in Settings."
        case .sent: return "This iPhone sent audio but received none. Check the other phone’s microphone and connection."
        case .arrived: return "Audio arrived but playback didn’t start. Check your audio output and try again."
        case .stats: return "This iPhone couldn’t confirm incoming audio. Check for iOS updates and try again."
        case .busy: return "The relay is busy. Wait a moment before calling again. Direct calling stayed off."
        case .secure: return "Encrypted audio setup didn’t finish. Direct calling stayed off."
        case .relay, .mixed: return "The phones couldn’t connect through the relay. Try a different network. Direct calling stayed off."
        case .local: return "One phone offered only local names. Try the same non-guest Wi-Fi or select Relay only on both phones."
        case .pairing:
            if route == .relay { return "Try the relay audio test on both phones. Direct calling stayed off." }
            return "The phones couldn’t connect. Try another network or select Relay only on both phones."
        }
    }
}
