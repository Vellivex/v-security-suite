// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation

struct VxDeposit: Codable, Equatable, CustomStringConvertible {
    let id, reference, eventID, checkpoint, roster: String
    let at, expires: Int64
    let body: Data
    var description: String { "VxDeposit(redacted)" }
    var validUntil: Int64 { min(expires, at > .max - VxSealedRoute.lifetime ? .max : at + VxSealedRoute.lifetime) }
}

struct VxSealedMessage: CustomStringConvertible {
    let id, reference, eventID, checkpoint: String
    let at, expires: Int64
    let content: Data
    var description: String { "VxSealedMessage(redacted)" }
}

struct VxReceipt: CustomStringConvertible {
    let ack: Data
    let more: Bool
    let messages: [VxSealedMessage]
    var description: String { "VxReceipt(redacted)" }
}

// One encrypted record per established pair, saved atomically with its ratchet.
// Persist setup before posting it, and persist the staged ciphertext before any
// anonymous deposit. Persist received messages and the new state before ACK.
struct VxMailbox: Codable, CustomStringConvertible {
    private typealias Route = VxSealedRoute
    private struct Local: Codable {
        let mailbox, read, access: String
        var serial: Int64 = 0
        var roster: String?
        var introducing: String?
        var nextRoster: String?
        var request: VXJSON { ["mailbox":mailbox, "read":read] }
    }
    private struct Destination: Codable {
        let mailbox, access, checkpoint, roster: String
        let generation, serial: Int64
    }
    private struct Seen: Codable {
        let id, digest, eventID: String
    }

    private var local: Local?
    private var target: Destination?
    private var generation: Int64 = 0
    private var invalidOffer = false
    private var revoking = false
    private var queued: VxDeposit?
    private var seen = [Seen]()
    private var priorEvents = [String]()
    private var binding: String?

    init() {}
    var description: String { "VxMailbox(redacted)" }

    static func reference() -> String { Route.random(.bits128) }
    var peerCheckpoint: String? { invalidOffer ? nil : target?.checkpoint }
    func localReady(roster: String = "") -> Bool { !revoking && local?.roster == roster }
    func ready(roster: String = "") -> Bool {
        localReady(roster: roster) && !invalidOffer && target?.roster == roster
    }

    mutating func provision() throws -> Data {
        guard !revoking else { throw VxFailure.busy }
        if local == nil {
            guard generation < Int64.max else { throw VxFailure.storage }
            let read = Route.random(.bits256), access = Route.random(.bits256)
            let name = try Route.mailbox(read)
            guard access != read, access != name, name != target?.mailbox else { throw VxFailure.invalid }
            local = Local(mailbox: name, read: read, access: access)
            generation += 1
        }
        guard let local else { throw VxFailure.storage }
        return try Route.request("provision", ["mailbox":local.mailbox, "read":local.read, "access":local.access])
    }

    // The peer receives only deposit authority, never the read capability.
    mutating func introduction(checkpoint: String, roster: String = "", reference: String) throws -> Data {
        guard !revoking, var box = local, box.serial < Int64.max else { throw VxFailure.waiting }
        try Route.nonblank(checkpoint)
        try Route.nonblank(reference, limit: 512)
        try Route.roster(roster)
        box.serial += 1
        let offer: VXJSON = ["generation":generation, "mailbox":box.mailbox, "access":box.access,
                            "checkpoint":checkpoint, "roster":roster, "serial":box.serial]
        let content = try vxData([Route.control:offer])
        box.introducing = reference
        box.nextRoster = roster
        local = box
        return content
    }

    mutating func posted(_ reference: String) {
        guard !revoking, var box = local, box.introducing == reference, let roster = box.nextRoster else { return }
        box.roster = roster
        box.nextRoster = nil
        box.introducing = nil
        local = box
    }

