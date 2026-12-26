// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation

/// The Android client carries each relation inside an ordinary sealed
/// payload. It is never sent as an unencrypted SDK reaction or room state.
struct VxDirectAction: Equatable, CustomStringConvertible {
    static let reactionKey = "com.vellivex.reaction"
    static let pinKey = "com.vellivex.message_pin.v1"
    static let forwardedKey = "com.vellivex.forwarded"
    static let pinLifetimes: [Int64] = [86_400_000,604_800_000,2_592_000_000,0]
    static let emoji = ["👍","❤️","😂","😮","😢","🙏"]
    enum Kind: Equatable {
        case reply(String), edit(String), reaction(String,Bool), pin(Bool,Int64)
    }
    let target: String
    let kind: Kind
    var description: String { "Private message action" }

    private static func validTarget(_ id: String) -> Bool {
        id.hasPrefix("$sealed-") && (try? Data(sealed:String(id.dropFirst(8)),size:32...32)) != nil
    }

    func packet(in originals: [VxLine], timer: Int64, now: Int64) throws -> Data {
        guard Self.validTarget(target), let row = originals.first(where:{ $0.id == target }),
              row.at <= now, row.canRespond else { throw VxFailure.changed }
        var payload: VXJSON = ["msgtype":"m.text"]
        switch kind {
        case .reply(let text):
            guard VxScheduledText.valid(text) else { throw VxFailure.invalid }
            payload = try vxObject(VxConversation.text(text,timer:timer))
            payload["m.relates_to"] = ["m.in_reply_to":["event_id":target]]
        case .edit(let text):
            guard timer == 0, row.own, !row.forwarded, VxScheduledText.valid(text) else { throw VxFailure.invalid }
            payload["body"] = "* " + text
            payload["m.new_content"] = ["msgtype":"m.text","body":text]
            payload["m.relates_to"] = ["rel_type":"m.replace","event_id":target]
        case .reaction(let emoji,let active):
            guard timer == 0, VxRosterInteraction.valid(emoji) else { throw VxFailure.invalid }
            payload["body"] = "Reacted to a message"
            payload[Self.reactionKey] = ["event_id":target,"key":emoji,"active":active] as VXJSON
        case .pin(let active,let duration):
            guard timer == 0, Self.pinLifetimes.contains(duration), active || duration == 0 else { throw VxFailure.invalid }
            payload["body"] = "Updated pinned messages"
            payload[Self.pinKey] = ["target":target,"active":active,"duration":duration] as VXJSON
        }
        return try vxData(payload)
    }

    private static func bool(_ value: Any?) -> Bool? {
        guard let number = value as? NSNumber, CFGetTypeID(number) == CFBooleanGetTypeID() else { return nil }
        return number.boolValue
    }

    // A malformed control is skipped. In particular, replacement text is never
    // displayed as if a different sender had written the original message.
    static func parse(_ row: VxLine, _ body: VXJSON) throws -> VxDirectAction? {
        let fields = ["m.relates_to","m.new_content",reactionKey,pinKey]
        guard fields.contains(where:{ body[$0] != nil }) else { return nil }
        // Leave protected media (including Android media replies) with the
        // attachment renderer. A text control can never be treated as media.
        if StudioAttachment.recognizes(row.body) || StudioOnce.recognizes(row.body) { return nil }
        guard body["msgtype"] as? String == "m.text", let fallback = body["body"] as? String
        else { throw VxFailure.invalid }
        if let relation = body["m.relates_to"] as? VXJSON {
            if let parent = relation["m.in_reply_to"] as? VXJSON {
                guard relation.count == 1, parent.count == 1, let target = parent["event_id"] as? String,
                      validTarget(target), Set(body.keys).isSubset(of:["msgtype","body","m.relates_to",VxSealedRoute.timed]),
                      let text = row.text, VxScheduledText.valid(text) else { throw VxFailure.invalid }
                return Self(target:target,kind:.reply(text))
            }
            guard row.expires == .max, body.count == 4, relation.count == 2,
                  relation["rel_type"] as? String == "m.replace", let target = relation["event_id"] as? String,
                  validTarget(target), let change = body["m.new_content"] as? VXJSON, change.count == 2,
                  change["msgtype"] as? String == "m.text", let text = change["body"] as? String,
                  VxScheduledText.valid(text), fallback == "* " + text else { throw VxFailure.invalid }
            return Self(target:target,kind:.edit(text))
        }
        guard row.expires == .max, body.count == 3 else { throw VxFailure.invalid }
        if let item = body[reactionKey] as? VXJSON {
            guard item.count == 3, fallback == "Reacted to a message", let target = item["event_id"] as? String,
                  validTarget(target), let emoji = item["key"] as? String, VxRosterInteraction.valid(emoji),
                  let active = bool(item["active"]) else { throw VxFailure.invalid }
            return Self(target:target,kind:.reaction(emoji,active))
        }
        guard let item = body[pinKey] as? VXJSON, item.count == 3, fallback == "Updated pinned messages",
              let target = item["target"] as? String, validTarget(target),
              let active = bool(item["active"]) else { throw VxFailure.invalid }
        let duration = try vxInt(item["duration"])
        guard pinLifetimes.contains(duration), active || duration == 0 else { throw VxFailure.invalid }
        return Self(target:target,kind:.pin(active,duration))
    }
}

