// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum DayActivity: String, CaseIterable, Identifiable {
    case target = "Target range", arm = "Arm wrestling", goal = "Penalty shootout"
    case reaction = "Reaction sprint", darts = "Darts", stars = "Four in a row"
    case task = "Team task", meet = "Meet up", decide = "Quick decision", call = "Catch up"

    var id: String { rawValue }
    var icon: String {
        switch self {
        case .target: return "scope"
        case .arm: return "hand.raised.fill"
        case .goal: return "soccerball"
        case .reaction: return "bolt.fill"
        case .darts: return "target"
        case .stars: return "star.fill"
        case .task: return "person.crop.circle.badge.checkmark"
        case .meet: return "calendar"
        case .decide: return "checkmark.bubble"
        case .call: return "phone"
        }
    }
    var answers: [String] {
        switch self {
        case .task: return ["I’ll take it", "Done", "Reopened"]
        case .meet: return ["Going", "Maybe", "Can’t make it"]
        case .decide: return ["Yes", "No", "Let’s talk"]
        case .call: return ["Free now", "Later today", "Another day"]
        default: return []
        }
    }
    var game: Bool { answers.isEmpty }
    var rounds: Int { self == .target ? 8 : 5 }
    var maxScore: Int { rounds * ([.reaction, .darts].contains(self) ? 200 : 100) }
    var arcadeName: String? {
        switch self {
        case .stars: return "Stars"
        case .reaction: return "Reaction"
        case .darts: return "Darts"
        default: return nil
        }
    }
    var instructions: String {
        switch self {
        case .target: return "Tap the moving round’s target quickly. The centre earns the most points."
        case .arm: return "Tap when the marker crosses the centre of the green zone."
        case .goal: return "Tap inside the goal, away from the moving keeper. Corners are worth 100."
        case .reaction: return "Tap when the board turns green. Early taps lose the round."
        case .darts: return "Tap once to set the vertical line, then again for the horizontal line. Aim for the centre."
        case .stars: return "Drop a star in any lane. Connect four stars across, down or diagonally."
        default: return ""
        }
    }
}

struct DayPost: Equatable {
    let kind: DayActivity
    let key: String
    let reply: Bool
    let value: String

    var text: String {
        let mark = reply ? "Reply" : (kind.game ? "Challenge" : "Invitation")
        let header = kind.rawValue + " · " + mark
        let detail = kind.game ? "\(value) / \(kind.maxScore) points" : value
        if let mode = kind.arcadeName {
            let action = reply ? "Play" : "Open"
            let line = kind == .stars ? "Move \(value.count) · lane \(String(value.suffix(1)))" : detail
            return "\(header)\n\(line)\nVA1 \(mode) \(key) \(action) - \(value)"
        }
        return "\(header)\n\(detail)\nVX1 \(key)"
    }

    static func parse(_ text: String) -> DayPost? {
        guard (25...220).contains(text.utf8.count) else { return nil }
        let lines = text.components(separatedBy: "\n")
        guard lines.count == 3, let name = lines[0].components(separatedBy: " · ").first,
              let kind = DayActivity(rawValue: name) else { return nil }
        let reply = lines[0].hasSuffix(" · Reply")
        let tokens = lines[2].components(separatedBy: " ")
        let key: String
        let value: String
        if kind.arcadeName != nil {
            guard tokens.count == 6 else { return nil }
            key = tokens[2]
            value = tokens[5]
        } else {
            guard tokens.count == 2 else { return nil }
            key = tokens[1]
            value = kind.game ? String(lines[1].prefix(while: { $0 != " " })) : lines[1]
        }
        guard DayRules.validKey(key) else { return nil }
        if kind == .stars {
            guard DayBoard(moves: value) != nil, (reply ? value.count > 1 : value.count == 1) else { return nil }
        } else if kind.game {
            guard let points = Int(value), String(points) == value, (0...kind.maxScore).contains(points) else { return nil }
        } else {
            guard reply ? kind.answers.contains(value) : DayRules.title(value) else { return nil }
        }
        let post = DayPost(kind: kind, key: key, reply: reply, value: value)
        return post.text.utf8.elementsEqual(text.utf8) ? post : nil
    }
}

struct DayBoard: Equatable {
    private(set) var cells = Array(repeating: 0, count: 36)
    private(set) var moves = ""
    private(set) var winner: Int?
    var next: Int { moves.count % 2 + 1 }
    var over: Bool { winner != nil || moves.count >= 36 }

    init() {}
    init?(moves: String) {
        guard (1...36).contains(moves.utf8.count) else { return nil }
        for code in moves.utf8 {
            guard (49...54).contains(code), drop(Int(code) - 49) else { return nil }
        }
    }

    @discardableResult
    mutating func drop(_ column: Int) -> Bool {
        guard !over, (0..<6).contains(column),
              let row = (0...5).reversed().first(where: { cells[$0 * 6 + column] == 0 }) else { return false }
        let player = next
        cells[row * 6 + column] = player
        moves += String(column + 1)
        for (dx, dy) in [(1,0), (0,1), (1,1), (1,-1)] {
            var count = 1
            for direction in [1,-1] {
                for step in 1...3 {
                    let x = column + direction * dx * step
                    let y = row + direction * dy * step
                    guard (0...5).contains(x), (0...5).contains(y), cells[y * 6 + x] == player else { break }
                    count += 1
                }
            }
            if count >= 4 { winner = player }
        }
        return true
    }
}

