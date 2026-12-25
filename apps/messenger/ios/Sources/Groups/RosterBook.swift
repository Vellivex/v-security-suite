// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

// Account-scoped value. A caller commits a draft to protected storage before
// publishing it or acknowledging the corresponding one-to-one inbox entry.
struct VxRosterBook: Codable, Equatable, CustomStringConvertible {
    static let field = "com.vellivex.roster.v2"
    static let lifetime: Int64 = 28 * 86_400_000
    static let notice = "Open this message in an updated Vellivex Messenger."
    private var ledger: VxRosterLedger
    var owner: String { ledger.owner }
    var description: String { "Private group book" }

    init(owner: String) throws {
        guard Self.user(owner) else { throw VxFailure.invalid }
        ledger = VxRosterLedger(owner:owner)
    }

    init(from decoder: Decoder) throws {
        ledger = try VxRosterLedger(from:decoder)
        try ledger.validate()
    }

    func encode(to encoder: Encoder) throws { try ledger.encode(to:encoder) }

    private mutating func commit(_ draft: VxRosterLedger, content: Bool = false) throws {
        var next = draft
        next.trim(force:false)
        guard !next.entries.values.contains(where:{ $0.messages.count > 250 }) else { throw VxFailure.size }
        let limit = content ? 780_000 : 940_000
        while try JSONEncoder().encode(next).count > limit {
            guard next.trim(force:true) else { throw VxFailure.size }
        }
        ledger = next
    }

    func groups(now: Int64 = vxNow()) -> [VxRoster] {
        ledger.entries.values.sorted { $0.id < $1.id }.map { group in
            let queue = ledger.queue.filter { $0.group == group.id && ledger.live($0,now:now) }
            return group.view(blocked:ledger.blocked,unsent:Set(queue.flatMap { $0.to.keys }),now:now)
        }
    }

    mutating func prune(now: Int64 = vxNow()) throws {
        guard now > 0 else { throw VxFailure.invalid }
        ledger.prune(now)
    }

    mutating func applyBlocks(_ blocked: Set<String>) throws {
        guard !blocked.contains(owner) else { throw VxFailure.invalid }
        guard ledger.blocked != blocked else { return }
        var draft = ledger
        draft.blocked = blocked
        for before in ledger.entries.values {
            if blocked.contains(before.creator) && before.status != .joined {
                draft.retire(before)
                continue
            }
            if before.creator == owner {
                for peer in before.pending.keys where blocked.contains(peer) {
                    try draft.remove(draft.entry(before.id),peer,notify:true)
                }
            }
            var group = try draft.entry(before.id)
            let paused = group.paused(blocked)
            if paused { draft.cancel(&group,kinds:[.direct,.moderate]) }
            let discarded = group.waiting.filter { paused || blocked.contains($0.sender) }
            for row in discarded.sorted(by:{ $0.sequence < $1.sequence }) {
                if let current = group.seen[row.sender], current.ticket != row.admission { continue }
                try? group.mark(row)
            }
            group.waiting.removeAll { paused || blocked.contains($0.sender) }
            draft.entries[group.id] = group
        }
        try commit(draft)
    }

    @discardableResult mutating func create(title: String, peers: [String]) throws -> String {
        try ledger.checkAudience(peers)
        let name = try Self.title(title)
        let id = UUID().uuidString.lowercased()
        var group = VxRosterEntry(id:id,creator:owner,title:name,ticket:2,status:.joined)
        for peer in peers { group.pending[peer] = 2 }
        var draft = ledger
        draft.entries[id] = group
        draft.enqueue(group,.invite,group.pending)
        try commit(draft,content:true)
        return id
    }

    mutating func accept(_ id: String) throws {
        var group = try ledger.entry(id)
        guard group.status == .invited, group.creator != owner, !group.paused(ledger.blocked)
        else { throw VxFailure.access }
        group.status = .joining
        var draft = ledger
        draft.entries[id] = group
        draft.enqueue(group,.accept,[group.creator:group.ticket])
        try commit(draft)
    }

