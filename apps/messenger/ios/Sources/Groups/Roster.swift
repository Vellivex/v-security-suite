// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum VxRosterStatus: String, Codable { case invited, joining, joined }

struct VxRoster: Identifiable, Equatable, CustomStringConvertible {
    let id, creator, title: String
    let members, pending: [String]
    let readOnly, admins, awaiting, unsent: Set<String>
    let status: VxRosterStatus
    let revision: Int64
    let paused, keyConflict: Bool
    let messages: [VxRosterMessage]
    var direct: Bool { true }
    var description: String { "Private group" }
    func canPost(_ actor: String) -> Bool {
        status == .joined && !paused && !keyConflict && members.count >= 2 &&
            members.contains(actor) && !readOnly.contains(actor)
    }
}

struct VxRosterMessage: Identifiable, Equatable, CustomStringConvertible {
    let id, sender: String
    let content: Data
    let at, expires, sequence: Int64
    let confirmed, uncertain: Bool
    let quote: String?
    var reactions = [String:String]()
    var description: String { "Private group message" }
    var text: String? {
        guard let value = try? vxObject(content), value["msgtype"] as? String == "m.text",
              value[PrivateCallInvite.field] == nil else { return nil }
        return value["body"] as? String
    }
    var canRespond: Bool { !uncertain && PrivateCallInvite.parse(content) == nil }
}

struct VxRosterDelivery: Identifiable, Equatable, CustomStringConvertible {
    // This local queue identifier must never be used as a transport identifier.
    let id, peer: String
    let content: Data
    let authority, directGroup: String?
    let requiresHardened: Bool
    var description: String { "Private group delivery" }
}

struct VxRosterKeyCheck: Equatable {
    var available = false
    var matching = 0
    var different = false

    // Only for keys rechecked against the signed directory, the local trust
    // record and the active direct sessions. Group claims exist from three
    // members onwards. A pair has one verified direct session instead.
    func permitsCall(members: [String], verified: [String:String]) -> Bool {
        guard !different, (2...100).contains(members.count), verified.count == members.count,
              Set(verified.keys) == Set(members), members.count == 2 || available else { return false }
        var seen = Set<Data>()
        for key in verified.values {
            guard let decoded = try? VxDirectory.keyBytes(key), seen.insert(decoded).inserted else { return false }
        }
        return true
    }
}

struct VxRosterClaim: Codable, Equatable {
    static let field = "com.vellivex.member_keys.v1"
    let revision: Int64
    let digest: String
    var json: VXJSON { ["rev":revision, "digest":digest] }

    static func extract(_ body: inout VXJSON, revision: Int64) throws -> Self? {
        guard let value = body.removeValue(forKey: field) else { return nil }
        guard let claim = value as? VXJSON, claim.count == 2, try vxInt(claim["rev"]) == revision
        else { throw VxFailure.invalid }
        let digest = try vxText(claim, "digest", limit: 44)
        _ = try vxDecode(digest, size:32)
        return Self(revision:revision,digest:digest)
    }
}

struct VxRosterInteraction: Equatable {
    static let field = "com.vellivex.private_interaction.v1"
    static let label = "Group reaction"
    let author, target: String
    let reaction: String?

    init(_ body: VXJSON, server: String) throws {
        guard body.count == 3, let ref = body[Self.field] as? VXJSON else { throw VxFailure.invalid }
        author = try vxText(ref,"author",limit:255)
        target = try vxText(ref,"id",limit:36)
        guard VxRosterBook.user(author, server:server), VxRosterBook.nonce(target) else { throw VxFailure.invalid }
        if let value = ref["reaction"] {
            guard ref.count == 3, body["body"] as? String == Self.label,
                  let emoji = value as? String, emoji.isEmpty || Self.valid(emoji) else { throw VxFailure.invalid }
            reaction = emoji
        } else {
            guard ref.count == 2 else { throw VxFailure.invalid }
            reaction = nil
        }
    }

    // The same bounded emoji grammar as Android's validChatReaction.
    static func valid(_ emoji: String) -> Bool {
        guard !emoji.isEmpty, emoji.utf16.count <= 48 else { return false }
        let points = emoji.unicodeScalars.map { Int($0.value) }
        let first = points[0], flags = 0x1f1e6...0x1f1ff, tones = 0x1f3fb...0x1f3ff
        if flags.contains(first) { return points.count == 2 && flags.contains(points[1]) }
        if (48...57).contains(first) || first == 35 || first == 42 {
            return (points.count == 2 || (points.count == 3 && points[1] == 0xfe0f)) && points.last == 0x20e3
        }
        if first == 0x1f3f4, (4...10).contains(points.count), points.last == 0xe007f {
            return points.dropFirst().dropLast().allSatisfy {
                (0xe0061...0xe007a).contains($0) || (0xe0030...0xe0039).contains($0)
            }
        }
        let other: Set<Int> = [0xa9,0xae,0x203c,0x2049,0x2122,0x2139,0x24c2,0x25aa,0x25ab,0x25b6,
                               0x25c0,0x25fb,0x25fc,0x25fd,0x25fe,0x2934,0x2935,0x3030,0x303d,0x3297,0x3299]
        var index = 0
        while index < points.count {
            let base = points[index]
            guard !flags.contains(base), !tones.contains(base) else { return false }
            switch base {
            case 0x1f000...0x1faff, 0x2600...0x27bf, 0x2300...0x23ff, 0x2190...0x21ff, 0x2b00...0x2bff: break
            default: guard other.contains(base) else { return false }
            }
            index += 1
            if index < points.count, points[index] == 0xfe0f { index += 1 }
            if index < points.count, tones.contains(points[index]) { index += 1 }
            if index == points.count { return true }
            guard points[index] == 0x200d else { return false }
            index += 1
        }
        return false
    }
}