    // Called for authenticated ratchet controls only. Validate the returned
    // checkpoint before committing the candidate as ready in the app store.
    @discardableResult mutating func offered(_ content: Data) throws -> String {
        do {
            let wrapper = try vxObject(content, limit: 24_576)
            guard wrapper.count == 1, let fields = wrapper[Route.control] as? VXJSON,
                  fields.count == 6, let roster = fields["roster"] as? String else { throw VxFailure.invalid }
            try Route.roster(roster)
            let address = try vxText(fields, "mailbox")
            let access = try vxText(fields, "access")
            let checkpoint = try vxText(fields, "checkpoint", limit: 4096)
            let generation = try vxInt(fields["generation"])
            let serial = try vxInt(fields["serial"])
            try Route.nonblank(checkpoint)
            _ = try Data(sealed: address, size: 32...32)
            _ = try Data(sealed: access, size: 32...32)
            guard serial > 0, generation > 0, address != access, address != local?.mailbox else { throw VxFailure.invalid }
            if let old = target {
                if generation < old.generation { return old.checkpoint }
                if generation == old.generation {
                    guard old.mailbox == address, old.access == access else { throw VxFailure.changed }
                    if serial <= old.serial { return old.checkpoint }
                } else {
                    guard old.mailbox != address, old.access != access else { throw VxFailure.changed }
                    queued = nil
                }
            }
            invalidOffer = false
            target = Destination(mailbox: address, access: access, checkpoint: checkpoint, roster: roster,
                                 generation: generation, serial: serial)
            return checkpoint
        } catch {
            invalidOffer = true
            queued = nil
            throw error
        }
    }

    mutating func revoke() throws -> Data? {
        guard let local else { return nil }
        let data = try Route.request("revoke", local.request)
        revoking = true
        queued = nil
        return data
    }

    mutating func revoked() throws {
        guard revoking else { throw VxFailure.invalid }
        revoking = false
        local = nil
        seen.removeAll()
    }

    private func bound(_ ratchet: VxRatchet) throws -> String {
        guard let remote = ratchet.remote, ratchet.ready else { throw VxFailure.waiting }
        let pair = ratchet.pair
        let digest = try vxDigest(vxArray([pair.room, pair.owner, pair.peer, pair.tag, pair.mine, pair.other,
            ratchet.local.identity.base64EncodedString(), remote.identity.base64EncodedString()]))
        guard binding == nil || binding == digest else { throw VxFailure.changed }
        return digest
    }

    mutating func prepare(_ content: Data, checkpoint: String, reference: String, roster: String = "",
                          ratchet: inout VxRatchet, now: Int64 = vxNow()) throws -> VxDeposit {
        guard ready(roster: roster), let local, let target else { throw VxFailure.waiting }
        if let queued, queued.validUntil <= now { self.queued = nil }
        guard queued == nil && ratchet.pending == nil else { throw VxFailure.busy }
        let nextBinding = try bound(ratchet)
        let pair = ratchet.pair
        try Route.nonblank(checkpoint)
        try Route.roster(roster)
        let expires = try Route.expiry(content, at: now, owner: pair.owner)
        let id = Self.reference()
        let event = try Route.eventID(room: pair.room, sender: pair.owner, reference: reference)
        guard !priorEvents.contains(event) else { throw VxFailure.busy }
        let object: VXJSON = ["mode":Route.mode, "id":id, "at":now, "room":pair.room, "tag":pair.tag,
            "sender":pair.owner, "recipient":pair.peer, "from":local.mailbox, "to":target.mailbox,
            "content":try vxObject(content), "checkpoint":checkpoint, "reference":reference, "roster":roster]
        var candidate = ratchet
        let cipher = try VxSealedCipher.seal(vxData(object), now: now, ratchet: &candidate)
        let body = try Route.request("send", ["id":id, "mailbox":target.mailbox, "access":target.access, "data":cipher])
        let item = VxDeposit(id:id, reference:reference, eventID:event, checkpoint:checkpoint, roster:roster,
                             at:now, expires:expires, body:body)
        binding = nextBinding
        ratchet = candidate
        queued = item
        return item
    }

    func pending(now: Int64 = vxNow()) -> VxDeposit? {
        guard let queued, now > 0, now < queued.validUntil, queued.at - now <= Route.skew, ready(roster: queued.roster),
              let target, let fields = try? vxObject(queued.body),
              fields["mailbox"] as? String == target.mailbox, fields["access"] as? String == target.access,
              fields["id"] as? String == queued.id else { return nil }
        return queued
    }

    // An expired or superseded deposit is intentionally invisible to pending().
    // Clearing the local copy must remove its stored ciphertext as well.
    mutating func clearPending() { queued = nil }

