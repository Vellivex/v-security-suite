// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

struct VxLine: Identifiable, Codable, Equatable {
    let id: String
    let own: Bool
    let body: Data
    let at, expires: Int64
    // A local marker only. A submitted or opened view-once row keeps no key or file reference.
    var onceClosed: Bool? = nil
    func closedCopy() throws -> VxLine {
        guard expires == .max, StudioOnce.recognizes(body) else { throw VxFailure.invalid }
        return VxLine(id:id,own:own,body:Data(),at:at,expires:expires,onceClosed:true)
    }
    var text: String? {
        guard let content = try? vxObject(body), content["msgtype"] as? String == "m.text",
              !StudioAttachment.recognizes(body), !StudioOnce.recognizes(body) else { return nil }
        if let timed = content[VxSealedRoute.timed] as? VXJSON { return timed["text"] as? String }
        return content["body"] as? String
    }
}

struct VxConversation: Codable {
    var ratchet: VxRatchet
    var box = VxMailbox()
    var setupReference: String?
    var receipts = [VxLine]()
    var events = [String]()
    var timers = [String:Int64]()
    var lastTimer: String?
    private(set) var personalTimer: Int64?
    var timerTimestamps: [String:Int64]?
    var pendingLine: VxLine?
    // Keep the access flag only in the local pending state, outside the wire format.
    var pendingHardened: Bool?
    var pendingAck: Data?
    // Staged ciphertext only. A scheduled attempt is never a retryable outbox item.
    var scheduledPacket: Data?
    // A group delivery uses the same sealed session but never appears in the
    // direct chat timeline. Retain the inbox across a crash before book commit.
    var groupInbox: [VxLine]?
    var groupFlight: VxGroupFlight?
    var moreMail: Bool?
    private(set) var verified = false

    // Only an explicit comparison of this exact room and both signed device
    // identities enables contact traffic. Session setup alone is insufficient.
    mutating func recordComparison(for reviewed: VxPair) throws {
        guard reviewed == pair else { throw VxFailure.changed }
        verified = true
    }

    var pair: VxPair { ratchet.pair }
    var canSend: Bool { verified && ratchet.ready && box.ready(roster:"") && ratchet.pending == nil && pendingLine == nil && groupFlight == nil }
    var hasPending: Bool { pendingLine != nil && box.pending() != nil }
    init(_ pair: VxPair) throws { ratchet = try VxRatchet(pair:pair) }

    static let intervals: [Int64] = [30_000,300_000,3_600_000,28_800_000,86_400_000,604_800_000,2_419_200_000]
    static let timerField = "com.vellivex.text_timer.v1"
    static let timerFallback = "Disappearing message · open in an updated Vellivex Messenger"

    static func text(_ value: String, timer: Int64) throws -> Data {
        if timer == 0 && value.utf8.count > 4096 { return try VCipherTransfer.chatContent(value) }
        guard !value.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty, value.utf8.count <= 4096 else { throw VxFailure.size }
        if timer == 0 { return try vxData(["msgtype":"m.text","body":value]) }
        guard VxSealedRoute.validTimer(timer) else { throw VxFailure.unsupported }
        return try vxData(["msgtype":"m.text","body":timerFallback,
            VxSealedRoute.timed:["version":1,"text":value,"duration_ms":timer] as VXJSON] as VXJSON)
    }
    static func customTimer(_ seconds: String) -> Int64? {
        guard (1...7).contains(seconds.utf8.count), seconds.utf8.allSatisfy({ (48...57).contains($0) }),
              let amount = Int64(seconds), VxSealedRoute.validTimer(amount * 1_000) else { return nil }
        return amount * 1_000
    }
    mutating func chooseTimer(_ value: Int64) throws {
        guard value == 0 || VxSealedRoute.validTimer(value) else { throw VxFailure.unsupported }
        personalTimer = value
    }
    mutating func effectiveTimer(_ requested: Int64, reference: String?) throws -> Int64 {
        let stored = personalTimer ?? 0
        guard requested == 0 || VxSealedRoute.validTimer(requested),
              stored == 0 || VxSealedRoute.validTimer(stored) else { throw VxFailure.unsupported }
        let personal = stored == 0 ? requested : (requested == 0 ? stored : min(stored,requested))
        guard let reference else {
            guard lastTimer == nil && timers.isEmpty else { throw VxFailure.changed }
            return personal
        }
        guard let shared = timers[reference], shared == 0 || VxSealedRoute.validTimer(shared) else { throw VxFailure.waiting }
        if let old = lastTimer, old != reference {
            guard let before = timerTimestamps?[old], let after = timerTimestamps?[reference],
                  after > before else { throw VxFailure.changed }
        }
        lastTimer = reference
        return shared == 0 ? personal : (personal == 0 ? shared : min(shared,personal))
    }