    mutating func invite(_ id: String, peer: String) throws {
        var group = try ledger.creatorEntry(id)
        guard !group.keyConflict, group.members[peer] == nil, group.pending[peer] == nil,
              group.ticket < Int64.max - 1 else { throw VxFailure.changed }
        try ledger.checkAudience(group.members.keys.filter { $0 != owner } + Array(group.pending.keys) + [peer])
        group.ticket += 1
        group.pending[peer] = group.ticket
        var draft = ledger
        draft.entries[id] = group
        draft.enqueue(group,.invite,[peer:group.ticket])
        try commit(draft)
    }

    mutating func leave(_ id: String) throws {
        let group = try ledger.entry(id)
        var draft = ledger
        draft.retire(group)
        if owner == group.creator {
            var peers = group.members
            peers.removeValue(forKey:owner)
            peers.merge(group.pending,uniquingKeysWith:{ first,_ in first })
            draft.enqueue(group,.revoke,peers)
        } else { draft.enqueue(group,.leave,[group.creator:group.ticket]) }
        try commit(draft)
    }

    mutating func retryRoster(_ id: String) throws {
        var group = try ledger.creatorEntry(id)
        guard !group.awaiting.isEmpty, !group.paused(ledger.blocked), group.attempt < Int64.max - 1
        else { throw VxFailure.changed }
        group.attempt += 1
        var draft = ledger
        draft.entries[id] = group
        draft.announce(group)
        try commit(draft)
    }

    mutating func admin(_ id: String, peer: String, value: Bool) throws {
        var group = try ledger.creatorEntry(id)
        guard peer != owner, group.members[peer] != nil, !group.readOnly.contains(peer), !group.paused(ledger.blocked)
        else { throw VxFailure.access }
        guard group.admins.contains(peer) != value else { return }
        if value { group.admins.insert(peer) } else { group.admins.remove(peer) }
        var draft = ledger
        try draft.change(group)
        try commit(draft)
    }

    mutating func readOnly(_ id: String, peer: String, value: Bool) throws {
        let group = try ledger.entry(id)
        guard group.admins.contains(owner), !group.admins.contains(peer), group.members[peer] != nil,
              !group.paused(ledger.blocked) else { throw VxFailure.access }
        guard group.readOnly.contains(peer) != value else { return }
        var draft = ledger
        try draft.moderate(group,peer:peer,action:value ? "restrict" : "allow")
        try commit(draft)
    }

    mutating func remove(_ id: String, peer: String) throws {
        let group = try ledger.entry(id)
        var draft = ledger
        if group.creator == owner { try draft.remove(group,peer,notify:true) }
        else { try draft.moderate(group,peer:peer,action:"remove") }
        try commit(draft)
    }

    @discardableResult mutating func checkKeys(_ id: String, revision: Int64, keys: [String:String],
                                               now: Int64 = vxNow()) throws -> VxRosterKeyCheck {
        var group = try ledger.entry(id)
        guard revision == group.revision, now > 0 else { throw VxFailure.changed }
        if group.paused(ledger.blocked) { return VxRosterKeyCheck(different:group.keyConflict) }
        let result = try group.compare(owner:owner,local:group.claim(keys),now:now)
        if result.different && !group.keyConflict {
            group.keyConflict = true
            var draft = ledger
            draft.cancel(&group,kinds:[.direct])
            draft.entries[id] = group
            try commit(draft)
        }
        return result
    }

