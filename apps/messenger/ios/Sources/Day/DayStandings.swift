// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

extension DayActivity {
    var scored: Bool { game && !table && self != .stars }

    func points(_ value: String,course: String) -> Int? {
        guard scored else { return nil }
        let parts = value.components(separatedBy:".")
        guard parts.count == (self == .cup ? 3 : 1) else { return nil }
        var result = 0
        for field in parts {
            let limit = self == .draw ? 31 : min(1000,maxScore)
            guard let score = Int(field), String(score) == field, (0...limit).contains(score) else { return nil }
            result += score
        }
        return self == .draw ? DayTable.hand(course,mask:result).rank : result
    }
}

extension DayRound {
    enum Result { case won, lost, drawn }
    var result: Result? {
        let kind = root.kind
        if kind == .chess || kind == .stars {
            let first: Bool
            if kind == .chess {
                guard let end = chessEnd else { return nil }
                if end.hasPrefix("Draw") { return .drawn }
                first = end.hasPrefix("White")
            } else {
                guard board.over else { return nil }
                guard let winner = board.winner else { return .drawn }
                first = winner == 1
            }
            return first == own ? .won : .lost
        }
        guard let mine, let theirs,
              let me = kind.points(mine,course:root.course), let contact = kind.points(theirs,course:root.course)
        else { return nil }
        return me == contact ? .drawn : me > contact ? .won : .lost
    }
}

/// A temporary scoreboard on one phone. Players share one course, with no
/// Matrix identifiers and no saving of a group roster or expiring messages.
struct DayTournament: Identifiable {
    struct Entry: Identifiable {
        let id: Int
        let points: Int
        let label: String
    }
    let id = UUID()
    let key: String
    let kind: DayActivity
    let players: Int
    private(set) var entries = [Entry]()
    init?(kind: DayActivity, players: Int, key: String = DayRules.key()) {
        guard kind.scored, (2...8).contains(players), DayRules.validKey(key) else { return nil }
        self.kind = kind
        self.players = players
        self.key = key
    }
    var over: Bool { entries.count >= players }
    var table: [Entry] {
        entries.sorted { a,b in a.points == b.points ? a.id < b.id : a.points > b.points }
    }
    @discardableResult mutating func add(_ result: String,player: Int) -> Bool {
        guard !over, player == entries.count + 1, let points = kind.points(result,course:key) else { return false }
        let label = DayPost(kind:kind,key:key,reply:false,value:result).result
        entries.append(Entry(id:player,points:points,label:label))
        return true
    }
}
