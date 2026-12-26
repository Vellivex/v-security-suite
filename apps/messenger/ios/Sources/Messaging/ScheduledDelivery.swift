// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

// A second, already established conversation may send when the user explicitly
// permitted foreground delivery. It never opens a room, authorises new keys,
// writes a background job or changes the conversation the user is viewing.
extension VxScheduledText {
    func requireForegroundRoute(selected: String?, rooms: [VxMatrixRoom], blocked: Set<String>,
                                session: VxSession, now: Int64) throws {
        let pair = target.pair
        guard otherScreens == true, selected != pair.room,
              session.maximumProtection != true, !session.conflict,
              session.id == target.session, pair.owner == session.userID, pair.mine == session.deviceID,
              action(now:now,matching:target) == .send,
              !blocked.contains(pair.peer) else { throw VxFailure.changed }
        let matches = rooms.filter { $0.id == pair.room }
        guard matches.count == 1, let room = matches.first, room.trusted, !room.invited, room.peer == pair.peer
        else { throw VxFailure.changed }
    }
}

extension VxScheduleTarget {
    // The caller has checked the signed directory and checkpoint. Keep both
    // the long-lived contact binding and the exact current automatic session.
    static func capture(_ state: VxConversation, account: VxSession, link: VxMatrixPair,
                        reference: String?) throws -> Self {
        let pair = state.pair
        guard state.verified, state.canSend, state.pendingAck == nil, state.moreMail != true,
              state.scheduledPacket == nil,
              state.box.pending() == nil, let remote = state.ratchet.remote,
              !account.conflict, account.userID == link.owner, account.deviceID == pair.mine,
              pair.owner == link.owner, pair.peer == link.peer, pair.room == link.roomID,
              remote.sender == pair.peer, remote.device == pair.other,
              state.ratchet.local.sender == pair.owner, state.ratchet.local.device == pair.mine
        else { throw VxFailure.changed }
        var snapshot = state
        let effective = try snapshot.effectiveTimer(0,reference:reference)
        let binding = try vxDigest(vxArray(["Vellivex scheduled text 1",link.ownerKey,link.peerKey,
            state.ratchet.local.identity.base64EncodedString(),remote.identity.base64EncodedString()]))
        let target = Self(session:account.id,pair:pair,identities:binding,personal:state.personalTimer ?? 0,
                          sharedID:reference,sharedDuration:reference.flatMap { state.timers[$0] } ?? 0)
        try target.validate(session:account.id,owner:account.userID)
        guard target.duration == effective else { throw VxFailure.changed }
        return target
    }
}

extension VxConversation {
    // Preserve the ratchet advance even if the process stops mid-request.
    // A scheduled draft must never become a manually retryable direct packet.
    func reservedScheduleState(_ mail: VxDeposit, expected: VxScheduledText, now: Int64) throws -> Self {
        guard let body = expected.body, expected.action(now:now,matching:expected.target) == .send,
              verified, pair == expected.target.pair, groupFlight == nil, pendingHardened == false,
              let row = pendingLine, row.own, row.id == mail.eventID, row.at == mail.at,
              row.expires == mail.expires, mail.validUntil > now, box.pending(now:now) == mail,
              row.at >= expected.when else { throw VxFailure.changed }
        let duration = expected.target.duration
        let clear = try vxObject(row.body)
        if duration == 0 {
            guard row.expires == .max, clear.count == 2, clear["msgtype"] as? String == "m.text",
                  clear["body"] as? String == body else { throw VxFailure.changed }
        } else {
            guard row.expires > row.at, row.expires - row.at == duration, clear.count == 3,
                  clear["msgtype"] as? String == "m.text", clear["body"] as? String == Self.timerFallback,
                  let timer = clear[VxSealedRoute.timed] as? VXJSON, timer.count == 3,
                  try vxInt(timer["version"]) == 1, timer["text"] as? String == body,
                  try vxInt(timer["duration_ms"]) == duration else { throw VxFailure.changed }
        }
        var saved = self
        saved.discardPending()
        saved.scheduledPacket = mail.body
        return saved
    }
}
