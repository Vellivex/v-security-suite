// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum ConferenceWire {
    static let limit = 20
    static let sfu = "wss://messenger.vellivex.com"
    static let home = "https://messenger.vellivex.com"
    static let capabilities = "/_synapse/client/vellivex/group-call/v1/capabilities"
    static let devices = "/_synapse/client/vellivex/conference/v1/devices"
    static let ticket = "/_matrix/client/v1/rtc/livekit/get_token"
    static let setup = "com.vellivex.call.setup.v1"
    static let challenge = "com.vellivex.conference.challenge.v2"
    static let response = "com.vellivex.conference.response.v2"
    static let protectedKey = "com.vellivex.conference.media.v2"
    static let binding = "com.vellivex.conference.binding.v1"
    static let media = "io.element.call.encryption_keys"
    static let events = [setup,challenge,response,protectedKey]
    static let memberEvent = "org.matrix.msc3401.call.member"
    static let admission = "org.matrix.msc4533.rtc_livekit_get_token"
    static let transports = "org.matrix.msc4515.get_rtc_transports"
    static let read = "org.matrix.msc2876.read_events"

    static func check(_ data: Data) throws {
        let root = try vxObject(data,limit:32_768)
        guard try vxInt(root["version"]) == 1, try vxInt(root["maxMembers"]) == 3,
              let config = root["conference"] as? VXJSON,
              config["protocol"] as? String == "matrixrtc-volatile-v1",
              config["privateInvites"] as? String == "direct-v1",
              try vxInt(config["maxParticipants"]) == limit,
              [home,home + "/"].contains(config["serviceUrl"] as? String ?? ""),
              config["sfuUrl"] as? String == sfu else { throw VxFailure.unsupported }
    }

    static func issue(_ invite: PrivateCallInvite, local: ConferenceDevice, now: Int64 = vxNow()) throws -> Data {
        guard invite.current(now:now), local.valid else { throw VxFailure.expired }
        return try vxData(["room_id":invite.slot,"slot_id":"m.call#ROOM","url":sfu,"member_id":local.member])
    }

    static func grant(_ data: Data) throws -> VXJSON {
        let token = try vxText(vxObject(data,limit:32_768),"jwt",limit:16_384)
        guard token.utf8.count >= 16, token.utf8.allSatisfy({
            (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || [45,46,95].contains($0)
        }) else { throw VxFailure.access }
        return ["jwt":token]
    }

    static func readable(_ value: String, limit: Int) -> Bool {
        (1...limit).contains(value.utf8.count) && value.utf8.allSatisfy { (33...126).contains($0) }
    }

    static func validKey(_ data: VXJSON, room: String, from: ConferenceDevice) -> Bool {
        guard data["room_id"] as? String == room, data["member_id"] as? String == from.member,
              let claim = data["member"] as? VXJSON, claim["claimed_device_id"] as? String == from.id,
              claim["id"] == nil || claim["id"] as? String == from.member,
              let key = data["media_key"] as? VXJSON,
              let index = try? vxInt(key["index"]), (0...255).contains(index),
              let encoded = key["key"] as? String, (22...24).contains(encoded.utf8.count),
              (try? vxDecode(encoded + String(repeating:"=",count:24 - encoded.utf8.count),size:16)) != nil
        else { return false }
        if data["keys"] != nil {
            guard let old = data["keys"] as? VXJSON, old["key"] as? String == encoded,
                  (try? vxInt(old["index"])) == index else { return false }
        }
        return true
    }
}

struct ConferenceDevice: Hashable, CustomStringConvertible {
    let user, id: String
    var valid: Bool { VxMatrixRules.local(user) && VxMatrixRules.device(id) && id.utf8.count <= 255 }
    var member: String { user + ":" + id }
    var stateKey: String { "_" + user + "_" + id + "_m.call" }
    var description: String { "ConferenceDevice(redacted)" }
}