struct DayRound: Identifiable {
    let id: String
    let root: DayPost
    let own: Bool
    var mine: String?
    var theirs: String?
    var board = DayBoard()
    var myMove: Bool { !board.over && (board.next == 1) == own }

    static func collect(_ messages: [DayEvent]) -> [DayRound] {
        var seen = Set<String>()
        let parsed = messages.compactMap { event -> (DayEvent, DayPost)? in
            guard seen.insert(event.id).inserted, let post = DayPost.parse(event.text) else { return nil }
            return (event, post)
        }
        let all = Dictionary(grouping: parsed, by: { $0.1.key })
        var rounds = [DayRound]()
        for (event, root) in parsed where !root.reply {
            guard let entries = all[root.key], entries.filter({ !$0.1.reply }).count == 1 else { continue }
            var round = DayRound(id: event.id, root: root, own: event.own)
            for (line, post) in entries.drop(while: { $0.0.id != event.id }) where post.kind == root.kind {
                if post.kind == .stars {
                    guard line.own == round.myMove, post.value.hasPrefix(round.board.moves),
                          post.value.count == round.board.moves.count + 1,
                          let board = DayBoard(moves: post.value) else { continue }
                    round.board = board
                } else if post.reply || post.kind.game {
                    if line.own {
                        if !post.kind.game || round.mine == nil { round.mine = post.value }
                    } else if !post.kind.game || round.theirs == nil { round.theirs = post.value }
                }
            }
            rounds.append(round)
        }
        return rounds.reversed()
    }
}

/// Android uses java.util.Random to make a shared course. This generator is
/// only for arcade positions. IDs and all private keys use system randomness.
private struct DayGameSequence {
    private var state: UInt64
    private static let mask: UInt64 = (1 << 48) - 1
    init(seed: Int64) { state = (UInt64(bitPattern: seed) ^ 0x5deece66d) & Self.mask }
    mutating func next(_ bits: Int) -> UInt64 {
        state = (state &* 0x5deece66d &+ 11) & Self.mask
        return state >> (48 - bits)
    }
    mutating func unit() -> Float { Float(next(24)) / 16_777_216 }
    mutating func cue() -> Int {
        var usable = next(31)
        while usable >= (1 << 31) / 1550 * 1550 { usable = next(31) }
        return 950 + Int(usable % 1550)
    }
}

struct DayCourse {
    let kind: DayActivity
    let turn: Int
    let phase: Float
    let height: Float
    let cue: Int

    init(kind: DayActivity, key: String, turn: Int) {
        self.kind = kind
        self.turn = turn
        if let name = kind.arcadeName {
            let path = "\(name)-\(turn)/\(key)"
            let seed = path.utf16.reduce(Int64(7)) { ($0 &* 101) &+ Int64($1) }
            var sequence = DayGameSequence(seed: seed)
            cue = sequence.cue()
            phase = sequence.unit() * 6.28
            height = 0
        } else {
            let hash = key.utf16.reduce(Int32(0)) { ($0 &* 31) &+ Int32($1) }
            var sequence = DayGameSequence(seed: Int64((hash &* 31) &+ Int32(turn * 7919)))
            cue = 0
            phase = sequence.unit()
            height = sequence.unit()
        }
    }

    var limit: Int { kind == .reaction ? cue + 1700 : kind == .darts ? 8500 : 5000 }
    var radius: Float { 0.115 - Float(turn) * 0.004 }
    var targetY: Float { 0.2 + height * 0.6 }
    func horizontal(_ elapsed: Int) -> Float {
        if kind == .target { return 0.16 + 0.68 * phase }
        let period = Float((kind == .arm ? 1770 : 2190) - turn * 145)
        let progress = (Float(max(0, elapsed)).truncatingRemainder(dividingBy: period) / period + phase)
            .truncatingRemainder(dividingBy: 1)
        let swing = 1 - abs(2 * progress - 1)
        return kind == .arm ? 0.08 + 0.84 * swing : 0.19 + 0.62 * swing
    }
    func dart(_ elapsed: Int, vertical: Bool) -> Float {
        let period = Float(2080 - 160 * turn)
        let angle = phase + (vertical ? 2.3 : 0) + 6.283185 * Float(elapsed) / period
        return 0.5 + 0.405 * sin(angle) * (vertical ? 0.73 : 1)
    }
    func score(_ elapsed: Int, x: Float, y: Float, first: Int? = nil) -> Int {
        guard (0..<limit).contains(elapsed), (0...1).contains(x), (0...1).contains(y) else { return 0 }
        switch kind {
        case .reaction:
            let wait = elapsed - cue
            return wait < 0 ? 0 : max(0, min(200, Int((200 - Float(wait - 145) * 0.32).rounded())))
        case .darts:
            guard let first, (0...elapsed).contains(first) else { return 0 }
            let distance = hypot(dart(first, vertical: false) - 0.5, dart(elapsed, vertical: true) - 0.5)
            return max(0, 200 - Int(distance / 0.057) * 40)
        case .target:
            let distance = hypot(x - horizontal(elapsed), (y - targetY) / 1.5) / radius
            if distance > 1 { return 0 }
            return Int((100 - 65 * distance - Float(min(3000, elapsed)) / 150).rounded())
        case .arm:
            return max(0, Int((100 - abs(horizontal(elapsed) - 0.5) * 300).rounded()))
        case .goal:
            guard (0.1...0.9).contains(x), (0.13...0.73).contains(y),
                  abs(x - horizontal(elapsed)) > 0.105 else { return 0 }
            return (x < 0.24 || x > 0.76) && (y < 0.32 || y > 0.54) ? 100 : 65
        default: return 0
        }
    }
}