extension VxLine {
    var forwarded: Bool { (try? vxObject(body))?[VxDirectAction.forwardedKey] as? Bool == true }

    // A reference must never extend the life of a disappearing message, expose
    // a view-once grant, quote a tool package or target another control event.
    var canRespond: Bool {
        guard expires == .max, onceClosed != true, let text, VxScheduledText.valid(text),
              let wire = try? vxObject(body), wire[VxSealedRoute.timed] == nil,
              Set(wire.keys).isSubset(of:["msgtype","body","m.relates_to",VxDirectAction.forwardedKey])
        else { return false }
        if wire["m.relates_to"] != nil {
            guard let action = try? VxDirectAction.parse(self,wire), case .reply = action.kind else { return false }
        }
        return true
    }
}

struct VxDirectItem: Identifiable, CustomStringConvertible {
    let row: VxLine
    var id: String { row.id }
    var description: String { "Private message" }
    var edited: String?
    var lastEdit: String?
    var text: String? { edited ?? row.text }
    var replyTo: String?
    var pinned = false
    var mine = Set<String>()
    var theirs = Set<String>()
    var reactions: String {
        mine.union(theirs).sorted().map { key in
            mine.contains(key) && theirs.contains(key) ? key + " 2" : key
        }.joined(separator:"  ")
    }

    static func timeline(_ receipts: [VxLine], now: Int64) -> [Self] {
        var visible = [Self]()
        var indices = [String:Int]()
        var pins = [(id:String,until:Int64)]()
        for row in receipts where row.expires > now {
            guard indices[row.id] == nil else { continue }
            let action: VxDirectAction?
            do {
                if row.onceClosed == true { action = nil }
                else { action = try VxDirectAction.parse(row,vxObject(row.body)) }
            } catch { continue }
            if let action {
                if case .reply = action.kind {
                    indices[row.id] = visible.count
                    visible.append(Self(row:row,replyTo:action.target))
                    continue
                }
                guard let index = indices[action.target], visible[index].row.at <= row.at,
                      visible[index].row.canRespond else { continue }
                switch action.kind {
                case .reply: break
                case .edit(let text):
                    if visible[index].row.own == row.own && !visible[index].row.forwarded {
                        visible[index].edited = text
                        visible[index].lastEdit = row.id
                    }
                case .reaction(let emoji,let active):
                    if row.own {
                        if active { visible[index].mine.insert(emoji) } else { visible[index].mine.remove(emoji) }
                    } else {
                        if active { visible[index].theirs.insert(emoji) } else { visible[index].theirs.remove(emoji) }
                    }
                case .pin(let active,let duration):
                    guard row.at > 0, row.at <= Int64.max-duration else { continue }
                    pins.removeAll { $0.id == action.target || $0.until <= row.at }
                    if active {
                        pins.append((action.target,duration == 0 ? .max : row.at+duration))
                        if pins.count > 3 { pins.removeFirst() }
                    }
                }
            } else {
                indices[row.id] = visible.count
                visible.append(Self(row:row))
            }
        }
        for pin in pins where pin.until > now {
            if let index = indices[pin.id] { visible[index].pinned = true }
        }
        return visible
    }
}

// A short-lived, memory-only pointer. Selecting a destination neither copies
// plaintext across accounts nor sends anything. The source is re-read at
// review and at submission, and only the visible revision can be forwarded.
struct VxForwardIntent: Equatable, CustomStringConvertible {
    let session: UUID
    let source: VxPair
    let id: String
    let revision: String?
    let created: Int64
    var description: String { "Private forward" }

    func current(_ now: Int64) -> Bool { created > 0 && now >= created && now-created < 120_000 }
    func value(in conversation: VxConversation, now: Int64) throws -> String {
        guard current(now), source == conversation.pair, conversation.verified,
              let item = VxDirectItem.timeline(conversation.receipts,now:now).first(where:{ $0.id == id }),
              item.row.at <= created, item.row.canRespond, item.lastEdit == revision, let text = item.text,
              VxScheduledText.valid(text) else { throw VxFailure.changed }
        return text
    }
    static func packet(_ text: String, timer: Int64) throws -> Data {
        guard VxScheduledText.valid(text) else { throw VxFailure.invalid }
        var payload = try vxObject(VxConversation.text(text,timer:timer))
        payload[VxDirectAction.forwardedKey] = true
        return try vxData(payload)
    }
}