struct ConferenceSeat: Hashable, CustomStringConvertible {
    let device: ConferenceDevice
    let incarnation: String
    var row: [String] { [device.user,device.id,incarnation,device.member] }
    var description: String { "ConferenceSeat(redacted)" }
    init(_ row: [String]) throws {
        guard row.count == 4 else { throw VxFailure.invalid }
        let device = ConferenceDevice(user:row[0],id:row[1])
        guard device.valid, row[3] == device.member, ConferenceWire.readable(row[2],limit:255)
        else { throw VxFailure.invalid }
        self.device = device
        incarnation = row[2]
    }
}

struct ConferencePair: Hashable {
    let epoch: String
    let local, remote: ConferenceSeat
    func challenge(room: String, nonce: String) -> VXJSON {
        ["room_id":room,"epoch":epoch,"from":local.row,"to":remote.row,"nonce":nonce]
    }
    func bound(_ base: VxPair, room: String) throws -> VxPair {
        guard base.owner == local.device.user, base.mine == local.device.id,
              base.peer == remote.device.user, base.other == remote.device.id,
              base.room == room, base.peer != base.owner else { throw VxFailure.changed }
        let ids = [local,remote].sorted { $0.device.user < $1.device.user }.map(\.incarnation)
        let tag = try vxDigest(vxArray(["Private conference seats 1",base.tag,epoch] + ids))
        return VxPair(owner:base.owner,peer:base.peer,room:base.room,mine:base.mine,other:base.other,
                      tag:tag,continuity:base.continuity)
    }
    func wrap(_ key: VXJSON, room: String) throws -> Data {
        guard key[ConferenceWire.binding] == nil, ConferenceWire.validKey(key,room:room,from:local.device),
              try vxData(key).count <= 4096 else { throw VxFailure.invalid }
        var body = key
        body[ConferenceWire.binding] = ["epoch":epoch,"from":local.row,"to":[remote.row]] as VXJSON
        return try vxData(body)
    }
    func unwrap(_ bytes: Data, room: String) throws -> VXJSON {
        var body = try vxObject(bytes,limit:8192)
        guard let route = body.removeValue(forKey:ConferenceWire.binding) as? VXJSON,
              route["epoch"] as? String == epoch, route["from"] as? [String] == remote.row,
              route["to"] as? [[String]] == [local.row],
              ConferenceWire.validKey(body,room:room,from:remote.device), try vxData(body).count <= 4096
        else { throw VxFailure.changed }
        return body
    }
}

// This ephemeral roster is never derived from widget messages or room state.
struct ConferenceRoster: Equatable {
    let epoch: String
    let own: ConferenceSeat
    let seats: [ConferenceDevice:ConferenceSeat]
    init(_ bytes: Data, allowed: Set<String>, local: ConferenceDevice) throws {
        let data = try vxObject(bytes,limit:65_536)
        let epoch = try vxText(data,"epoch",limit:255)
        guard ConferenceWire.readable(epoch,limit:255), let rows = data["devices"] as? [[String]],
              (1...ConferenceWire.limit).contains(rows.count) else { throw VxFailure.invalid }
        let all = try rows.map(ConferenceSeat.init)
        guard Set(all.map(\.device.user)).count == all.count,
              Set(all.map(\.incarnation)).count == all.count,
              Set(all.map(\.device.stateKey)).count == all.count,
              all.allSatisfy({ allowed.contains($0.device.user) }),
              let mine = all.first(where: { $0.device == local }) else { throw VxFailure.changed }
        self.epoch = epoch
        own = mine
        seats = Dictionary(uniqueKeysWithValues:all.map { ($0.device,$0) })
    }
    func pair(_ peer: ConferenceDevice) -> ConferencePair? {
        guard peer != own.device, let seat = seats[peer] else { return nil }
        return ConferencePair(epoch:epoch,local:own,remote:seat)
    }
}
