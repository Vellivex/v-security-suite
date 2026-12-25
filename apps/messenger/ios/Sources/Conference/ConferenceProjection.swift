// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation

// A local compatibility projection for the bundled widget. No Matrix writes,
// delayed events or timeline messages are delegated to its SDK driver.
struct ConferenceProjection {
    static let reads = Set(["m.room.create","m.room.member","m.room.encryption","m.room.name"])
    static let mute = "io.element.device_mute"
    let widget, room: String
    let local: ConferenceDevice
    private(set) var issued = false
    private(set) var left = false
    private(set) var joined = false
    private var own: VXJSON?
    private var pending: (id:String, duration:Int64, deadline:Int64)?
    private var epoch: String?
    private var peers: [ConferenceDevice:(seat:ConferenceSeat, created:Int64, expires:Int64, event:VXJSON)] = [:]
    private let wall, clock: () -> Int64

    init(widget: String, room: String, local: ConferenceDevice, wall: @escaping () -> Int64 = vxNow,
         clock: @escaping () -> Int64 = { Int64(ProcessInfo.processInfo.systemUptime * 1000) }) throws {
        guard local.valid, VxMatrixRules.validRoom(room), ConferenceWire.readable(widget,limit:128)
        else { throw VxFailure.invalid }
        self.widget = widget
        self.room = room
        self.local = local
        self.wall = wall
        self.clock = clock
    }

    mutating func admitted() throws {
        try check()
        issued = true
    }

    func check() throws {
        guard !left, pending.map({ clock() < $0.deadline }) != false else { throw VxFailure.expired }
    }

    func accepts(_ input: VXJSON) -> Bool {
        !left && input["widgetId"] as? String == widget &&
            (input["requestId"] as? String).map { ConferenceWire.readable($0,limit:256) } == true
    }

    // Validate the local rendering context. The native ticket request will
    // replace this room identifier with the reviewed invitation's random slot.
    func permitsTicket(_ data: VXJSON) -> Bool {
        !left && data["member_id"] as? String == local.member && data["room_id"] as? String == room &&
            data["url"] as? String == ConferenceWire.sfu &&
            ["m.call#ROOM","m.call#room"].contains(data["slot_id"] as? String ?? "") &&
            (data["server_name"] == nil || data["server_name"] as? String == "messenger.vellivex.com")
    }

    private func readsHere(_ data: VXJSON) -> Bool {
        guard data["room_ids"] as? [String] == [room], let flag = data["state_key"] as? NSNumber
        else { return false }
        return CFGetTypeID(flag) == CFBooleanGetTypeID() && flag.boolValue
    }

    func forward(_ action: String, _ data: VXJSON) -> Bool {
        guard !left else { return false }
        switch action {
        case "supported_api_versions","content_loaded","set_always_on_screen",ConferenceWire.transports:
            return true
        case ConferenceWire.read:
            return Self.reads.contains(data["type"] as? String ?? "") && readsHere(data)
        default: return false
        }
    }

    static func reply(_ event: VXJSON, _ body: VXJSON = [:]) -> VXJSON {
        var out = event
        out["response"] = body
        return out
    }

    func request(_ action: String, _ data: VXJSON) -> VXJSON {
        ["api":"toWidget","widgetId":widget,"requestId":"vx-" + UUID().uuidString,
         "action":action,"data":data]
    }

    private func event(_ sender: ConferenceDevice, _ key: String, _ content: VXJSON,
                       type: String = ConferenceWire.memberEvent) -> VXJSON {
        ["room_id":room,"state_key":key,"type":type,"content":content,"event_id":"$"+UUID().uuidString,
         "origin_server_ts":wall(),"sender":sender.user]
    }
    private func profile(_ peer: ConferenceDevice, _ here: Bool) -> VXJSON {
        event(peer,peer.user,["membership":here ? "join":"leave"],type:"m.room.member")
    }
    private func state(_ rows: [VXJSON]) -> VXJSON { request("update_state",["state":rows]) }
    private func membership(_ device: ConferenceDevice, created: Int64, expires: Int64) -> VXJSON {
        ["application":"m.call","scope":"m.room","call_id":"","device_id":device.id,
         "membershipID":device.member,"created_ts":created,"expires":expires,
         "focus_active":["type":"livekit","focus_selection":"multi_sfu"],
         "foci_preferred":[["type":"livekit","url":ConferenceWire.sfu]]]
    }
    private func validJoin(_ item: VXJSON) -> Bool {
        guard let active = item["focus_active"] as? VXJSON,
              active["type"] as? String == "livekit", active["focus_selection"] as? String == "multi_sfu"
        else { return false }
        return item["application"] as? String == "m.call" && item["scope"] as? String == "m.room" &&
            item["call_id"] as? String == "" && item["device_id"] as? String == local.id &&
            item["membershipID"] as? String == local.member &&
            item["foci_preferred"] as? [[String:String]] == [["type":"livekit","url":ConferenceWire.sfu]]
    }

    // Replace the SDK room metadata before it crosses into the local page.
    // Do not copy the anchor contact's name, profile, membership or unsigned data.
    private func safeState(_ row: VXJSON) -> VXJSON? {
        guard row["room_id"] as? String == room, let name = row["type"] as? String,
              let key = row["state_key"] as? String, let data = row["content"] as? VXJSON else { return nil }
        var body = VXJSON()
        switch name {
        case "m.room.member":
            guard key == local.user, data["membership"] as? String == "join" else { return nil }
            body["membership"] = "join"
        case "m.room.name": body["name"] = "Private group"
        case "m.room.encryption":
            guard data["algorithm"] as? String == "m.megolm.v1.aes-sha2" else { return nil }
            body["algorithm"] = "m.megolm.v1.aes-sha2"
        case "m.room.create":
            if let version = data["room_version"] as? String { body["room_version"] = version }
            body["creator"] = local.user
        default: return nil
        }
        return event(local,key,body,type:name)
    }

