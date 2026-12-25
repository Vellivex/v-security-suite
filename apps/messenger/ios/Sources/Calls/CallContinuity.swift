// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

// The invitation deadline only limits answering. A late but timely answer
// gets the same bounded media setup window as an early answer. Native clocks
// keep these limits even if rendering or a relay read stops responding.
struct CallContinuity {
    typealias Instant = ContinuousClock.Instant
    private let answerBy: Instant
    private let wallExpiry: Int64
    private let stopBy: Instant
    private var acceptedAt: Instant?
    private var interruptedAt: Instant?
    private var lastAudioCheck: Instant?
    private var connectedAt: Instant?
    var established: Bool { connectedAt != nil }

    /// The connected timer excludes ringing and initial setup. A reconnect
    /// does not restart it and changing the device clock cannot advance it.
    func elapsed(now: Instant = .now) -> Int? {
        guard let connectedAt, now >= connectedAt else { return nil }
        return Int(connectedAt.duration(to: now).components.seconds)
    }
    var accepted: Bool { acceptedAt != nil }

    init(invitation: CallInvitation, wall: Int64 = CallInvitation.now, now: Instant = .now) {
        wallExpiry = invitation.expires
        let maximum = CallInvitation.lifetime + 10_000
        let remaining = wall > 0 && wall < wallExpiry ? min(maximum, wallExpiry-wall) : 0
        answerBy = now.advanced(by: .milliseconds(remaining))
        stopBy = now.advanced(by: .seconds(3600))
    }

    func timeout(wall: Int64 = CallInvitation.now, now: Instant = .now) -> CallFailure? {
        if now >= stopBy { return .limit }
        guard let acceptedAt else {
            return wall <= 0 || wall >= wallExpiry || now >= answerBy ? .stale : nil
        }
        if !established && now >= acceptedAt.advanced(by: .seconds(40)) { return .media }
        if let interruptedAt, now >= interruptedAt.advanced(by: .seconds(25)) { return .media }
        return nil
    }

    mutating func accept(wall: Int64 = CallInvitation.now, now: Instant = .now) throws {
        if let failure = timeout(wall: wall, now: now) { throw failure }
        guard !accepted else { throw CallFailure.sequence }
        acceptedAt = now
    }

    mutating func media(connected: Bool, now: Instant = .now) throws {
        guard accepted else { throw CallFailure.sequence }
        if let failure = timeout(now: now) { throw failure }
        if connected {
            if connectedAt == nil { connectedAt = now }
            interruptedAt = nil
        } else if established && interruptedAt == nil {
            interruptedAt = now
        }
    }

    mutating func shouldSample(now: Instant = .now) -> Bool {
        guard accepted, lastAudioCheck == nil || lastAudioCheck!.advanced(by: .seconds(4)) <= now else { return false }
        lastAudioCheck = now
        return true
    }
}