    mutating func sent(_ id: String) throws {
        guard let queued, queued.id == id else { throw VxFailure.invalid }
        priorEvents.append(queued.eventID)
        if priorEvents.count > 128 { priorEvents.removeFirst(priorEvents.count - 128) }
        self.queued = nil
    }

    func poll(roster: String = "") throws -> Data? {
        guard ready(roster: roster), let local else { return nil }
        return try Route.request("poll", local.request)
    }

    private func open(id: String, data: String, roster: String, now: Int64,
                      ratchet: inout VxRatchet) throws -> VxSealedMessage {
        let pair = ratchet.pair
        let object = try VxSealedCipher.open(data, now: now, ratchet: &ratchet)
        let at = try vxInt(object["at"])
        guard object.count == 13, object["mode"] as? String == Route.mode, object["id"] as? String == id,
              object["room"] as? String == pair.room, object["tag"] as? String == pair.tag,
              object["sender"] as? String == pair.peer, object["recipient"] as? String == pair.owner,
              object["from"] as? String == target?.mailbox, object["to"] as? String == local?.mailbox,
              object["roster"] as? String == roster, at > 0, at <= now + Route.skew,
              now - at <= Route.lifetime + Route.skew, let body = object["content"] as? VXJSON
        else { throw VxFailure.changed }
        let checkpoint = try vxText(object, "checkpoint", limit: 4096)
        try Route.nonblank(checkpoint)
        let reference = try vxText(object, "reference", limit: 512)
        let event = try Route.eventID(room: pair.room, sender: pair.peer, reference: reference)
        let content = try vxData(body)
        let expires = try Route.expiry(content, at: at, owner: pair.owner)
        return VxSealedMessage(id:id, reference:reference, eventID:event, checkpoint:checkpoint,
                               at:at, expires:expires, content:content)
    }

    mutating func receive(_ response: Data, request: Data, roster: String = "", ratchet: inout VxRatchet,
                          now: Int64 = vxNow(), verify: (String) throws -> Void) throws -> VxReceipt? {
        guard now > 0, now <= Int64.max - Route.skew, ready(roster: roster), let local else { throw VxFailure.waiting }
        try Route.check("poll", body: request, authenticated: true)
        let requested = try vxObject(request)
        guard requested["mailbox"] as? String == local.mailbox, requested["read"] as? String == local.read
        else { throw VxFailure.changed }
        let result = try vxObject(response, limit: 140_000)
        guard result.count == 2, let more = result["more"] as? NSNumber, CFGetTypeID(more) == CFBooleanGetTypeID(),
              let entries = result["messages"] as? [VXJSON], entries.count <= 8 else { throw VxFailure.invalid }
        if entries.isEmpty { return nil }
        let nextBinding = try bound(ratchet)
        var ids = Set<String>()
        let items = try entries.map { entry -> (String, String) in
            let id = try vxText(entry, "id")
            _ = try Data(sealed: id, size: 16...16)
            guard entry.count == 2, ids.insert(id).inserted else { throw VxFailure.invalid }
            return (id, try vxText(entry, "data", limit: 87_382))
        }

        // Verify on a copy. A rejected checkpoint consumes no ratchet state.
        var accepted = [String](), records = seen, messages = [VxSealedMessage]()
        var staged = ratchet
        for (id, data) in items {
            let digest = vxDigest(data)
            if let old = records.first(where: { $0.id == id }) {
                if old.digest == digest { accepted.append(id) }
                continue
            }
            var candidate = staged
            guard let message = try? open(id:id, data:data, roster:roster, now:now, ratchet:&candidate) else { continue }
            try verify(message.checkpoint)
            if message.expires > now && !records.contains(where: { $0.eventID == message.eventID }) {
                messages.append(message)
            }
            staged = candidate
            records.append(Seen(id:id, digest:digest, eventID:message.eventID))
            accepted.append(id)
        }
        guard !accepted.isEmpty else { throw VxFailure.invalid }
        var ack = local.request
        ack["ids"] = accepted
        let body = try Route.request("ack", ack)
        binding = nextBinding
        seen = Array(records.suffix(128))
        ratchet = staged
        return VxReceipt(ack:body, more:more.boolValue, messages:messages)
    }
}
