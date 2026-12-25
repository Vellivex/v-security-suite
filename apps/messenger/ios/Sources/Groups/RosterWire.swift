// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

extension VxRosterBook {
    static func recognizes(_ content: Data) -> Bool {
        guard let object = try? vxObject(content) else { return false }
        return object[field] != nil
    }

    static func expiry(_ content: Data, now: Int64 = vxNow()) throws -> Int64 {
        try VxRosterFrame(content,now:now).expires
    }
}

private func positive(_ value: Any?) throws -> Int64 {
    let number = try vxInt(value)
    guard number > 0, number < Int64.max else { throw VxFailure.invalid }
    return number
}

struct VxRosterFrame {
    let kind: VxRosterCommand
    let packet: VXJSON
    let expires: Int64

    init(_ content: Data, now: Int64) throws {
        let object = try vxObject(content,limit:24_576)
        guard now > 0, object.count == 3, object["msgtype"] as? String == "m.text",
              object["body"] as? String == VxRosterBook.notice,
              let data = object[VxRosterBook.field] as? VXJSON, try vxInt(data["version"]) == 3,
              let kind = VxRosterCommand(rawValue:try vxText(data,"kind")), data.count == kind.count
        else { throw VxFailure.invalid }
        self.kind = kind
        packet = data
        if kind == .direct {
            guard let post = data["post"] as? VXJSON else { throw VxFailure.invalid }
            expires = try positive(post["expires"])
            guard expires > now, expires - now <= VxRosterBook.lifetime + 300_000 else { throw VxFailure.expired }
        } else { expires = .max }
    }

    func message(sender: String, server: String, now: Int64) throws -> VxRosterPost {
        guard kind == .direct, let post = packet["post"] as? VXJSON, post.count == 6,
              post["sender"] as? String == sender, var body = post["body"] as? VXJSON else { throw VxFailure.invalid }
        let revision = try positive(packet["revision"])
        let claim = try VxRosterClaim.extract(&body,revision:revision)
        let message = try VxRosterPost(id:vxText(post,"id",limit:36),sender:sender,
            content:VxRosterBook.encode(body,limit:12_288),at:positive(post["at"]),expires:expires,
            sequence:positive(post["sequence"]),revision:revision,admission:positive(packet["admission"]),claim:claim)
        guard message.at - now <= 300_000 else { throw VxFailure.invalid }
        try message.validate(server:server)
        return message
    }
}

extension VxRosterLedger {
    func live(_ batch: VxRosterBatch, now: Int64) -> Bool {
        if batch.kind == .revoke || batch.kind == .leave { return true }
        guard let group = entries[batch.group], group.creator == batch.creator, !group.paused(blocked) else { return false }
        if batch.kind != .direct { return true }
        guard !group.keyConflict, let row = group.messages.first(where:{ $0.id == batch.post }) else { return false }
        return row.sender == owner && !row.uncertain && row.revision == group.revision &&
            row.expires > now && row.at <= now && group.members[owner] == row.admission
    }

