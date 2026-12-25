// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

// Retain replay state beyond the lifetime of individual posts. Membership
// tickets bind each sender's independent 64-message reordering window.
struct VxRosterWindow: Codable, Equatable {
    let ticket: Int64
    var high: Int64 = 0
    var bits: Int64 = 0

    mutating func add(_ number: Int64) throws {
        guard number > 0 else { throw VxFailure.invalid }
        if number > high {
            let distance = number - high
            bits = (distance >= 64 ? 0 : bits << distance) | 1
            high = number
        } else {
            let distance = high - number
            guard distance < 64, bits & (1 << distance) == 0 else { throw VxFailure.invalid }
            bits |= 1 << distance
        }
    }
}

struct VxRosterEntry: Equatable, Codable {
    let id, creator, title: String
    var status: VxRosterStatus
    var ticket: Int64
    var members = [String:Int64]()
    var pending = [String:Int64]()
    var readOnly = Set<String>()
    var admins = Set<String>()
    var awaiting = Set<String>()
    var revision: Int64 = 1
    var attempt: Int64 = 0
    var sequence: Int64 = 0
    var keyConflict = false
    var seen = [String:VxRosterWindow]()
    var messages = [VxRosterPost]()
    var waiting = [VxRosterPost]()

    init(id: String, creator: String, title: String, ticket: Int64, status: VxRosterStatus) {
        self.id = id
        self.creator = creator
        self.title = title
        self.ticket = ticket
        self.status = status
        members[creator] = 1
        admins.insert(creator)
    }

    func paused(_ blocked: Set<String>) -> Bool { !blocked.isDisjoint(with:members.keys) }

    func view(blocked: Set<String>, unsent: Set<String>, now: Int64) -> VxRoster {
        let visible = paused(blocked) ? [] : messages.filter { $0.expires > now && !blocked.contains($0.sender) }
        let rows = visible.filter { $0.interaction?.reaction == nil }.sorted { $0.at < $1.at }
        var targets = [String:VxRosterPost]()
        for row in rows where row.canRespond { targets[row.id] = row }
        var reactions = [String:[String:String]]()
        for row in visible.sorted(by:{ $0.sequence < $1.sequence }) where !row.uncertain {
            guard let info = row.interaction, let emoji = info.reaction,
                  let target = targets[info.target], target.sender == info.author, target.expires == row.expires
            else { continue }
            reactions[target.id,default:[:]][row.sender] = emoji.isEmpty ? nil : emoji
        }
        let projected = rows.map { row -> VxRosterMessage in
            var quote: String?
            if let ref = row.interaction, let original = targets[ref.target], original.id != row.id,
               original.sender == ref.author { quote = original.id }
            return VxRosterMessage(id:row.id,sender:row.sender,content:row.content,at:row.at,expires:row.expires,
                                   sequence:row.sequence,confirmed:row.confirmed,uncertain:row.uncertain,
                                   quote:quote,reactions:reactions[row.id] ?? [:])
        }
        return VxRoster(id:id,creator:creator,title:title,members:members.keys.sorted(),pending:pending.keys.sorted(),
                        readOnly:readOnly,admins:admins,awaiting:awaiting,unsent:unsent,status:status,
                        revision:revision,paused:paused(blocked),keyConflict:keyConflict,messages:projected)
    }

    func memberList() -> [String] {
        members.keys.sorted().map { id in
            let prefix = admins.contains(id) ? "a" : (readOnly.contains(id) ? "r" : "w")
            return prefix + id.prefix(while:{ $0 != ":" })
        }
    }

    // Input keys must come only from the verified current Matrix identities.
    // A peer observation can stop a send, but cannot establish trust.
    func claim(_ keys: [String:String]) throws -> VxRosterClaim? {
        guard status == .joined, members.count >= 3, Set(keys.keys) == Set(members.keys) else { return nil }
        var entries: [Any] = [VxRosterClaim.field,id,creator,String(revision)]
        var known = Set<Data>()
        for user in members.keys.sorted() {
            guard let key = keys[user], (43...44).contains(key.utf8.count),
                  let raw = try? VxDirectory.keyBytes(key), known.insert(raw).inserted else { throw VxFailure.changed }
            // Android hashes exactly the SDK master key string. Decode it only
            // to validate the representation and detect duplicate identities.
            let ref = vxDigest(key).dropLast()
            entries.append(contentsOf:[user,String(ref),readOnly.contains(user),admins.contains(user)] as [Any])
        }
        let bytes = try JSONSerialization.data(withJSONObject:entries)
        return VxRosterClaim(revision:revision,digest:vxDigest(String(decoding:bytes,as:UTF8.self)))
    }

