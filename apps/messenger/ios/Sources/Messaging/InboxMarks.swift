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

// Rotate through the already verified, unambiguous rooms. The cursor carries
// no contact identifiers and is discarded on a change of account.
struct VxInboxSweep {
    private var session: UUID?
    private var position = 0
    mutating func next(_ rooms: [VxMatrixRoom], session id: UUID, blocked: Set<String>,
                       maximum: Bool) -> [VxMatrixRoom] {
        if session != id { session = id; position = 0 }
        guard !maximum else { position = 0; return [] }
        let allowed = rooms.filter { !$0.invited && $0.trusted && !blocked.contains($0.peer) }
        let counts = Dictionary(grouping:allowed,by:{ $0.peer })
        let peers = allowed.filter { counts[$0.peer]?.count == 1 }
        guard !peers.isEmpty else { position = 0; return [] }
        let amount = min(peers.count,4)
        let result = (0..<amount).map { peers[(position+$0)%peers.count] }
        position = (position+amount)%peers.count
        return result
    }

    static func hasArrival(_ lines: [VxLine], previous: Set<String>, now: Int64) -> Bool {
        lines.contains { !$0.own && !$0.id.isEmpty && $0.onceClosed != true &&
            $0.expires > now && !previous.contains($0.id) }
    }
}

extension VxInboxMarks {
    // A repeat delivery can never toggle the user's unread mark off.
    mutating func arrived(in room: VxMatrixRoom, account: UUID) throws -> Bool {
        try validate(account)
        guard room.trusted, !room.invited else { throw VxFailure.changed }
        guard !unread.contains(room.id) else { return false }
        var copy = self
        try copy.toggle(.unread,room:room)
        self = copy
        return true
    }
}
