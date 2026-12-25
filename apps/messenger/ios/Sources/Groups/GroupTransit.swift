// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

// These fields stay in the encrypted direct record. A fresh, independent
// reference is generated for each peer even for a single group post.
struct VxGroupFlight: Codable, Equatable {
    let id, peer, fingerprint: String
    let until: Int64

    static func fingerprint(_ content: Data) throws -> String {
        let object = try vxObject(content,limit:24_576)
        // Wrap before canonicalisation to keep every field within the digest.
        let bytes = try VxDirectory.signedBytes(["packet":object])
        return vxDigest(bytes.base64EncodedString())
    }

    func matches(_ delivery: VxRosterDelivery) throws -> Bool {
        guard delivery.peer == peer, delivery.id == id else { return false }
        return try Self.fingerprint(delivery.content) == fingerprint
    }
}

extension VxConversation {
    mutating func receivedLine(_ row: VxLine, now: Int64) throws {
        guard !row.own, row.expires > now else { return }
        if VxRosterBook.recognizes(row.body) {
            guard try VxRosterBook.expiry(row.body,now:row.at) == row.expires else { throw VxFailure.invalid }
            guard groupInbox?.contains(where: { $0.id == row.id }) != true else { return }
            guard (groupInbox?.count ?? 0) < 160 else { throw VxFailure.storage }
            if groupInbox == nil { groupInbox = [] }
            groupInbox?.append(row)
        } else { insert(row,now:now) }
    }

    mutating func consumeGroupInbox(into book: inout VxRosterBook, now: Int64) throws {
        guard verified, pair.owner == book.owner, box.ready(), !pair.peer.isEmpty else { throw VxFailure.changed }
        var draft = book
        for row in groupInbox ?? [] where !row.own && row.expires > now {
            _ = try draft.receive(sender:pair.peer,content:row.body,now:now)
        }
        book = draft
        groupInbox = nil
    }

    mutating func prepareGroup(_ delivery: VxRosterDelivery, book: VxRosterBook,
                               checkpoint: String, now: Int64) throws -> VxDeposit {
        guard verified, pair.owner == book.owner, delivery.peer == pair.peer,
              book.current(delivery,now:now), groupInbox?.isEmpty != false,
              pendingAck == nil, moreMail != true, pendingLine == nil, ratchet.pending == nil,
              box.ready(), VxRosterBook.recognizes(delivery.content) else { throw VxFailure.changed }
        if let flight = groupFlight {
            guard try flight.matches(delivery), let old = box.pending(now:now), old.validUntil == flight.until
            else { throw VxFailure.changed }
            return old
        }
        let digest = try VxGroupFlight.fingerprint(delivery.content)
        let item = try box.prepare(delivery.content,checkpoint:checkpoint,reference:VxMailbox.reference(),ratchet:&ratchet,now:now)
        groupFlight = VxGroupFlight(id:delivery.id,peer:delivery.peer,fingerprint:digest,until:item.validUntil)
        return item
    }

    mutating func retireGroupFlight(queued: [VxRosterDelivery], now: Int64) throws {
        guard let flight = groupFlight else { return }
        guard pendingLine == nil else { throw VxFailure.storage }
        if flight.until > now, let current = queued.first(where:{ $0.peer == pair.peer && $0.id == flight.id }) {
            guard try flight.matches(current) else { throw VxFailure.changed }
            return
        }
        box.clearPending()
        groupFlight = nil
    }
}
