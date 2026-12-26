// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

// All scheduled state is local to one encrypted VxStore account. No draft,
// recipient, worker identifier or submission time leaves through an OS job.
struct VxScheduleTarget: Codable, Equatable, CustomStringConvertible {
    let session: UUID
    let pair: VxPair
    let identities: String
    let personal: Int64
    let sharedID: String?
    let sharedDuration: Int64
    var description: String { "Scheduled recipient" }

    var duration: Int64 {
        if personal == 0 { return sharedDuration }
        return sharedDuration == 0 ? personal : min(personal,sharedDuration)
    }

    func validate(session: UUID, owner: String) throws {
        guard self.session == session, pair.owner == owner, pair.peer != owner,
              VxMatrixRules.local(owner), VxMatrixRules.local(pair.peer), VxMatrixRules.validRoom(pair.room),
              VxMatrixRules.device(pair.mine), VxMatrixRules.device(pair.other),
              personal == 0 || VxSealedRoute.validTimer(personal),
              sharedDuration == 0 || VxSealedRoute.validTimer(sharedDuration) else { throw VxFailure.invalid }
        if let sharedID {
            guard sharedID.first == "$", (2...256).contains(sharedID.utf8.count),
                  sharedID.utf8.allSatisfy({ (33...126).contains($0) }) else { throw VxFailure.invalid }
        } else if sharedDuration != 0 { throw VxFailure.invalid }
        for value in [pair.tag,pair.continuity,identities] { _ = try vxDecode(value,size:32) }
    }
}

struct VxScheduledText: Codable, Equatable, Identifiable, CustomStringConvertible {
    enum Status: String, Codable { case pending, held, unconfirmed }
    enum Action { case wait, hold, send, stop }

    let id: UUID
    let created, when: Int64
    let target: VxScheduleTarget
    fileprivate(set) var body: String?
    // Absent in older schedules. A saved open-chat restriction must survive
    // an upgrade, a restart and any future edit of the scheduled time.
    fileprivate(set) var otherScreens: Bool?
    // A separate copy can inherit an earlier deadline from the original
    // chat. Reopening or editing the queued copy must not remove this limit.
    fileprivate(set) var copyLimit: Int64?
    var duration: Int64 {
        guard let copyLimit else { return target.duration }
        return target.duration == 0 ? copyLimit : min(copyLimit,target.duration)
    }
    fileprivate(set) var status: Status = .pending
    var description: String { "Scheduled text" }
    static let maximumAge: Int64 = 86_400_000

    static func valid(_ text: String) -> Bool {
        guard (1...4096).contains(text.utf8.count) else { return false }
        let trimmed = text.trimmingCharacters(in:.whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        if trimmed.first == "{", let object = try? vxObject(Data(trimmed.utf8),limit:4096) {
            // Keep VVault, V Cipher and identity backups out of ordinary text
            // scheduling, forwarding and replies, even if the package is malformed.
            if object["format"] as? String == "VVAULT" { return false }
            if let type = object["type"] as? String, ["VCMESSAGE2","PLCONTACT1","VCVAULT2"].contains(type) { return false }
        }
        return true
    }

    func action(now: Int64, matching: VxScheduleTarget) -> Action {
        guard status == .pending, body != nil else { return .stop }
        guard created > 0, when > created, when <= Int64.max - Self.maximumAge,
              now >= created, target == matching,
              now - when < Self.maximumAge else { return .hold }
        return now < when ? .wait : .send
    }

    func validate(session: UUID, owner: String) throws {
        try target.validate(session:session,owner:owner)
        if let copyLimit, !VxSealedRoute.validTimer(copyLimit) { throw VxFailure.invalid }
        guard created > 0, when > created, when <= Int64.max - Self.maximumAge else { throw VxFailure.invalid }
        switch status {
        case .pending:
            guard let body, Self.valid(body) else { throw VxFailure.invalid }
        case .held,.unconfirmed:
            guard body == nil else { throw VxFailure.invalid }
        }
    }

    // A wall-clock minute must identify a single instant in the user's zone.
    // Clock-change gaps and repeated minutes do not silently select an offset.
    static func minute(_ selected: Date, zone: TimeZone = .current) -> Int64? {
        guard selected.timeIntervalSince1970.isFinite else { return nil }
        var calendar = Calendar(identifier:.gregorian)
        calendar.timeZone = zone
        let values = calendar.dateComponents([.year,.month,.day,.hour,.minute],from:selected)
        let before = calendar.startOfDay(for:selected).addingTimeInterval(-1)
        guard let first = calendar.nextDate(after:before,matching:values,matchingPolicy:.strict,
                                            repeatedTimePolicy:.first),
              let last = calendar.nextDate(after:before,matching:values,matchingPolicy:.strict,
                                           repeatedTimePolicy:.last),
              first == last, abs(selected.timeIntervalSince(first)) < 60,
              let millis = Int64(exactly:first.timeIntervalSince1970 * 1000), millis > 0,
              millis <= Int64.max - maximumAge else { return nil }
        return millis
    }
}

struct VxTextSchedule: Codable, Equatable, CustomStringConvertible {
    static let key = "scheduled-text-v1"
    static let limit = 64
    private let version: Int
    let session: UUID
    let owner: String
    private(set) var items: [VxScheduledText]
    var description: String { "Private schedule" }