    func compare(owner: String, local: VxRosterClaim?, now: Int64) -> VxRosterKeyCheck {
        guard status == .joined, members.count >= 3 else { return VxRosterKeyCheck() }
        if keyConflict { return VxRosterKeyCheck(available:local != nil,different:true) }
        var authors = Set<String>(), digests = Set<String>()
        for post in messages where post.expires > now && post.confirmed && !post.uncertain && post.sender != owner {
            guard let claim = post.claim, claim.revision == revision, members[post.sender] == post.admission,
                  !readOnly.contains(post.sender) else { continue }
            if let local, local != claim { return VxRosterKeyCheck(available:true,different:true) }
            authors.insert(post.sender)
            digests.insert(claim.digest)
        }
        if local != nil { return VxRosterKeyCheck(available:true,matching:authors.count) }
        return VxRosterKeyCheck(different:authors.count > 1 && digests.count > 1)
    }

    mutating func mark(_ post: VxRosterPost) throws {
        var previous = seen[post.sender] ?? VxRosterWindow(ticket:post.admission)
        guard previous.ticket == post.admission else { throw VxFailure.changed }
        try previous.add(post.sequence)
        seen[post.sender] = previous
    }

    mutating func ingest(_ post: VxRosterPost, owner: String, blocked: Set<String>) throws {
        guard status == .joined, post.sender != owner, !messages.contains(where:{ $0.id == post.id })
        else { throw VxFailure.invalid }
        try post.checkScope(self)
        try mark(post)
        if !paused(blocked) { messages.append(post) }
    }
}

enum VxRosterCommand: String, Codable {
    case invite, accept, leave, revoke, state, sync, direct, moderate
    var count: Int {
        switch self {
        case .invite: return 8
        case .accept,.leave,.revoke: return 7
        case .state: return 11
        case .sync: return 9
        case .direct,.moderate: return 10
        }
    }
}

// One body per queued post. A delivery is rendered for the exact destination
// and ticket only after confirming it still belongs to this roster.
struct VxRosterBatch: Equatable, Codable {
    var id = UUID().uuidString.lowercased()
    let group, creator: String
    let kind: VxRosterCommand
    var to: [String:Int64]
    let post, action, subject: String?
    // Local delivery restriction only. Never include it in the wire packet.
    var requiresHardened: Bool?
}

struct VxRosterLedger: Equatable, Codable {
    var version = 3
    let owner: String
    var blocked = Set<String>()
    var entries = [String:VxRosterEntry]()
    var retired = [String:Int64]()
    var queue = [VxRosterBatch]()
    var server: String { VxRosterBook.host(owner) }

    func entry(_ id: String) throws -> VxRosterEntry {
        guard let group = entries[id] else { throw VxFailure.changed }
        return group
    }

    func creatorEntry(_ id: String) throws -> VxRosterEntry {
        let group = try entry(id)
        guard group.creator == owner, group.status == .joined else { throw VxFailure.access }
        return group
    }

    func checkAudience(_ peers: [String]) throws {
        guard (1..<100).contains(peers.count), Set(peers).count == peers.count,
              peers.allSatisfy({ $0 != owner && !blocked.contains($0) && VxRosterBook.user($0,server:server) })
        else { throw VxFailure.invalid }
        let seats = (peers + [owner]).map { "w" + $0.prefix(while:{ $0 != ":" }) }
        _ = try VxRosterBook.encode(seats,limit:24_576 - 3300)
    }

    mutating func enqueue(_ group: VxRosterEntry, _ kind: VxRosterCommand, _ to: [String:Int64],
                          post: String? = nil, action: String? = nil, subject: String? = nil,
                          requiresHardened: Bool = false) {
        guard !to.isEmpty else { return }
        let batch = VxRosterBatch(group:group.id,creator:group.creator,kind:kind,to:to,post:post,action:action,subject:subject,
                                  requiresHardened:requiresHardened ? true : nil)
        if kind == .state || kind == .sync { queue.insert(batch,at:0) }
        else { queue.append(batch) }
    }

    mutating func forget(_ group: VxRosterEntry, _ peer: String, kind: VxRosterCommand? = nil) {
        for index in queue.indices where queue[index].group == group.id && queue[index].creator == group.creator &&
            (kind == nil || queue[index].kind == kind) {
            queue[index].to.removeValue(forKey:peer)
        }
        queue.removeAll { $0.to.isEmpty }
    }

    mutating func retire(_ group: VxRosterEntry) {
        entries.removeValue(forKey:group.id)
        queue.removeAll { $0.group == group.id && $0.creator == group.creator }
        let key = group.creator + "/" + group.id
        retired[key] = max(retired[key] ?? 0,group.ticket)
    }