    mutating func post(_ id: String, content: Data, now: Int64 = vxNow(), expires: Int64,
                       keys: [String:String] = [:], requiresHardened: Bool = false) throws {
        var draft = ledger
        draft.prune(now)
        var group = try draft.entry(id)
        guard now > 0, group.status == .joined, group.members.count >= 2, let ticket = group.members[owner],
              !group.readOnly.contains(owner), !group.paused(ledger.blocked), !group.keyConflict,
              group.sequence < Int64.max - 1 else { throw VxFailure.access }
        let claim = try group.claim(keys)
        guard !group.compare(owner:owner,local:claim,now:now).different else { throw VxFailure.changed }
        let body = try Self.encode(vxObject(content,limit:12_288),limit:12_288)
        group.sequence += 1
        let post = VxRosterPost(id:UUID().uuidString.lowercased(),sender:owner,content:body,at:now,
                                expires:expires,sequence:group.sequence,revision:group.revision,
                                admission:ticket,claim:claim,confirmed:false)
        try post.validate(server:ledger.server)
        try post.checkScope(group)
        if let info = post.interaction {
            guard let target = group.messages.first(where:{ $0.id == info.target && $0.sender == info.author }),
                  target.canRespond, group.members[target.sender] != nil, target.expires > now,
                  info.reaction == nil || expires == target.expires else { throw VxFailure.changed }
        }
        group.messages.append(post)
        draft.entries[id] = group
        draft.enqueue(group,.direct,group.members.filter { $0.key != owner },post:post.id,
                      requiresHardened:requiresHardened)
        try commit(draft,content:true)
    }

    // Only the authenticated one-to-one sender supplied by the ratchet is
    // authoritative. Never render a refused frame as an ordinary chat message.
    @discardableResult mutating func receive(sender: String, content: Data, now: Int64 = vxNow()) throws -> Bool {
        guard now > 0, sender != owner, Self.user(sender,server:ledger.server) else { return false }
        var draft = ledger
        let kind: VxRosterCommand
        do {
            draft.prune(now)
            let frame = try VxRosterFrame(content,now:now)
            kind = frame.kind
            try draft.apply(frame,sender:sender,now:now)
        } catch { return false }
        try commit(draft,content:kind == .direct || kind == .invite)
        return true
    }

    func nextOutgoing(now: Int64 = vxNow()) throws -> [VxRosterDelivery] {
        guard now > 0 else { throw VxFailure.invalid }
        var pending = [VxRosterDelivery](), included = Set<String>()
        for batch in ledger.queue where ledger.live(batch,now:now) {
            for peer in batch.to.keys.sorted() where !ledger.blocked.contains(peer) && included.insert(peer).inserted {
                pending.append(try ledger.delivery(batch,to:peer))
            }
        }
        return pending
    }

    func pendingCount(now: Int64 = vxNow()) -> Int {
        ledger.queue.reduce(0) { count,batch in
            count + (ledger.live(batch,now:now) ? batch.to.keys.filter { !ledger.blocked.contains($0) }.count : 0)
        }
    }

    func current(_ delivery: VxRosterDelivery, now: Int64 = vxNow()) -> Bool {
        guard now > 0, !ledger.blocked.contains(delivery.peer),
              let batch = ledger.queue.first(where:{ $0.to[delivery.peer] != nil && delivery.id.hasPrefix($0.id+".") }),
              ledger.live(batch,now:now), let current = try? ledger.delivery(batch,to:delivery.peer)
        else { return false }
        return current == delivery
    }

    @discardableResult mutating func delivered(_ delivery: VxRosterDelivery, now: Int64 = vxNow()) throws -> Bool {
        try delivered([delivery],now:now)
    }

    @discardableResult mutating func delivered(_ deliveries: [VxRosterDelivery], now: Int64 = vxNow()) throws -> Bool {
        var draft = ledger
        var changed = false
        for delivery in deliveries where current(delivery,now:now) {
            guard let index = draft.queue.firstIndex(where:{ delivery.id.hasPrefix($0.id+".") }),
                  draft.queue[index].to.removeValue(forKey:delivery.peer) != nil else { continue }
            changed = true
            let batch = draft.queue[index]
            if batch.kind == .direct {
                var group = try draft.entry(batch.group)
                guard let row = group.messages.firstIndex(where:{ $0.id == batch.post }) else { throw VxFailure.storage }
                // A caller may join after one verified submission. Every
                // remaining invite copy is still fixed to this exact audience.
                if batch.to.isEmpty || PrivateCallInvite.parse(group.messages[row].content) != nil {
                    group.messages[row].confirmed = true
                    draft.entries[group.id] = group
                }
            }
        }
        if changed {
            draft.queue.removeAll { $0.to.isEmpty }
            try commit(draft)
        }
        return changed
    }
}