    func delivery(_ batch: VxRosterBatch, to peer: String) throws -> VxRosterDelivery {
        guard let ticket = batch.to[peer], ticket > 0, ticket < Int64.max, peer != owner,
              VxRosterBook.user(peer,server:server) else { throw VxFailure.storage }
        var packet: VXJSON = ["version":3,"kind":batch.kind.rawValue,"id":batch.group,
                             "creator":batch.creator,"from":owner,"to":peer,"ticket":ticket]
        switch batch.kind {
        case .invite:
            let group = try creatorEntry(batch.group)
            guard group.pending[peer] == ticket else { throw VxFailure.changed }
            packet["title"] = group.title
        case .state:
            let group = try creatorEntry(batch.group)
            guard group.awaiting.contains(peer), group.members[peer] == ticket else { throw VxFailure.changed }
            packet["revision"] = group.revision
            packet["attempt"] = group.attempt
            packet["members"] = group.memberList()
            packet["tickets"] = group.members.keys.sorted().compactMap { group.members[$0] }
        case .sync,.moderate,.accept:
            let group = try entry(batch.group)
            guard peer == group.creator, ticket == group.ticket else { throw VxFailure.changed }
            switch batch.kind {
            case .sync:
                guard group.status == .joined else { throw VxFailure.changed }
                packet["revision"] = group.revision
                packet["attempt"] = group.attempt
            case .moderate:
                guard let action = batch.action, let subject = batch.subject, group.admins.contains(owner),
                      !group.admins.contains(subject), group.members[subject] != nil,
                      ["remove","allow","restrict"].contains(action) else { throw VxFailure.access }
                packet["revision"] = group.revision
                packet["action"] = action
                packet["subject"] = subject
            default: guard group.status == .joining else { throw VxFailure.changed }
            }
        case .direct:
            let group = try entry(batch.group)
            guard group.status == .joined, group.members[peer] == ticket, !group.keyConflict,
                  let row = group.messages.first(where:{ $0.id == batch.post }), row.sender == owner, !row.uncertain
            else { throw VxFailure.changed }
            try row.checkScope(group)
            packet["revision"] = group.revision
            packet["admission"] = row.admission
            packet["post"] = try row.packet()
        case .leave: guard batch.creator == peer, ticket > 1 else { throw VxFailure.invalid }
        case .revoke: guard batch.creator == owner, ticket > 1 else { throw VxFailure.invalid }
        }
        let outer: VXJSON = ["msgtype":"m.text","body":VxRosterBook.notice,VxRosterBook.field:packet]
        let direct = batch.kind == .direct
        let authority = direct && owner != batch.creator && peer != batch.creator ? batch.creator : nil
        return VxRosterDelivery(id:batch.id+"."+vxDigest(peer),peer:peer,content:try VxRosterBook.encode(outer),
                                authority:authority,directGroup:direct ? batch.group : nil,
                                requiresHardened:batch.requiresHardened == true)
    }

    mutating func apply(_ frame: VxRosterFrame, sender: String, now: Int64) throws {
        let packet = frame.packet, kind = frame.kind
        let id = try vxText(packet,"id",limit:36), host = try vxText(packet,"creator",limit:255)
        let ticket = try positive(packet["ticket"])
        let local = host == owner
        guard packet["from"] as? String == sender, packet["to"] as? String == owner,
              VxRosterBook.nonce(id), VxRosterBook.user(host,server:server),
              !blocked.contains(sender) || [.leave,.revoke,.direct].contains(kind)
        else { throw VxFailure.invalid }
        if kind != .direct {
            let fromCreator = [VxRosterCommand.invite,.state,.revoke].contains(kind)
            guard ticket > 1, fromCreator ? host == sender : local else { throw VxFailure.invalid }
        }
        let current = entries[id], key = host+"/"+id
        guard current == nil || current?.creator == host else { throw VxFailure.changed }
        if kind == .invite {
            let title = try vxText(packet,"title")
            guard try VxRosterBook.title(title) == title, ticket > (retired[key] ?? 0), ticket > (current?.ticket ?? 0)
            else { throw VxFailure.changed }
            // Even if the old revocation is still in flight, a higher ticket
            // always needs fresh consent and cannot inherit any old posts.
            if let current { retire(current) }
            entries[id] = VxRosterEntry(id:id,creator:host,title:title,ticket:ticket,status:.invited)
            return
        }
        if kind == .revoke {
            guard ticket > (retired[key] ?? 0), ticket >= (current?.ticket ?? 0) else { throw VxFailure.changed }
            if let current { retire(current) }
            retired[key] = ticket
            return
        }
        guard var group = current else { throw VxFailure.changed }
        if kind == .direct {
            guard ticket == (local ? 1 : group.ticket) else { throw VxFailure.changed }
        } else if local {
            guard (group.members[sender] ?? group.pending[sender]) == ticket else { throw VxFailure.changed }
        } else if ticket != group.ticket { throw VxFailure.changed }
        switch kind {
        case .accept:
            guard group.pending[sender] == ticket, group.members.count < 100 else { throw VxFailure.changed }
            forget(group,sender)
            group.pending.removeValue(forKey:sender)
            group.members[sender] = ticket
            try change(group)
        case .leave:
            try remove(group,sender,notify:false)
        case .state:
            try install(packet,group:group)
        case .sync:
            guard group.awaiting.contains(sender), try positive(packet["revision"]) == group.revision,
                  try positive(packet["attempt"]) <= group.attempt else { throw VxFailure.changed }
            group.awaiting.remove(sender)
            entries[id] = group
            forget(group,sender,kind:.state)
        case .moderate:
            guard group.admins.contains(sender), !group.paused(blocked),
                  try positive(packet["revision"]) == group.revision else { throw VxFailure.access }
            try moderate(group,peer:vxText(packet,"subject"),action:vxText(packet,"action"))
        case .direct:
            let message = try frame.message(sender:sender,server:server,now:now)
            guard group.status != .invited, message.revision >= group.revision else { throw VxFailure.changed }
            if message.revision > group.revision {
                // Another member's direct channel can overtake the creator's
                // state. Only the exact matching authenticated revision releases it.
                guard !local, !group.paused(blocked), !blocked.contains(sender), group.waiting.count < 250,
                      !group.waiting.contains(where:{ $0.id == message.id ||
                          ($0.sender == sender && $0.sequence == message.sequence) })
                else { throw VxFailure.invalid }
                group.waiting.append(message)
            } else { try group.ingest(message,owner:owner,blocked:blocked) }
            entries[id] = group
        case .invite,.revoke: throw VxFailure.invalid
        }
        if (kind == .state || kind == .direct), var latest = entries[id],
           !latest.keyConflict, !latest.paused(blocked),
           latest.compare(owner:owner,local:nil,now:now).different {
            latest.keyConflict = true
            cancel(&latest,kinds:[.direct])
            entries[id] = latest
        }
    }