    func checkPendingAccess(_ entitled: Bool) throws {
        guard verified, let line = pendingLine else { throw VxFailure.waiting }
        // Prior builds allowed only Hardened attachments. Preserve that restriction.
        let restricted = pendingHardened ?? (StudioAttachment.recognizes(line.body)
            || (line.text.flatMap { try? VCipherTransfer.chatContent($0) } != nil))
        guard !restricted || entitled else { throw VxFailure.receipt }
    }
    func pendingExpired(_ now: Int64) -> Bool {
        if scheduledPacket != nil { return true }
        guard let line = pendingLine else { return false }
        return line.expires <= now || (now > line.at && now - line.at >= VxSealedRoute.lifetime)
    }
    mutating func discardPending() {
        guard groupFlight == nil else { return }
        box.clearPending()
        pendingLine = nil
        pendingHardened = nil
    }
    mutating func expire(_ now: Int64) {
        scheduledPacket = nil
        receipts.removeAll { $0.expires <= now }
        groupInbox?.removeAll { $0.expires <= now }
        if let groupFlight, groupFlight.until <= now {
            self.groupFlight = nil
            box.clearPending()
        }
        if pendingExpired(now) { discardPending() }
    }
    mutating func insert(_ item: VxLine, now: Int64) {
        guard item.expires > now, !receipts.contains(where:{ $0.id == item.id }) else { return }
        receipts.append(item)
        receipts.sort { $0.at < $1.at }
        while receipts.count > 512 || receipts.reduce(0,{ $0+$1.body.count }) > 3_000_000 { receipts.removeFirst() }
    }
    mutating func remember(_ event: VxMatrixEvent) {
        events.append(event.id)
        if events.count > 1500 { events.removeFirst(events.count-1500) }
    }
    mutating func consume(_ event: VxMatrixEvent, log: VxLog) throws -> Data? {
        guard event.pair.roomID == pair.room, event.sender == pair.peer, event.id.hasPrefix("$"),
              !events.contains(event.id) else { return nil }
        let incoming = try VxPacket.parse(event.content)
        let data = try ratchet.receive(incoming,from:event.sender)
        remember(event)
        guard let data else { return nil }
        if incoming.kind == "mailbox" {
            try log.compare(box.offered(data))
            return nil
        }
        // The Matrix route carries only authenticated state and live call invites.
        let message = try vxObject(data)
        if message[CallInvitation.field] != nil { return data }
        if let timer = message[Self.timerField] as? VXJSON,
           timer["room"] as? String == pair.room, timer.count == 2,
           message["msgtype"] as? String == "m.notice", message["body"] as? String == "Conversation settings updated",
           let duration = try? vxInt(timer["duration_ms"]), duration == 0 || VxSealedRoute.validTimer(duration),
           event.timestamp > 0, timers.count < 1024 {
            timers[event.id] = duration
            if timerTimestamps == nil { timerTimestamps = [:] }
            timerTimestamps?[event.id] = event.timestamp
        }
        return nil
    }

    mutating func advance(log: VxLog) throws -> VxPacket? {
        // A crashed call cannot ring again on a subsequent launch.
        ratchet.abandonCall()
        if let next = try ratchet.next() { return next }
        guard ratchet.ready, !box.localReady(roster:"") else { return nil }
        let ref = VxMailbox.reference()
        let setup = try box.introduction(checkpoint:log.checkpoint,roster:"",reference:ref)
        let envelope = try ratchet.seal(setup,mailbox:true)
        setupReference = ref
        return envelope
    }
    mutating func delivered(_ item: VxPacket) throws {
        guard item == ratchet.pending else { throw VxFailure.changed }
        if item.kind == "mailbox" {
            guard let setupReference else { throw VxFailure.storage }
            box.posted(setupReference)
            self.setupReference = nil
        }
        ratchet.delivered(item)
    }
    mutating func queue(_ content: Data, checkpoint: String, requiresHardened: Bool) throws {
        guard canSend else { throw VxFailure.waiting }
        let message = try box.prepare(content,checkpoint:checkpoint,reference:VxMailbox.reference(),roster:"",ratchet:&ratchet)
        pendingHardened = requiresHardened
        pendingLine = VxLine(id:message.eventID,own:true,body:content,at:message.at,expires:message.expires)
    }
    mutating func received(_ response: Data, request: Data, log: VxLog, now: Int64) throws {
        guard verified else { throw VxFailure.waiting }
        guard pendingAck == nil else { throw VxFailure.busy }
        moreMail = false
        guard let receipt = try box.receive(response,request:request,roster:"",ratchet:&ratchet,now:now,verify:log.compare) else { return }
        moreMail = receipt.more
        for message in receipt.messages {
            let item = VxLine(id:message.eventID,own:false,body:message.content,at:message.at,expires:message.expires)
            try receivedLine(item,now:now)
        }
        pendingAck = receipt.ack
    }
    mutating func finishOpening(_ line: VxLine) throws {
        guard verified, !line.own, let index = receipts.firstIndex(of:line) else { throw VxFailure.changed }
        receipts[index] = try line.closedCopy()
    }
    mutating func submitted(_ item: VxDeposit, at: Int64) throws {
        guard let line = pendingLine, line.id == item.eventID else { throw VxFailure.storage }
        try box.sent(item.id)
        let display = StudioOnce.recognizes(line.body) ? try line.closedCopy() : line
        insert(display,now:at)
        pendingLine = nil
        pendingHardened = nil
    }
}