extension VxRosterBook {
    static func text(_ body: String, replyTo: VxRosterMessage? = nil) throws -> Data {
        try VxSealedRoute.nonblank(body, limit:8192)
        var data: VXJSON = ["msgtype":"m.text","body":body]
        if let row = replyTo {
            guard row.canRespond else { throw VxFailure.invalid }
            data[VxRosterInteraction.field] = ["author":row.sender,"id":row.id]
        }
        return try vxData(data)
    }

    static func reaction(_ target: VxRosterMessage, emoji: String) throws -> Data {
        guard target.canRespond, emoji.isEmpty || VxRosterInteraction.valid(emoji) else { throw VxFailure.invalid }
        return try vxData(["msgtype":"m.text","body":VxRosterInteraction.label,
                           VxRosterInteraction.field:["author":target.sender,"id":target.id,"reaction":emoji]] as VXJSON)
    }

    static func user(_ id: String, server: String? = nil) -> Bool {
        guard (4...255).contains(id.utf8.count),
              id.range(of:#"\A@[a-zA-Z0-9_.=+/\-]+:[a-zA-Z0-9.:\[\]\-]+\z"#,options:.regularExpression) != nil
        else { return false }
        return server == nil || host(id) == server
    }

    static func host(_ id: String) -> String { String(id.drop(while:{ $0 != ":" }).dropFirst()) }

    static func nonce(_ id: String) -> Bool {
        guard id.utf8.count == 36, let uuid = UUID(uuidString:id),
              uuid.uuidString.lowercased() == id else { return false }
        return uuid.uuid.6 >> 4 == 4 && uuid.uuid.8 >> 6 == 2
    }

    static func title(_ raw: String) throws -> String {
        let name = raw.trimmingCharacters(in:.whitespacesAndNewlines)
        guard (1...60).contains(name.utf16.count), name != "com.vellivex.notes.v1", name != "Vellivex group",
              name.unicodeScalars.allSatisfy({ scalar in
                  switch scalar.value {
                  case 0...31, 127...159, 0x2028...0x202e, 0x2066...0x2069, 0x61c, 0x200e, 0x200f: return false
                  default: return true
                  }
              }) else { throw VxFailure.invalid }
        return name
    }

    // Serialise deterministically for equality checks across restarts. Default slash
    // escaping also imposes the same byte budget as Android's org.json writer.
    static func encode(_ object: Any, limit: Int = 24_576) throws -> Data {
        guard JSONSerialization.isValidJSONObject(object) else { throw VxFailure.invalid }
        let bytes = try JSONSerialization.data(withJSONObject:object,options:.sortedKeys)
        guard bytes.count <= limit else { throw VxFailure.size }
        return bytes
    }
}

struct VxRosterPost: Equatable, Codable {
    let id, sender: String
    let content: Data
    let at, expires, sequence, revision, admission: Int64
    let claim: VxRosterClaim?
    var confirmed = true
    var uncertain = false
    var interaction: VxRosterInteraction? {
        guard let body = try? vxObject(content), body[VxRosterInteraction.field] != nil else { return nil }
        return try? VxRosterInteraction(body,server:VxRosterBook.host(sender))
    }
    var canRespond: Bool {
        !uncertain && interaction?.reaction == nil && PrivateCallInvite.parse(content) == nil
    }

    func packet() throws -> VXJSON {
        var body = try vxObject(content, limit:12_288)
        if let claim { body[VxRosterClaim.field] = claim.json }
        return ["id":id, "sender":sender, "body":body, "at":at, "expires":expires, "sequence":sequence]
    }

    func validate(server: String) throws {
        guard VxRosterBook.nonce(id), VxRosterBook.user(sender,server:server),
              at > 0, expires > at, expires < .max, expires - at <= VxRosterBook.lifetime,
              sequence > 0, sequence < .max, revision > 0, revision < .max, admission > 0, admission < .max
        else { throw VxFailure.invalid }
        var body = try vxObject(content,limit:12_288)
        guard body[VxRosterClaim.field] == nil else { throw VxFailure.invalid }
        if let claim {
            guard claim.revision == revision else { throw VxFailure.invalid }
            _ = try vxDecode(claim.digest,size:32)
            body[VxRosterClaim.field] = claim.json
            _ = try VxRosterBook.encode(body,limit:12_288)
            body.removeValue(forKey:VxRosterClaim.field)
        }
        if body[PrivateCallInvite.field] != nil {
            guard let call = PrivateCallInvite.parse(content), call.expires == expires, call.current(now:at)
            else { throw VxFailure.invalid }
        } else if body["msgtype"] as? String == "m.text" {
            try VxSealedRoute.nonblank(vxText(body,"body",limit:8192),limit:8192)
            if body[VxRosterInteraction.field] != nil { _ = try VxRosterInteraction(body,server:server) }
            else if body.count != 2 { throw VxFailure.unsupported }
        } else {
            // Strict Matrix protected attachment descriptor. No inline data,
            // view-once envelopes, public media URLs or mixed timers.
            _ = try StudioAttachment.descriptor(content,server:server)
        }
    }

    func checkScope(_ group: VxRosterEntry) throws {
        guard revision == group.revision, group.members[sender] == admission,
              !group.readOnly.contains(sender) else { throw VxFailure.changed }
        if let call = PrivateCallInvite.parse(content) {
            guard try call.scope == PrivateCallInvite.scope(group:group.id,creator:group.creator,
                                                             members:group.members.keys.sorted(),revision:revision)
            else { throw VxFailure.changed }
        }
    }
}
