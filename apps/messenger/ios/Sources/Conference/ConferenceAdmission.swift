// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// A conference can use a previously confirmed direct contact. It never creates
/// a contact, authorises a new device or writes a first continuity pin.
enum ConferenceAdmission {
    static func matches(direct: VxPair, compared: Bool, pin: String?, participant: VxPair) -> Bool {
        guard compared, let pin, !pin.isEmpty, direct.room.hasPrefix("!"),
              !participant.room.hasPrefix("!"), !participant.room.isEmpty else { return false }
        return direct.owner == participant.owner && direct.peer == participant.peer &&
            direct.mine == participant.mine && direct.other == participant.other &&
            direct.continuity == pin && participant.continuity == pin
    }
}