    init(session: UUID, owner: String) {
        version = 1
        self.session = session
        self.owner = owner
        items = []
    }
    init(from decoder: Decoder) throws {
        let raw = try decoder.container(keyedBy:CodingKeys.self)
        version = try raw.decode(Int.self,forKey:.version)
        session = try raw.decode(UUID.self,forKey:.session)
        owner = try raw.decode(String.self,forKey:.owner)
        items = try raw.decode([VxScheduledText].self,forKey:.items)
        try validate(session:session,owner:owner)
    }
    func validate(session: UUID, owner: String) throws {
        guard version == 1, session == self.session, owner == self.owner, VxMatrixRules.local(owner),
              items.count <= Self.limit, Set(items.map(\.id)).count == items.count else { throw VxFailure.storage }
        for (index,item) in items.enumerated() {
            try item.validate(session:session,owner:owner)
            if item.status == .pending, items.prefix(index).contains(where:{
                $0.target.pair.room == item.target.pair.room && $0.when == item.when && $0.body == item.body
            }) { throw VxFailure.storage }
        }
    }

    var nextCleanup: Int64 {
        items.lazy.filter { $0.status == .pending }.map { $0.when + VxScheduledText.maximumAge }.min() ?? .max
    }

    private func index(_ expected: VxScheduledText) throws -> Int {
        guard let index = items.firstIndex(of:expected) else { throw VxFailure.changed }
        return index
    }

    @discardableResult mutating func save(text: String, when: Int64, matching target: VxScheduleTarget,
                                          replacing old: VxScheduledText? = nil, otherScreens: Bool = false,
                                          copyLimit: Int64? = nil,
                                          now: Int64) throws -> VxScheduledText {
        guard when > now, now > 0 else { throw VxFailure.expired }
        let item = VxScheduledText(id:UUID(),created:now,when:when,target:target,body:text,
                                    otherScreens:otherScreens ? true : nil,copyLimit:old?.copyLimit ?? copyLimit)
        try item.validate(session:session,owner:owner)
        guard !items.contains(where:{ $0.id == item.id ||
            ($0.id != old?.id && $0.target.pair.room == target.pair.room && $0.when == when && $0.body == text) })
        else { throw VxFailure.changed }
        if let old {
            let position = try index(old)
            switch old.action(now:now,matching:target) {
            case .send,.wait: items[position] = item
            case .hold,.stop: throw VxFailure.changed
            }
        } else {
            guard items.count < Self.limit else { throw VxFailure.size }
            items.append(item)
        }
        items.sort { $0.when < $1.when }
        return item
    }

    // Choose the earliest eligible draft in a room. A delayed or busy room
    // cannot consume every tick or reorder two drafts for the same person.
    func next(selected: String?, now: Int64, after: String? = nil) -> VxScheduledText? {
        var seen = Set<String>()
        var eligible = [VxScheduledText]()
        for item in items where item.status == .pending {
            let room = item.target.pair.room
            guard seen.insert(room).inserted, room == selected || item.otherScreens == true else { continue }
            eligible.append(item)
        }
        if let after, let prior = eligible.firstIndex(where:{ $0.target.pair.room == after }),
           eligible.indices.contains(prior+1), eligible[prior+1].when <= now {
            return eligible[prior+1]
        }
        return eligible.first
    }

    mutating func cancel(_ expected: VxScheduledText) throws {
        let position = try index(expected)
        items.remove(at:position)
    }

    @discardableResult mutating func hold(where matches: (VxScheduledText) -> Bool) -> Bool {
        var changed = false
        for index in items.indices where items[index].status == .pending && matches(items[index]) {
            items[index].status = .held
            items[index].body = nil
            changed = true
        }
        return changed
    }

    @discardableResult mutating func expire(now: Int64) -> Bool {
        hold { $0.action(now:now,matching:$0.target) == .hold }
    }

    // Persist this transition before writing the advanced ratchet and before
    // any upload. Only a pending exact snapshot can authorise one attempt.
    @discardableResult mutating func reserve(_ expected: VxScheduledText, matching target: VxScheduleTarget,
                                              now: Int64) throws -> VxScheduledText {
        let position = try index(expected)
        guard expected.action(now:now,matching:target) == .send else { throw VxFailure.changed }
        items[position].status = .unconfirmed
        items[position].body = nil
        return items[position]
    }
}
