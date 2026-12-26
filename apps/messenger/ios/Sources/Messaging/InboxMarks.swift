// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

// Private room organisation is per account on this phone. Never add a
// favourite, archive or read receipt to unencrypted Matrix account data.
struct VxInboxMarks: Codable, Equatable, CustomStringConvertible {
    enum Filter: String, CaseIterable { case chats = "Chats", marked = "Unread", requests = "Requests", archive = "Archive" }
    enum Action { case pin, archive, unread }
    static let key = "inbox-marks-v1"
    var description: String { "Local chat settings" }
    let session: UUID
    private(set) var pinned = Set<String>()
    private(set) var archived = Set<String>()
    private(set) var unread = Set<String>()

    func validate(_ id: UUID) throws {
        guard id == session, [pinned,archived,unread].allSatisfy({
            $0.count <= 4096 && $0.allSatisfy(VxMatrixRules.validRoom)
        }) else { throw VxFailure.storage }
    }

    mutating func toggle(_ action: Action, room: VxMatrixRoom) throws {
        guard !room.invited, VxMatrixRules.validRoom(room.id), VxMatrixRules.local(room.peer)
        else { throw VxFailure.changed }
        switch action {
        case .pin: pinned.formSymmetricDifference([room.id])
        case .archive: archived.formSymmetricDifference([room.id])
        case .unread: unread.formSymmetricDifference([room.id])
        }
        try validate(session)
    }

    func visible(_ rooms: [VxMatrixRoom], filter: Filter, blocked: Set<String>, maximum: Bool,
                 query: String) -> [VxMatrixRoom] {
        let matches = rooms.filter { room in
            guard !blocked.contains(room.peer), !maximum || (room.trusted && !room.invited),
                  query.isEmpty || room.peer.localizedCaseInsensitiveContains(query) ||
                  room.title.localizedCaseInsensitiveContains(query) else { return false }
            switch filter {
            case .chats: return room.invited || !archived.contains(room.id)
            case .requests: return room.invited
            case .archive: return !room.invited && archived.contains(room.id)
            case .marked: return !room.invited && unread.contains(room.id) && !archived.contains(room.id)
            }
        }
        return matches.filter { pinned.contains($0.id) } + matches.filter { !pinned.contains($0.id) }
    }
}
