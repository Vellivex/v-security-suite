// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Controls apply to Messenger's embedded online tools. The shared sign-in
/// service and VMail challenge can be contacted by a subresource or redirect.
/// Hold the entire dependent tool before constructing a web view.
extension OnlineTool {
    var guardHosts: Set<String> {
        var hosts: Set<String> = [host, Self.broker, VxHTTP.host]
        if self == .mail { hosts.insert(Self.challenge) }
        return hosts
    }
}

/// Only saves explicit choices. There is no traffic log or scan history here.
struct VGuardToolRules: Equatable {
    static let hosts = Set(OnlineTool.allCases.flatMap(\.guardHosts))
    var tools = Set<OnlineTool>()
    var destinations = Set<String>()
    var requireCurrent = false

    private struct Record: Codable {
        let version: Int
        let account: UUID
        let tools: [String]
        let destinations: [String]
        let requireCurrent: Bool
    }

    func encoded(account: UUID) throws -> Data {
        guard destinations.isSubset(of: Self.hosts) else { throw VxFailure.invalid }
        let record = Record(version: 1, account: account, tools: tools.map(\.rawValue).sorted(),
                            destinations: destinations.sorted(), requireCurrent: requireCurrent)
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        return try encoder.encode(record)
    }

    static func read(_ data: Data?, account: UUID) throws -> Self {
        // A missing setting is an account created before controls or never edited.
        // Never convert an unrecognised, damaged or foreign record into "allow".
        guard let data else { return Self() }
        guard data.count <= 1024 else { throw VxFailure.invalid }
        let stored = try JSONDecoder().decode(Record.self, from: data)
        let rules = Self(tools: Set(stored.tools.compactMap(OnlineTool.init(rawValue:))),
                         destinations: Set(stored.destinations), requireCurrent: stored.requireCurrent)
        guard stored.version == 1, stored.account == account,
              try rules.encoded(account: account) == data else { throw VxFailure.invalid }
        return rules
    }

    enum Hold: Equatable {
        case selected, blocked(String), indicator(String), unavailable, expired
        var message: String {
            switch self {
            case .selected: return "Blocked in VGuard"
            case .blocked(let host): return "VGuard blocks " + host
            case .indicator(let host): return "Indicator match for " + host
            case .unavailable: return "VGuard could not check the signed list"
            case .expired: return "VGuard requires a current signed list"
            }
        }
    }

    func hold(_ tool: OnlineTool, fresh: Bool, lookup: (String) -> VGuardCatalogue.Finding) -> Hold? {
        if tools.contains(tool) { return .selected }
        let hosts = tool.guardHosts.sorted()
        if let blocked = hosts.first(where: destinations.contains) { return .blocked(blocked) }
        for host in hosts {
            switch lookup(host) {
            case .match: return .indicator(host)
            case .invalid, .unavailable: return .unavailable
            case .absent: break
            }
        }
        return requireCurrent && !fresh ? .expired : nil
    }

    func hold(_ tool: OnlineTool, list: VGuardCatalogue?, at date: Date) -> Hold? {
        hold(tool, fresh: list?.fresh(at: date) == true) { list?.lookup($0, at: date) ?? .unavailable }
    }
}

/// A settings edit is conditional on the exact account and previous choices.
/// A running view also checks these values before each protected operation.
struct VGuardToolProfile: Equatable {
    let account: UUID
    let saved: Data?
    let rules: VGuardToolRules

    init(account: UUID, saved: Data?) throws {
        self.account = account
        self.saved = saved
        self.rules = try VGuardToolRules.read(saved, account: account)
    }

    func matches(account: UUID, saved: Data?) -> Bool {
        self.account == account && self.saved == saved
    }

    static let changed = Notification.Name("Vellivex.VGuardToolProfileChanged")
}

struct VGuardToolPass {
    let tool: OnlineTool
    let profile: VGuardToolProfile
    private let issued, expires: Date

    init?(tool: OnlineTool, profile: VGuardToolProfile, list: VGuardCatalogue?, at date: Date) {
        guard let list, profile.rules.hold(tool, list: list, at: date) == nil else { return nil }
        self.tool = tool
        self.profile = profile
        issued = list.issued
        expires = list.expires
    }

    func valid(for tool: OnlineTool, account: UUID, saved: Data?, now: Date) -> Bool {
        self.tool == tool && profile.matches(account: account, saved: saved) && now >= issued &&
            (!profile.rules.requireCurrent || now < expires)
    }
}
