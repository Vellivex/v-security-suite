// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Reconstruct only legal moves from the agreed starting position. Chess
/// notation on the wire is lowercase coordinate pairs with optional promotion.
struct DayChess {
    private(set) var board = Array("rnbqkbnrpppppppp................................PPPPPPPPRNBQKBNR".utf8)
    private(set) var white = true
    private var rights = 15
    private var passant = -1
    private var quiet = 0
    private var repeats = [String:Int]()
    private static let pieces = Array("KQRBNPkqrbnp".utf8)
    private static let glyphs = Array("♔♕♖♗♘♙♚♛♜♝♞♟")
    private static let names = ["King","Queen","Rook","Bishop","Knight","Pawn"]

    static func tile(_ i: Int) -> String {
        guard (0..<64).contains(i) else { return "" }
        return String(UnicodeScalar(UInt8(97 + i%8))) + String(8-i/8)
    }
    func glyph(_ i: Int) -> String {
        guard let n = Self.pieces.firstIndex(of:board[i]) else { return "" }
        return String(Self.glyphs[n])
    }
    func name(_ i: Int) -> String {
        guard let n = Self.pieces.firstIndex(of:board[i]) else { return "Empty" }
        return (n < 6 ? "White " : "Black ") + Self.names[n%6]
    }
    func mine(_ i: Int) -> Bool { board.indices.contains(i) && board[i] != 46 && (board[i] < 97) == white }
    var side: String { white ? "White" : "Black" }
    var check: Bool { checked(white) }
    private func checked(_ colour: Bool) -> Bool {
        guard let king = board.firstIndex(of:colour ? 75 : 107) else { return true }
        return attacked(king,by:!colour)
    }
    private func attacked(_ square: Int,by colour: Bool) -> Bool {
        for from in board.indices where board[from] != 46 && (board[from] < 97) == colour {
            if strikes(from,square) { return true }
        }
        return false
    }

    private func clear(_ from: Int,_ to: Int) -> Bool {
        let delta = (to%8 - from%8).signum() + 8 * (to/8 - from/8).signum()
        var i = from + delta
        while i != to {
            if board[i] != 46 { return false }
            i += delta
        }
        return true
    }
    private func strikes(_ from: Int,_ to: Int) -> Bool {
        guard from != to else { return false }
        let x = to%8 - from%8, y = to/8 - from/8
        let straight = x*y == 0, diagonal = abs(x) == abs(y)
        switch board[from] | 32 {
        case 112: return abs(x) == 1 && y == (board[from] == 80 ? -1 : 1)
        case 110: return abs(x*y) == 2
        case 107: return max(abs(x),abs(y)) == 1
        case 98: return diagonal && clear(from,to)
        case 114: return straight && clear(from,to)
        case 113: return (straight || diagonal) && clear(from,to)
        default: return false
        }
    }

    private func rookForCastle(_ from: Int,_ to: Int) -> Int? {
        guard from == (white ? 60 : 4), abs(from-to) == 2 else { return nil }
        let right = to > from
        let bit = (right ? 1 : 2) * (white ? 1 : 4)
        let rook = from + (right ? 3 : -4)
        guard rights & bit != 0, board[rook] == (white ? 82 : 114),
              clear(from,rook), !check, !attacked((from+to)/2,by:!white) else { return nil }
        return rook
    }