    mutating func install(_ packet: VXJSON, group: VxRosterEntry) throws {
        let revision = try positive(packet["revision"]), attempt = try positive(packet["attempt"])
        guard group.status != .invited, revision > group.revision ||
                (revision == group.revision && attempt > group.attempt),
              let seats = packet["members"] as? [String], (2...100).contains(seats.count),
              let tickets = packet["tickets"] as? [Any], seats.count == tickets.count
        else { throw VxFailure.changed }
        var members = [String:Int64](), admins = Set<String>(), readOnly = Set<String>(), previous = ""
        for (seat,number) in zip(seats,tickets) {
            guard let role = seat.first, "arw".contains(role), seat.dropFirst().first == "@", !seat.contains(":")
            else { throw VxFailure.invalid }
            let user = String(seat.dropFirst()) + ":" + server
            let ticket = try positive(number)
            guard VxRosterBook.user(user,server:server), user > previous, (user == group.creator) == (ticket == 1)
            else { throw VxFailure.invalid }
            members[user] = ticket
            previous = user
            if role == "a" { admins.insert(user) }
            if role == "r" { readOnly.insert(user) }
        }
        guard members[owner] == group.ticket, admins.contains(group.creator) else { throw VxFailure.changed }
        var updated = group
        updated.attempt = attempt
        if revision == group.revision {
            guard group.status == .joined, members == group.members, readOnly == group.readOnly, admins == group.admins
            else { throw VxFailure.changed }
            queue.removeAll { $0.group == group.id && $0.kind == .sync }
        } else {
            cancel(&updated,kinds:[.state,.direct,.moderate,.sync,.accept])
            updated.members = members
            updated.admins = admins
            updated.readOnly = readOnly
            updated.revision = revision
            updated.status = .joined
            updated.keyConflict = group.keyConflict && Set(members.keys) == Set(group.members.keys) &&
                readOnly == group.readOnly && admins == group.admins
            updated.seen = group.seen.filter { members[$0.key] == $0.value.ticket }
            updated.waiting = group.waiting.filter { $0.revision > revision }
            for row in group.waiting.sorted(by:{ $0.sequence < $1.sequence }) where row.revision == revision {
                // A stale or invalid queued event cannot block a valid roster.
                try? updated.ingest(row,owner:owner,blocked:blocked)
            }
        }
        entries[group.id] = updated
        enqueue(updated,.sync,[group.creator:group.ticket])
    }
}
