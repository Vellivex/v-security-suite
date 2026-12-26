// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Session memory only. Do not make this type Codable, write a draft to
/// Matrix, include it in a backup or restore it through OS scene state.
struct VxTextDrafts: CustomStringConvertible {
    struct Entry: Identifiable, CustomStringConvertible {
        let id = UUID()
        let target: VxScheduleTarget
        let text: String
        let at: TimeInterval
        var description: String { "Private text draft" }
        func fresh(_ now: TimeInterval) -> Bool { (0..<1800).contains(now-at) }
    }
    private var entries = [String:Entry]()
    var description: String { "Private text drafts" }
    var isEmpty: Bool { entries.isEmpty }
    var count: Int { entries.count }

    func draft(_ target: VxScheduleTarget, now: TimeInterval) -> Entry? {
        guard let row = entries[target.pair.room], row.target == target, row.fresh(now),
              target.duration == 0 else { return nil }
        return row
    }
    func contains(_ room: VxMatrixRoom, session: UUID, now: TimeInterval) -> Bool {
        guard !room.invited, room.trusted, let row = entries[room.id], row.fresh(now) else { return false }
        return row.target.session == session && room.peer == row.target.pair.peer
    }
    @discardableResult mutating func edit(_ text: String, target: VxScheduleTarget, now: TimeInterval) -> UUID? {
        let room = target.pair.room
        discard(room)
        guard target.duration == 0, VxScheduledText.valid(text), now.isFinite, now >= 0 else { return nil }
        if entries.count >= 12, let oldest = entries.min(by:{ $0.value.at < $1.value.at }) { discard(oldest.key) }
        let row = Entry(target:target,text:text,at:now)
        entries[room] = row
        return row.id
    }
    mutating func discard(_ room: String, matching revision: UUID? = nil) {
        guard revision == nil || entries[room]?.id == revision else { return }
        entries.removeValue(forKey:room)
    }
    mutating func prune(session: UUID, rooms: [VxMatrixRoom], blocked: Set<String>, now: TimeInterval) {
        entries = entries.filter { id,row in
            row.target.session == session && row.fresh(now) && !blocked.contains(row.target.pair.peer) &&
                rooms.contains { $0.id == id && $0.peer == row.target.pair.peer && !$0.invited && $0.trusted }
        }
    }
}
