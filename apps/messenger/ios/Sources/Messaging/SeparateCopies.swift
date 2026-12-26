// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// The displayed recipients are a snapshot of established sealed sessions,
/// never a newly created room, group, blind contact lookup or shared packet.
struct VxSeparateCopies: Equatable, CustomStringConvertible {
    let targets: [VxScheduleTarget]
    var description: String { "Private recipients" }
    var limit: Int64? {
        guard let duration = targets.first?.duration, duration > 0 else { return nil }
        return duration
    }
    func duration(for target: VxScheduleTarget) -> Int64 {
        guard let limit else { return target.duration }
        return target.duration == 0 ? limit : min(limit,target.duration)
    }
    func validate(session: UUID, owner: String, source: VxPair, blocked: Set<String>) throws {
        guard (2...5).contains(targets.count), targets.first?.pair == source,
              Set(targets.map { $0.pair.room }).count == targets.count,
              Set(targets.map { $0.pair.peer }).count == targets.count else { throw VxFailure.changed }
        for target in targets {
            try target.validate(session:session,owner:owner)
            guard source.mine == target.pair.mine, !blocked.contains(target.pair.peer) else { throw VxFailure.changed }
        }
    }
    static func candidates(_ rooms: [VxMatrixRoom], source: VxPair, blocked: Set<String>) -> [VxMatrixRoom] {
        var represented: Set<String> = [source.owner,source.peer]
        return rooms.filter { room in
            room.trusted && !room.invited && room.id != source.room && !blocked.contains(room.peer)
                && represented.insert(room.peer).inserted
        }
    }
}

extension VxTextSchedule {
    // Validate the entire batch before the one encrypted local write. Each
    // entry is still independently cancellable, checked, reserved and sent.
    mutating func enqueue(_ copies: VxSeparateCopies, source: VxPair, blocked: Set<String>,
                          text: String, when: Int64, now: Int64) throws {
        try copies.validate(session:session,owner:owner,source:source,blocked:blocked)
        guard VxScheduledText.valid(text), items.count + copies.targets.count <= Self.limit
        else { throw VxFailure.size }
        var candidate = self
        for target in copies.targets {
            // A delayed delivery or an already ambiguous send is not a
            // reason to enqueue another copy to the same contact.
            guard !candidate.items.contains(where: {
                $0.target.pair.peer == target.pair.peer &&
                    ($0.status == .unconfirmed || ($0.status == .pending && $0.body == text))
            }) else { throw VxFailure.changed }
            try candidate.save(text:text,when:when,matching:target,otherScreens:true,copyLimit:copies.limit,now:now)
        }
        try candidate.validate(session:session,owner:owner)
        self = candidate
    }
}
