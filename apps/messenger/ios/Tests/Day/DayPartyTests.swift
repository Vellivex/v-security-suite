// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class DayPartyTests: XCTestCase {
    private let key = "cd5e007341c35ab9"

    private func line(_ history: String) throws -> DayChess {
        try history.split(separator:" ").reduce(DayChess()) { position, word in
            try XCTUnwrap(position.play(String(word)))
        }
    }

    func testInitialChessTreeAndCheckmate() throws {
        func perft(_ board: DayChess,_ depth: Int) throws -> Int {
            var total = 0
            for origin in board.board.indices where board.mine(origin) {
                let targets = board.destinations(origin)
                if depth == 1 { total += targets.count; continue }
                for to in targets {
                    let move = DayChess.tile(origin) + DayChess.tile(to)
                    total += try perft(XCTUnwrap(board.play(move)),depth-1)
                }
            }
            return total
        }
        XCTAssertEqual(try perft(DayChess(),1),20)
        XCTAssertEqual(try perft(DayChess(),2),400)
        XCTAssertEqual(try perft(DayChess(),3),8902)
        let end = try line("f2f3 e7e5 g2g4 d8h4")
        XCTAssertTrue(end.check)
        XCTAssertEqual(end.outcome,"Black wins · checkmate")
        XCTAssertNil(end.play("b1a3"))
        for illegal in ["e1g1","e2e4q","e7e5","a1a8","e5","k9g5","e2e4\n"] { XCTAssertNil(DayChess().play(illegal)) }
    }

    func testCastleEnPassantPromotionAndDraw() throws {
        let castle = try line("e2e4 e7e5 g1f3 b8c6 f1e2 g8f6 e1g1")
        XCTAssertEqual(castle.name(61),"White Rook")
        XCTAssertEqual(castle.name(62),"White King")
        let ep = try line("e2e4 a7a6 e4e5 d7d5 e5d6")
        XCTAssertEqual(ep.name(19),"White Pawn")
        XCTAssertEqual(ep.name(27),"Empty")
        XCTAssertNil(try line("e2e4 a7a6 e4e5 d7d5 h2h3 h7h6").play("e5d6"))
        let promotion = try line("a2a4 h7h5 a4a5 h5h4 a5a6 h4h3 a6b7 h3g2")
        XCTAssertNil(promotion.play("b7a8"))
        XCTAssertNil(promotion.play("b7a8k"))
        XCTAssertEqual(promotion.play("b7a8n")?.name(0),"White Knight")
        let draw = try line("g1f3 g8f6 f3g1 f6g8 g1f3 g8f6 f3g1 f6g8")
        XCTAssertEqual(draw.outcome,"Draw · repetition")
        XCTAssertNil(draw.play("e2e4"))
    }

    private func post(_ kind: DayActivity,_ value: String, reply: Bool = false,
                      special: DaySpecial? = nil) -> DayPost {
        DayPost(kind:kind,key:key,reply:reply,value:value,special:special)
    }
    private func event(_ id: String,_ fromMe: Bool,_ p: DayPost) -> DayEvent {
        DayEvent(id:id,own:fromMe,text:p.text)
    }

    func testChessRequiresStrictlyExtendedTwoSidedHistory() throws {
        let root = post(.chess,"f2f3")
        let reply = post(.chess,"f2f3.e7e5",reply:true)
        XCTAssertEqual(root.text,"Chess · Challenge\nMove 1 · f2f3\nVA1 Chess \(key) Open - f2f3")
        XCTAssertFalse(DayRound.accepts(post(.chess,"f2f5"),events:[]))
        let first = event("a",true,root)
        XCTAssertFalse(DayRound.accepts(reply,events:[first]))
        let second = event("b",false,reply)
        let mine = post(.chess,"f2f3.e7e5.g2g4",reply:true)
        XCTAssertTrue(DayRound.accepts(mine,events:[first,second]))
        XCTAssertFalse(DayRound.accepts(post(.chess,"e2e4.e7e5.g2g4",reply:true),events:[first,second]))
        let third = event("c",true,mine)
        let final = event("d",false,post(.chess,"f2f3.e7e5.g2g4.d8h4",reply:true))
        let match = try XCTUnwrap(DayRound.collect([first,second,third,final]).first)
        XCTAssertEqual(match.chessEnd,"Black wins · checkmate")
        XCTAssertFalse(match.myMove)
        XCTAssertFalse(DayChess.validLine(String(repeating:"a1a3.",count:240)+"b1a3"))
    }

    func testDrawingsRejectEmptyDuplicateAndSelfVotes() {
        let tiles: Set<Int> = [0,3,21,255]
        let sketch = DayTable.sketch(tiles)
        XCTAssertEqual(DayTable.cells(sketch),tiles)
        XCTAssertNil(DayTable.cells(DayTable.sketch([])))
        XCTAssertNil(DayTable.cells(String(repeating:"A",count:64)))
        let root = event("a",false,post(.sketch,sketch))
        let mySketch = DayTable.sketch([12,22,34])
        let mine = event("b",true,post(.sketch,mySketch,reply:true))
        let otherVote = post(.sketch,sketch,reply:true,special:.vote)
        XCTAssertFalse(DayRound.accepts(post(.sketch,sketch,reply:true),events:[root]))
        XCTAssertFalse(DayRound.accepts(post(.sketch,mySketch,reply:true,special:.vote),events:[root,mine]))
        XCTAssertTrue(DayRound.accepts(otherVote,events:[root,mine]))
        XCTAssertFalse(DayRound.accepts(otherVote,events:[root,mine,event("c",true,otherVote)]))
    }

    func testHostCanRevealExactlyOnceAfterPredictions() {
        let root = event("a",true,post(.friends,"?"))
        let answer = post(.friends,"01211",reply:true,special:.reveal)
        let guess = event("b",false,post(.friends,"01210",reply:true))
        XCTAssertFalse(DayRound.accepts(answer,events:[root]))
        XCTAssertTrue(DayRound.accepts(answer,events:[root,guess]))
        let fake = event("c",false,answer)
        XCTAssertNil(DayRound.collect([root,guess,fake]).first?.reveal)
        let real = event("d",true,answer)
        XCTAssertFalse(DayRound.accepts(answer,events:[root,guess,real]))
        XCTAssertEqual(DayRound.collect([root,guess,fake,real]).first?.reveal,"01211")
        XCTAssertNil(DayPost.parse(post(.friends,"01213",reply:true).text))
        XCTAssertNil(DayPost.parse(post(.either,"0",reply:true,special:.reveal).text))
    }

    func testRoomPuzzlesAndPartyOptions() throws {
        var events = [DayEvent](), history = ""
        for turn in 0..<4 {
            let puzzle = try XCTUnwrap(DayTable.lock(key,turn))
            let answer = try XCTUnwrap(puzzle.options.firstIndex(of:puzzle.correct))
            let wrong = post(.escape,history + String((answer+1)%4),reply:turn>0)
            XCTAssertFalse(DayRound.accepts(wrong,events:events))
            history += String(answer)
            let next = post(.escape,history,reply:turn>0)
            XCTAssertTrue(DayRound.accepts(next,events:events))
            events.append(event(String(turn),turn%2 == 0,next))
        }
        XCTAssertEqual(DayRound.collect(events).first?.history,history)
        XCTAssertEqual(DayRound.collect(events).first?.myMove,false)
        XCTAssertNil(DayTable.lock(key,4))
        XCTAssertEqual(DayTable.friendship(key).count,5)
        XCTAssertEqual(DayTable.options(.dare,key).last,"Pass")
        XCTAssertNil(DayPost.parse(post(.either,"2").text))
        XCTAssertEqual(DayPost.parse(post(.dare,"2").text)?.result,"Pass")
    }
}
