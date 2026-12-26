// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum DayActivity: String, CaseIterable, Identifiable {
    case target = "Target range", arm = "Arm wrestling", goal = "Penalty shootout"
    case reaction = "Reaction sprint", darts = "Darts", stars = "Four in a row"
    case box = "Boxing", pool = "Pool", bowl = "Bowling", golf = "Golf", reel = "Fishing"
    case shift = "Drag racing", fleet = "Naval search", hockey = "Air hockey", putt = "Mini golf"
    case draw = "Five-card poker", trivia = "General knowledge", cup = "Group tournament"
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
        case .box: return "figure.boxing"
        case .pool: return "8.circle"
        case .bowl: return "figure.bowling"
        case .golf: return "figure.golf"
        case .reel: return "fish"
        case .shift: return "car.fill"
        case .fleet: return "sailboat"
        case .hockey: return "hockey.puck"
        case .putt: return "flag.checkered"
        case .draw: return "suit.spade"
        case .trivia: return "questionmark.bubble"
        case .cup: return "trophy"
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
    var maxScore: Int { self == .cup ? 3000 : arcadeName == nil ? rounds * 100 : 1000 }
    var arcadeName: String? {
        switch self {
        case .stars: return "Stars"
        case .reaction: return "Reaction"
        case .darts: return "Darts"
        case .box: return "Box"
        case .pool: return "Pool"
        case .bowl: return "Bowl"
        case .golf: return "Golf"
        case .reel: return "Reel"
        case .shift: return "Shift"
        case .fleet: return "Fleet"
        case .hockey: return "Hockey"
        case .putt: return "Putt"
        case .draw: return "Draw"
        case .trivia: return "Trivia"
        case .cup: return "Cup"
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
        case .box: return "Wait for the opening. Tap the cyan circle or duck below the ropes when the gloves turn red."
        case .pool: return "Tap to send the white ball along that line. Clip the orange ball into the glowing pocket."
        case .bowl: return "Tap a starting lane, then tap again when the moving guide lines up with the head pin."
        case .golf: return "Tap a landing spot. Allow for the wind shown by the arrow."
        case .reel: return "Wait for a bite, tap once, then tap again as the marker crosses the cyan band."
        case .shift: return "Launch on green, then tap once per gear as the marker reaches the cyan band."
        case .fleet: return "Find seven boat tiles in 14 scans. Numbers count nearby boat tiles including diagonals."
        case .hockey: return "Drag the cyan paddle. Score in the top goal for 200 or defend for 12 seconds for 80."
        case .putt: return "Tap either side to bank off the rail at that height. Avoid the sand and aim for the cup."
        case .draw: return "Select the cards to keep, then draw once. No money or prizes."
        case .trivia: return "Answer five questions. Each correct answer earns 200 points."
        case .cup: return "Complete reaction sprint, darts and a quiz. All three results count."
        case .stars: return "Drop a star in any lane. Connect four stars across, down or diagonally."
        default: return ""
        }
    }
}

struct DayPost: Equatable, CustomStringConvertible {
    var description: String { "Private activity" }
    let kind: DayActivity
    let key: String
    let reply: Bool
    let value: String
    var day = "-"
    var course: String { day == "-" ? key : "daily-" + day }
    var label: String {
        guard day.count == 8 else { return kind.rawValue }
        return kind.rawValue + " · Daily " + day.suffix(2) + "/" + day.dropFirst(4).prefix(2) + "/" + day.prefix(4)
    }
    var result: String {
        if kind == .draw { return DayTable.hand(course,mask:Int(value) ?? 0).name }
        if kind == .cup {
            let sum = value.split(separator:".").compactMap { Int($0) }.reduce(0,+)
            return "Three events · \(sum) / 3000"
        }
        return kind.game ? "\(value) / \(kind.maxScore) points" : value
    }

    var text: String {
        let mark = reply ? "Reply" : (kind.game ? "Challenge" : "Invitation")
        let header = label + " · " + mark
        let detail = result
        if let mode = kind.arcadeName {
            let action = reply ? "Play" : "Open"
            let line = kind == .stars ? "Move \(value.count) · lane \(String(value.suffix(1)))" : detail
            return "\(header)\n\(line)\nVA1 \(mode) \(key) \(action) \(day) \(value)"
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
        var day = "-"
        if kind.arcadeName != nil {
            guard tokens.count == 6 else { return nil }
            key = tokens[2]
            day = tokens[4]
            guard day == "-" || DayTable.daily(day) == kind else { return nil }
            value = tokens[5]
        } else {
            guard tokens.count == 2 else { return nil }
            key = tokens[1]
            value = kind.game ? String(lines[1].prefix(while: { $0 != " " })) : lines[1]
        }
        guard DayRules.validKey(key) else { return nil }
        if kind == .stars {
            guard DayBoard(moves: value) != nil, (reply ? value.count > 1 : value.count == 1) else { return nil }
        } else if kind == .draw {
            guard let held = Int(value), (0...31).contains(held), String(held) == value else { return nil }
        } else if kind == .cup {
            let fields = value.components(separatedBy:".")
            guard fields.count == 3, fields.allSatisfy({ field in
                guard let points = Int(field) else { return false }
                return (0...1000).contains(points) && String(points) == field
            }) else { return nil }
        } else if kind.game {
            guard let points = Int(value), String(points) == value, (0...kind.maxScore).contains(points) else { return nil }
        } else {
            guard reply ? kind.answers.contains(value) : DayRules.title(value) else { return nil }
        }
        let post = DayPost(kind: kind, key: key, reply: reply, value: value,day:day)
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

    static func accepts(_ post: DayPost, events: [DayEvent]) -> Bool {
        guard DayPost.parse(post.text) == post else { return false }
        if !post.reply { return !events.contains { DayPost.parse($0.text)?.key == post.key } }
        guard let round = collect(events).first(where:{ $0.root.key == post.key }),
              round.root.kind == post.kind, round.root.day == post.day else { return false }
        if post.kind == .stars {
            return round.myMove && post.value.count == round.board.moves.count + 1 &&
                post.value.hasPrefix(round.board.moves)
        }
        return !post.kind.game || round.mine == nil
    }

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
            for (line, post) in entries.drop(while: { $0.0.id != event.id }) where post.kind == root.kind && post.day == root.day {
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
struct DayGameSequence {
    private var state: UInt64
    private static let mask: UInt64 = (1 << 48) - 1
    init(seed: Int64) { state = (UInt64(bitPattern: seed) ^ 0x5deece66d) & Self.mask }
    mutating func next(_ bits: Int) -> UInt64 {
        state = (state &* 0x5deece66d &+ 11) & Self.mask
        return state >> (48 - bits)
    }
    mutating func unit() -> Float { Float(next(24)) / 16_777_216 }
    init(_ key: String,_ part: String) {
        let path = part + "/" + key
        self.init(seed:path.utf16.reduce(Int64(7)) { ($0 &* 101) &+ Int64($1) })
    }
    mutating func bound(_ n: Int) -> Int {
        precondition((1...Int(Int32.max)).contains(n))
        let count = UInt64(n)
        if n.nonzeroBitCount == 1 { return Int((count * next(31)) >> 31) }
        var usable = next(31)
        while usable >= (1 << 31) / count * count { usable = next(31) }
        return Int(usable % count)
    }
    mutating func cue() -> Int { 950 + bound(1550) }
    mutating func span(_ start: Int,_ end: Int) -> Float { Float(start + bound(end - start + 1)) }
    mutating func sign() -> Float { next(1) == 1 ? 1 : -1 }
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
            var sequence = DayGameSequence(key,"\(name)-\(turn)")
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