    func promotes(_ from: Int,_ to: Int) -> Bool {
        board.indices.contains(from) && board.indices.contains(to) &&
            board[from] | 32 == 112 && (to/8 == 0 || to/8 == 7)
    }
    private func tryMove(_ from: Int,_ to: Int, promote: UInt8 = 113) -> Self? {
        guard mine(from), board.indices.contains(to), !mine(to), board[to] | 32 != 107 else { return nil }
        let piece = board[from], capture = board[to] != 46
        let pawn = piece | 32 == 112, king = piece | 32 == 107
        let step = white ? -8 : 8
        let leap = pawn && from/8 == (white ? 6 : 1) && to == from + step * 2 &&
            !capture && board[from+step] == 46
        let ep = pawn && to == passant && !capture && strikes(from,to) && board[to-step] == (white ? 112 : 80)
        let castle = king ? rookForCastle(from,to) : nil
        if pawn {
            guard leap || ep || (to == from+step && !capture) || (capture && strikes(from,to)) else { return nil }
        } else if castle == nil && !strikes(from,to) { return nil }
        var next = self
        next.board[from] = 46
        next.board[to] = promotes(from,to) ? (white ? promote-32 : promote) : piece
        if ep { next.board[to-step] = 46 }
        if let rook = castle {
            next.board[(from+to)/2] = board[rook]
            next.board[rook] = 46
        }
        if king { next.rights &= white ? 12 : 3 }
        for (bit,corner) in [63,56,7,0].enumerated() where from == corner || to == corner {
            next.rights &= ~(1 << bit)
        }
        next.passant = leap ? from + step : -1
        next.white.toggle()
        next.quiet = capture || pawn ? 0 : quiet + 1
        return next.checked(white) ? nil : next
    }
    func destinations(_ from: Int) -> [Int] {
        guard mine(from) else { return [] }
        return board.indices.filter { tryMove(from,$0) != nil }
    }
    private var signature: String {
        var ep = -1
        if passant >= 0 {
            let origin = passant + (white ? 8 : -8)
            for i in [origin-1,origin+1] where board.indices.contains(i) && board[i] | 32 == 112 {
                if tryMove(i,passant) != nil { ep = passant }
            }
        }
        return String(decoding:board,as:UTF8.self) + "/\(white)/\(rights)/\(ep)"
    }
    private var draw: String? {
        let pieces = board.indices.filter { board[$0] != 46 && board[$0] | 32 != 107 }
        if pieces.isEmpty || (pieces.count == 1 && board[pieces[0]] | 32 == 110) ||
            (pieces.allSatisfy { board[$0] | 32 == 98 } && Set(pieces.map { ($0%8+$0/8)%2 }).count == 1) {
            return "Draw · insufficient material"
        }
        if quiet >= 100 { return "Draw · fifty moves" }
        if repeats[signature,default:0] >= 2 { return "Draw · repetition" }
        return nil
    }
    var outcome: String? {
        for from in board.indices where mine(from) {
            if board.indices.contains(where:{ tryMove(from,$0) != nil }) { return draw }
        }
        if !check { return "Draw · stalemate" }
        return white ? "Black wins · checkmate" : "White wins · checkmate"
    }

    static func validMove(_ move: Substring) -> Bool {
        let bytes = Array(move.utf8)
        return (4...5).contains(bytes.count) && (97...104).contains(bytes[0]) && (49...56).contains(bytes[1]) &&
            (97...104).contains(bytes[2]) && (49...56).contains(bytes[3]) &&
            (bytes.count == 4 || "qrbn".utf8.contains(bytes[4]))
    }
    static func validLine(_ line: String) -> Bool {
        guard (4...1439).contains(line.utf8.count) else { return false }
        let moves = line.split(separator:".",omittingEmptySubsequences:false)
        return moves.count <= 240 && moves.allSatisfy(validMove)
    }
    func play(_ move: String) -> Self? {
        guard Self.validMove(move[...]) else { return nil }
        let bytes = Array(move.utf8)
        func square(_ n: Int) -> Int { (56-Int(bytes[n+1])) * 8 + Int(bytes[n])-97 }
        let from = square(0), to = square(2)
        guard promotes(from,to) == (bytes.count == 5),
              var next = tryMove(from,to,promote:bytes.count == 5 ? bytes[4] : 113), draw == nil else { return nil }
        if next.quiet == 0 { next.repeats = [:] }
        else { next.repeats[signature,default:0] += 1 }
        return next
    }
}
