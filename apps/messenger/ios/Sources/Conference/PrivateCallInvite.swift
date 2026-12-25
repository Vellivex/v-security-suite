// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation

// Scope and proof ID stay inside encrypted messages. Only the independent
// random slot goes to the call service. Match Android's JSONArray escaping.
struct PrivateCallInvite: Equatable, CustomStringConvertible, CustomDebugStringConvertible {
    static let field = "com.vellivex.private_call"
    static let lifetime: Int64 = 3_600_000
    let slot, scope, proofID: String
    let expires: Int64
    let video: Bool
    var description: String { "PrivateCallInvite(redacted)" }
    var debugDescription: String { description }
    private var label: String { video ? "Video call invitation" : "Voice call invitation" }

    private static func url(_ raw: String) -> String {
        raw.replacingOccurrences(of:"+",with:"-").replacingOccurrences(of:"/",with:"_")
            .replacingOccurrences(of:"=",with:"")
    }

    static func random(_ size: Int) -> String {
        var source = SystemRandomNumberGenerator()
        return url(Data((0..<size).map { _ in UInt8.random(in:0...255,using:&source) }).base64EncodedString())
    }

    private static func digest(_ raw: String) -> Bool {
        guard raw.utf8.count == 43 else { return false }
        let encoded = raw.replacingOccurrences(of:"-",with:"+").replacingOccurrences(of:"_",with:"/") + "="
        return (try? vxDecode(encoded,size:32)) != nil && url(encoded) == raw
    }

    static func scope(group: String, creator: String, members: [String], revision: Int64) throws -> String {
        guard !group.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty,
              (2...100).contains(members.count), Set(members).count == members.count,
              members.contains(creator), members.allSatisfy(VxMatrixRules.local)
        else { throw VxFailure.invalid }
        let fields = ["Vellivex private conference 1",group,creator,String(revision)] + members.sorted()
        return try url(vxDigest(vxArray(fields)))
    }

    private init(slot: String, scope: String, video: Bool) throws {
        let parts = slot.components(separatedBy:".")
        guard parts.count == 3, parts[0] == "vpc1", parts[1].utf8.count == 13,
              let stamp = Int64(parts[1]), stamp >= 1_000_000_000_000, String(stamp) == parts[1],
              Self.digest(parts[2]), Self.digest(scope) else { throw VxFailure.invalid }
        self.slot = slot
        self.expires = stamp
        self.scope = scope
        self.video = video
        let encoded = try JSONSerialization.data(withJSONObject:["Private call",slot,scope,video] as [Any])
        proofID = vxDigest(String(decoding:encoded,as:UTF8.self))
    }

    static func make(scope: String, video: Bool, now: Int64 = vxNow()) throws -> Self {
        guard (1_000_000_000_000...(9_999_999_999_999-lifetime)).contains(now) else { throw VxFailure.invalid }
        return try Self(slot:"vpc1.\(now + lifetime)." + random(32),scope:scope,video:video)
    }

    static func parse(_ content: Data) -> Self? {
        guard let root = try? vxObject(content,limit:1024), root.count == 3, root["msgtype"] as? String == "m.text",
              let item = root[field] as? VXJSON, item.count == 4, (try? vxInt(item["v"])) == 1,
              let slot = item["slot"] as? String, let scope = item["scope"] as? String,
              let number = item["video"] as? NSNumber, CFGetTypeID(number) == CFBooleanGetTypeID(),
              let invite = try? Self(slot:slot,scope:scope,video:number.boolValue), root["body"] as? String == invite.label
        else { return nil }
        return invite
    }

    func content() throws -> Data {
        try vxData(["msgtype":"m.text","body":label,
                    Self.field:["v":1,"slot":slot,"scope":scope,"video":video] as VXJSON] as VXJSON)
    }

    func current(now: Int64 = vxNow()) -> Bool {
        now > 0 && now < expires && expires - now <= Self.lifetime + 60_000
    }

    func confirmed(_ group: VxRoster, owner: String, now: Int64 = vxNow()) -> VxRosterMessage? {
        guard current(now:now), group.status == .joined, group.members.contains(owner),
              !group.paused, !group.keyConflict,
              (try? Self.scope(group:group.id,creator:group.creator,members:group.members,revision:group.revision)) == scope
        else { return nil }
        let records = group.messages.filter { item in
            item.confirmed && !item.uncertain && item.expires > now &&
            group.members.contains(item.sender) && !group.readOnly.contains(item.sender) &&
            (expires - Self.lifetime - 60_000...now + 60_000).contains(item.at) && Self.parse(item.content) == self
        }
        return records.count == 1 ? records[0] : nil
    }

    func fits(_ group: VxRoster, owner: String, now: Int64 = vxNow()) -> Bool {
        confirmed(group,owner:owner,now:now) != nil
    }
}

struct PrivateCallReview {
    let group: VxRoster
    let invitation: PrivateCallInvite
    let owner: String
    let messageID: String
    let sender: String
    init(group: VxRoster, invite: PrivateCallInvite, owner: String, now: Int64 = vxNow()) throws {
        guard let message = invite.confirmed(group,owner:owner,now:now) else { throw VxFailure.changed }
        self.group = group
        self.owner = owner
        invitation = invite
        messageID = message.id
        sender = message.sender
    }
    func valid(_ latest: VxRoster?, now: Int64 = vxNow()) -> Bool {
        guard let latest, group.id == latest.id, latest.status == .joined, !latest.paused, !latest.keyConflict,
              latest.revision == group.revision, latest.creator == group.creator, latest.members == group.members,
              latest.admins == group.admins, latest.readOnly == group.readOnly, invitation.current(now:now),
              let item = latest.messages.first(where: { $0.id == messageID }) else { return false }
        return item.confirmed && !item.uncertain && item.expires > now && item.sender == sender &&
            PrivateCallInvite.parse(item.content) == invitation
    }
}