    func sanitized(_ out: VXJSON) throws -> VXJSON {
        guard accepts(out), let action = out["action"] as? String else { throw VxFailure.changed }
        let initial = action == "update_state"
        guard initial || action == ConferenceWire.read else { return out }
        let section = initial ? "data" : "response", field = initial ? "state" : "events"
        guard var result = out[section] as? VXJSON else { throw VxFailure.invalid }
        if result["error"] != nil { return Self.reply(out,["error":["message":"Unavailable"]]) }
        guard let rows = result[field] as? [VXJSON] else { throw VxFailure.invalid }
        var clean = rows.compactMap(safeState)
        if !initial, (out["data"] as? VXJSON)?["type"] as? String == "m.room.member" {
            clean += peers.keys.map { profile($0,true) }
        }
        result = [field:clean]
        var copy = out
        copy[section] = result
        return copy
    }

    mutating func handle(_ input: VXJSON) throws -> [VXJSON] {
        let denied = [Self.reply(input,["error":["message":"Unavailable in this call."]])]
        guard accepts(input), input["api"] as? String == "fromWidget", input["response"] == nil,
              let action = input["action"] as? String, let data = input["data"] as? VXJSON else { return denied }
        try check()
        if action == ConferenceWire.read, data["type"] as? String == ConferenceWire.memberEvent, readsHere(data) {
            let events: [VXJSON] = (own.map { [$0] } ?? []) + peers.values.map(\.event)
            return [Self.reply(input,["events":events])]
        }
        guard issued else { return denied }
        let key = own?["state_key"] as? String
        if action == "org.matrix.msc4157.update_delayed_event" {
            guard let prior = pending, data.count == 2, data["delay_id"] as? String == prior.id else { return denied }
            switch data["action"] as? String {
            case "cancel": pending = nil
            case "restart": pending = (prior.id,prior.duration,clock()+prior.duration)
            case "send":
                let empty = event(local,key ?? local.stateKey,[:])
                return [Self.reply(input),leave(empty)]
            default: return denied
            }
            return [Self.reply(input)]
        }
        guard action == "send_event", data["type"] as? String == ConferenceWire.memberEvent,
              data["room_id"] as? String == room, data["sticky_duration_ms"] == nil,
              data["parent_delay_id"] == nil, let stateKey = data["state_key"] as? String,
              stateKey == local.stateKey || stateKey == String(local.stateKey.dropFirst()),
              key == nil || stateKey == key, let payload = data["content"] as? VXJSON else { return denied }
        if data["delay"] != nil {
            guard let duration = try? vxInt(data["delay"]), (1...3_600_000).contains(duration),
                  payload.isEmpty, pending == nil else { return denied }
            let id = UUID().uuidString
            pending = (id,duration,clock()+duration)
            return [Self.reply(input,["delay_id":id])]
        }
        var body = VXJSON()
        if !payload.isEmpty {
            guard validJoin(payload), let duration = try? vxInt(payload["expires"]), duration > 0 else { return denied }
            let prior = own?["content"] as? VXJSON
            let created = (try? vxInt(prior?["created_ts"])) ?? wall()
            body = membership(local,created:created,expires:duration)
            if let intent = payload["m.call.intent"] as? String, ["audio","video"].contains(intent) {
                body["m.call.intent"] = intent
            }
        }
        let echo = event(local,stateKey,body)
        let response = Self.reply(input,["event_id":try vxText(echo,"event_id")])
        if body.isEmpty { return [response,leave(echo)] }
        own = echo
        joined = true
        return [response,state([echo])]
    }

    mutating func refresh(_ roster: ConferenceRoster?, ready: Set<ConferenceDevice>) throws -> VXJSON? {
        try check()
        guard joined, issued else { return nil }
        if let roster {
            guard roster.own.device == local, epoch == nil || epoch == roster.epoch else { throw VxFailure.changed }
            epoch = roster.epoch
        }
        var rows = [VXJSON]()
        let departed = peers.filter { !ready.contains($0.key) || roster?.seats[$0.key] != $0.value.seat }
        for device in departed.keys {
            peers.removeValue(forKey:device)
            rows += [event(device,device.stateKey,[:]),profile(device,false)]
        }
        for device in ready where device != local {
            guard let seat = roster?.seats[device] else { throw VxFailure.changed }
            if departed.keys.contains(where: { $0.user == device.user }) { continue }
            let previous = peers[device]
            if let previous, previous.expires > clock() { continue }
            if previous == nil { rows.append(profile(device,true)) }
            let now = wall(), created = previous?.created ?? now
            let data = membership(device,created:created,expires:max(0,now-created)+30_000)
            let next = event(device,device.stateKey,data)
            peers[device] = (seat,created,clock()+15_000,next)
            rows.append(next)
        }
        return rows.isEmpty ? nil : state(rows)
    }

    private mutating func leave(_ echo: VXJSON) -> VXJSON {
        let rows = [echo] + peers.keys.flatMap { [event($0,$0.stateKey,[:]),profile($0,false)] }
        left = true
        joined = false
        peers.removeAll()
        pending = nil
        own = nil
        return state(rows)
    }
}
