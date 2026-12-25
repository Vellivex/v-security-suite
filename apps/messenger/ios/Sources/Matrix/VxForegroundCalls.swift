// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// A foreground review holds only the still-encrypted packet. Never keep
/// decrypted media keys in a banner or surface the invitation to iOS.
struct VxForegroundInvite: Identifiable, CustomStringConvertible, CustomDebugStringConvertible {
    let event: VxMatrixEvent
    let expires: Int64
    let video: Bool
    var id: String { event.id }
    var roomID: String { event.pair.roomID }
    var peer: String { event.sender }
    var description: String { "Foreground invitation (private)" }
    var debugDescription: String { description }
}

struct VxForegroundCalls {
    private var recent: [String: Int64] = [:]

    static func fresh(stamp: Int64, now: Int64) -> Bool {
        guard now > 0, stamp > 0 else { return false }
        return stamp <= now ? now - stamp < CallInvitation.lifetime : stamp - now <= 10_000
    }

    /// Use a copy of the verified persistent session. Only opening the room
    /// consumes the ratchet step and lets the user review the callback.
    mutating func preview(_ event: VxMatrixEvent, conversation: VxConversation, directory: VxPair,
                          log: VxLog, now: Int64 = vxNow()) throws -> VxForegroundInvite? {
        recent = recent.filter { $0.value > now }
        let pair = event.pair
        guard Self.fresh(stamp: event.timestamp, now: now), recent[event.id] == nil,
              recent.count < 128, !conversation.events.contains(event.id), event.sender == directory.peer,
              pair.owner == directory.owner, pair.peer == directory.peer, pair.roomID == directory.room,
              conversation.pair == directory, conversation.verified, conversation.canSend,
              let checkpoint = conversation.box.peerCheckpoint else { return nil }
        try log.requireCurrent(pair.owner, master: pair.ownerKey)
        try log.requireCurrent(pair.peer, master: pair.peerKey)
        try log.compare(checkpoint)
        let packet = try VxMatrixRules.packet(event.content, pair: pair, sender: event.sender)
        guard packet.kind == "data", packet.tag == directory.tag else { return nil }
        var ratchet = conversation.ratchet
        guard let data = try ratchet.receive(packet, from: directory.peer, now: now),
              let call = try? CallInvitation.parse(content: data, roomID: pair.roomID, sender: directory.peer,
                                                   userID: directory.owner, now: now),
              recent[call.id] == nil else { return nil }
        recent[event.id] = call.expires
        recent[call.id] = call.expires
        return VxForegroundInvite(event: event, expires: call.expires, video: call.video)
    }
}