    mutating func announce(_ group: VxRosterEntry) {
        queue.removeAll { $0.group == group.id && $0.kind == .state }
        enqueue(group,.state,group.members.filter { group.awaiting.contains($0.key) })
    }

    mutating func cancel(_ group: inout VxRosterEntry, kinds: Set<VxRosterCommand>) {
        queue.removeAll { $0.group == group.id && kinds.contains($0.kind) }
        for index in group.messages.indices where !group.messages[index].confirmed {
            group.messages[index].uncertain = true
        }
    }

    mutating func change(_ group: VxRosterEntry) throws {
        guard group.creator == owner, group.revision < Int64.max - 1 else { throw VxFailure.changed }
        var revised = group
        revised.revision += 1
        revised.keyConflict = false
        revised.attempt = 1
        revised.awaiting = Set(group.members.keys).subtracting([owner])
        cancel(&revised,kinds:[.state,.direct,.moderate,.sync,.accept])
        entries[group.id] = revised
        announce(revised)
    }

    mutating func remove(_ group: VxRosterEntry, _ peer: String, notify: Bool) throws {
        guard group.creator == owner, peer != owner, let ticket = group.members[peer] ?? group.pending[peer]
        else { throw VxFailure.access }
        forget(group,peer)
        var revised = group
        if revised.members.removeValue(forKey:peer) != nil {
            revised.readOnly.remove(peer)
            revised.admins.remove(peer)
            revised.seen.removeValue(forKey:peer)
            try change(revised)
        } else {
            revised.pending.removeValue(forKey:peer)
            entries[group.id] = revised
        }
        if notify { enqueue(group,.revoke,[peer:ticket]) }
    }

    mutating func moderate(_ group: VxRosterEntry, peer: String, action: String) throws {
        guard group.status == .joined, group.admins.contains(owner), !group.admins.contains(peer),
              group.members[peer] != nil, !group.paused(blocked),
              ["remove","restrict","allow"].contains(action),
              action == "remove" || group.readOnly.contains(peer) != (action == "restrict")
        else { throw VxFailure.access }
        if group.creator != owner {
            guard !queue.contains(where:{ $0.group == group.id && $0.kind == .moderate }) else { throw VxFailure.busy }
            enqueue(group,.moderate,[group.creator:group.ticket],action:action,subject:peer)
        } else if action == "remove" {
            try remove(group,peer,notify:true)
        } else {
            var revised = group
            if action == "restrict" { revised.readOnly.insert(peer) }
            else { revised.readOnly.remove(peer) }
            try change(revised)
        }
    }

    mutating func prune(_ now: Int64) {
        for (id,var group) in entries {
            let gone = Set(group.messages.lazy.filter { $0.expires <= now }.map(\.id))
            if !gone.isEmpty {
                group.messages.removeAll { gone.contains($0.id) }
                queue.removeAll { $0.group == id && gone.contains($0.post ?? "") }
            }
            group.waiting.removeAll { $0.expires <= now }
            entries[id] = group
        }
    }

    // Capacity pressure may trim settled history only. Never drop a tombstone,
    // a removal, a waiting revision or an outstanding copy to admit a new post.
    @discardableResult mutating func trim(force: Bool) -> Bool {
        var changed = false
        for (id,var group) in entries {
            let limit = force ? group.messages.count * 3 / 4 : 250
            guard group.messages.count > limit else { continue }
            let queued = Set(queue.filter { $0.group == id }.compactMap(\.post))
            let old = Set(group.messages.dropLast().filter { !queued.contains($0.id) && ($0.confirmed || $0.uncertain) }
                .prefix(group.messages.count-limit).map(\.id))
            guard !old.isEmpty else { continue }
            group.messages.removeAll { old.contains($0.id) }
            entries[id] = group
            changed = true
        }
        return changed
    }
}

