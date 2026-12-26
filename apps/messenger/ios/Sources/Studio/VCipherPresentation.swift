// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// A user-initiated request can complete after the scanner has been dismissed,
/// interrupted, or replaced by another request. Only its original view may open.
struct VCipherCameraAccess {
    private(set) var pending: UUID?
    private(set) var running = false

    mutating func request(visible: Bool) -> UUID? {
        guard visible, pending == nil, !running else { return nil }
        let token = UUID()
        pending = token
        return token
    }

    @discardableResult
    mutating func complete(_ token: UUID, granted: Bool, visible: Bool) -> Bool {
        guard pending == token else { return false }
        pending = nil
        running = granted && visible
        return true
    }

    mutating func stop() {
        pending = nil
        running = false
    }
}

/// Manual navigation is always available. Automatic playback is opt-in, makes
/// one pass and stops on the last frame, so a missed frame can be revisited.
struct VCipherPlayback {
    private(set) var page = 0
    private(set) var playing = false

    mutating func move(to requested: Int, total: Int) {
        playing = false
        if requested >= 0 && requested < total { page = requested }
    }

    mutating func toggle(total: Int) {
        guard total > 1 else { stop(); return }
        if !playing && page >= total - 1 { page = 0 }
        playing.toggle()
    }

    mutating func tick(total: Int, visible: Bool) {
        guard playing, visible, page + 1 < total else { stop(); return }
        page += 1
        if page == total - 1 { stop() }
    }

    mutating func stop() { playing = false }
}