extension VxRosterLedger {
    // Reject inconsistent snapshots instead of partially restoring an audience.
    // The account storage layer additionally binds these bytes to its session.
    func validate() throws {
        guard version == 3, VxRosterBook.user(owner), !blocked.contains(owner),
              try JSONEncoder().encode(self).count <= 940_000 else { throw VxFailure.storage }
        for (key,ticket) in retired {
            guard let slash = key.lastIndex(of:"/"), VxRosterBook.user(String(key[..<slash]),server:server),
                  VxRosterBook.nonce(String(key[key.index(after:slash)...])), ticket > 1, ticket < .max
            else { throw VxFailure.storage }
        }
        for (id,entry) in entries {
            let members = Set(entry.members.keys), pending = Set(entry.pending.keys)
            guard id == entry.id, VxRosterBook.nonce(id), try VxRosterBook.title(entry.title) == entry.title,
                  entry.members[entry.creator] == 1, entry.admins.contains(entry.creator),
                  entry.admins.isSubset(of:members), entry.readOnly.isSubset(of:members),
                  entry.readOnly.isDisjoint(with:entry.admins), members.isDisjoint(with:pending),
                  !pending.contains(owner), members.count + pending.count <= 100,
                  members.union(pending).allSatisfy({ VxRosterBook.user($0,server:server) }),
                  entry.members.allSatisfy({ $0.value > 0 && $0.value < .max && ($0.key == entry.creator) == ($0.value == 1) }),
                  entry.pending.values.allSatisfy({ $0 > 1 && $0 <= entry.ticket }),
                  entry.ticket > 1, entry.ticket < .max, entry.ticket > (retired[entry.creator+"/"+id] ?? 0),
                  entry.sequence >= 0, entry.sequence < .max, entry.revision > 0, entry.revision < .max,
                  entry.attempt >= 0, entry.attempt < .max,
                  entry.awaiting.isSubset(of:members), !entry.awaiting.contains(owner),
                  entry.messages.count <= 250, entry.waiting.count <= 250,
                  Set(entry.messages.map(\.id)).count == entry.messages.count,
                  Set(entry.waiting.map(\.id)).count == entry.waiting.count
            else { throw VxFailure.storage }
            if entry.creator == owner {
                guard entry.status == .joined, entry.waiting.isEmpty,
                      entry.members.values.allSatisfy({ $0 <= entry.ticket }) else { throw VxFailure.storage }
            } else {
                guard pending.isEmpty, entry.awaiting.isEmpty else { throw VxFailure.storage }
                if entry.status == .joined {
                    guard entry.members[owner] == entry.ticket, entry.revision > 1, entry.attempt > 0
                    else { throw VxFailure.storage }
                } else {
                    guard members == [entry.creator], entry.revision == 1, entry.messages.isEmpty,
                          entry.sequence == 0, entry.status == .joining || entry.waiting.isEmpty
                    else { throw VxFailure.storage }
                }
            }
            for (user,window) in entry.seen {
                guard user != owner, VxRosterBook.user(user,server:server), window.high > 0, window.high < .max,
                      window.bits & 1 != 0, window.ticket > 0, window.ticket < .max else { throw VxFailure.storage }
            }
            for row in entry.messages {
                try row.validate(server:server)
                guard row.revision <= entry.revision, row.sender != owner || row.sequence <= entry.sequence,
                      row.sender == owner || (row.confirmed && !row.uncertain) else { throw VxFailure.storage }
                if row.revision == entry.revision { try row.checkScope(entry) }
            }
            for row in entry.waiting {
                try row.validate(server:server)
                guard row.sender != owner, row.revision > entry.revision, row.confirmed, !row.uncertain
                else { throw VxFailure.storage }
            }
        }
        guard Set(queue.map(\.id)).count == queue.count else { throw VxFailure.storage }
        for batch in queue {
            guard VxRosterBook.nonce(batch.id), VxRosterBook.nonce(batch.group),
                  VxRosterBook.user(batch.creator,server:server), (1..<100).contains(batch.to.count),
                  (batch.kind == .direct) == (batch.post != nil),
                  batch.requiresHardened == nil || batch.kind == .direct,
                  (batch.kind == .moderate) == (batch.action != nil && batch.subject != nil)
            else { throw VxFailure.storage }
            let group = entries[batch.group]
            if batch.kind != .leave && batch.kind != .revoke {
                guard group?.creator == batch.creator else { throw VxFailure.storage }
            }
            // Check every destination without rebuilding up to 99 copies of
            // the same protected post on each unlock.
            for (peer,ticket) in batch.to {
                guard peer != owner, ticket > 0, ticket < .max else { throw VxFailure.storage }
                switch batch.kind {
                case .invite: guard group?.pending[peer] == ticket else { throw VxFailure.storage }
                case .state:
                    guard group?.members[peer] == ticket, group?.awaiting.contains(peer) == true
                    else { throw VxFailure.storage }
                case .direct: guard group?.members[peer] == ticket else { throw VxFailure.storage }
                case .revoke:
                    guard ticket > 1, VxRosterBook.user(peer,server:server) else { throw VxFailure.storage }
                case .leave,.sync,.moderate,.accept:
                    guard peer == batch.creator else { throw VxFailure.storage }
                }
            }
            guard let peer = batch.to.keys.max(by:{ $0.utf8.count < $1.utf8.count }) else { throw VxFailure.storage }
            _ = try delivery(batch,to:peer)
        }
    }
}
