// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class DayTests: XCTestCase {
    private let key = "0123456789abcdef"

    func testPlannerRejectsCorruptAndConflictingSaves() throws {
        let local = DayEntry(title: "Weekend", rows: [DayCheck(name: "Milk")])
        var book = DayArchive()
        try book.update(local, replacing: nil)
        XCTAssertThrowsError(try book.update(local, replacing: nil))
        let encoded = try book.encode()
        XCTAssertEqual(try DayArchive.decode(encoded), book)
        XCTAssertThrowsError(try DayArchive.decode(Data(encoded.dropLast())))
        var changed = local
        changed.toggle()
        try book.update(changed, replacing: local)
        XCTAssertThrowsError(try book.update(local, replacing: local))
        XCTAssertTrue(book.entries.first?.complete == true)
        changed.rows.append(DayCheck(name: "MILK"))
        XCTAssertFalse(changed.valid)
    }

    func testPrivateHabitsNeverShareAndOneCheckPerDate() {
        var habit = DayEntry(category: .habit, title: "Walk")
        let now = Date()
        habit.toggle(at: now)
        XCTAssertEqual(habit.checkIns.count, 1)
        XCTAssertNil(DayPlanPost.share(habit))
        habit.toggle(at: now)
        XCTAssertTrue(habit.checkIns.isEmpty)
    }

    func testAndroidPlanRowsAndIndependentChanges() throws {
        let list = DayEntry(category: .shopping, title: "Weekend",
                            rows: [DayCheck(name: "Milk", assignee: "Me"), DayCheck(name: "Bread")], pinned: true)
        let post = try XCTUnwrap(DayPlanPost.share(list, key: key))
        XCTAssertEqual(post.text, "Shopping · Weekend\n☐ Milk\n↳ For Me\n☐ Bread\nVP1 \(key)")
        XCTAssertFalse(post.text.contains(list.id.uuidString))
        var changed = list.rows
        changed[1].checked = true
        let first = try XCTUnwrap(post.delta(changed))
        XCTAssertEqual(first.text, "Shopping update · Weekend\n☑ Bread\nVP1 \(key)")
        let second = "Shopping update · Weekend\n☑ Milk\n↳ For Me\nVP1 \(key)"
        func line(_ id: String, _ text: String) -> DayEvent { DayEvent(id: id, own: id == "1", text: text) }
        let rows = [line("0", second), line("1", post.text), line("2", first.text), line("3", second)]
        let merged = try XCTUnwrap(DaySharedPlan.collect(rows).first?.post.privateCopy())
        XCTAssertTrue(merged.complete)
        XCTAssertNotEqual(merged.id, list.id)
        XCTAssertFalse(merged.pinned)
        XCTAssertTrue(DaySharedPlan.collect(rows + [line("4", post.text)]).isEmpty)
        XCTAssertTrue(DaySharedPlan.collect([line("5", second)]).isEmpty)
        XCTAssertNil(post.delta([changed[0]]))
        XCTAssertNil(DayPlanPost.parse(post.text + "\nextra"))
        XCTAssertNil(DayPlanPost.parse(post.text.replacingOccurrences(of: "Bread", with: "milk")))
    }

    func testDatedShareMaintainsInstantAndDoesNotCopyLocalFlags() throws {
        let source = DayEntry(category: .meeting, title: "Check-in", date: Date(timeIntervalSince1970: 1_900_000_000),
                              note: "Room 4\nMorning", done: true, pinned: true)
        let post = try XCTUnwrap(DayPlanPost.share(source))
        let copy = try XCTUnwrap(DayPlanPost.parse(post.text)?.privateCopy())
        XCTAssertEqual(copy.date, source.date)
        XCTAssertEqual(copy.note, source.note)
        XCTAssertFalse(copy.done || copy.pinned)
        XCTAssertNil(DayPlanPost.parse(post.text.replacingOccurrences(of: "Check-in", with: "Report\u{202e}")))
    }

    func testOriginalCourseMatchesAndroidSeedAndRejectsLateShots() {
        let target = DayCourse(kind: .target, key: key, turn: 0)
        XCTAssertEqual(target.horizontal(0), 0.22676650, accuracy: 0.00001)
        XCTAssertEqual(target.targetY, 0.62501448, accuracy: 0.00001)
        XCTAssertEqual(target.score(0, x: target.horizontal(0), y: target.targetY), 100)
        XCTAssertEqual(target.score(5_000, x: target.horizontal(0), y: target.targetY), 0)
        let reaction = DayCourse(kind: .reaction, key: key, turn: 3)
        XCTAssertEqual(reaction.cue, 1071)
        XCTAssertEqual(reaction.score(1070, x: 0.5, y: 0.5), 0)
        XCTAssertEqual(reaction.score(1200, x: 0.5, y: 0.5), 200)
        let darts = DayCourse(kind: .darts, key: key, turn: 0)
        XCTAssertEqual(darts.phase, 3.28134799, accuracy: 0.00001)
        XCTAssertEqual(darts.score(500, x: 0.5, y: 0.5, first: 800), 0)
    }

    func testAndroidGameHeadersBoundsAndMessageOwnership() throws {
        let first = DayPost(kind: .target, key: key, reply: false, value: "475")
        let other = DayPost(kind: .target, key: key, reply: true, value: "650")
        XCTAssertEqual(first.text, "Target range · Challenge\n475 / 800 points\nVX1 \(key)")
        let arcade = DayPost(kind: .reaction, key: key, reply: false, value: "720")
        XCTAssertEqual(arcade.text, "Reaction sprint · Challenge\n720 / 1000 points\nVA1 Reaction \(key) Open - 720")
        XCTAssertEqual(DayPost.parse(arcade.text), arcade)
        XCTAssertNil(DayPost.parse(arcade.text.replacingOccurrences(of: "720", with: "1001")))
        XCTAssertNil(DayPost.parse(first.text.replacingOccurrences(of: "475", with: "0475")))
        let lines = [DayEvent(id: "1", own: false, text: first.text), DayEvent(id: "2", own: true, text: other.text),
                     DayEvent(id: "3", own: false, text: other.text)]
        let round = try XCTUnwrap(DayRound.collect(lines).first)
        XCTAssertEqual(round.mine, "650")
        XCTAssertEqual(round.theirs, "475")
        XCTAssertTrue(DayRound.collect(lines + [DayEvent(id: "4", own: true, text: first.text)]).isEmpty)
    }

    func testBoardRequiresLegalAlternatingExtensions() throws {
        func move(_ id: String, _ own: Bool, _ history: String) -> DayEvent {
            DayEvent(id: id, own: own, text: DayPost(kind: .stars, key: key, reply: history.count > 1, value: history).text)
        }
        let root = move("1", false, "2")
        XCTAssertEqual(root.text, "Four in a row · Challenge\nMove 1 · lane 2\nVA1 Stars \(key) Open - 2")
        let game = DayRound.collect([root, move("2", false, "23"), move("3", true, "11"),
                                     move("4", true, "21"), move("5", false, "2111")])
        XCTAssertEqual(game.first?.board.moves, "21")
        XCTAssertTrue(game.first?.myMove == false)
        XCTAssertEqual(DayBoard(moves: "1212121")?.winner, 1)
        XCTAssertEqual(DayBoard(moves: "1626364")?.winner, 1)
        XCTAssertNil(DayBoard(moves: "12121215"))
        XCTAssertNil(DayBoard(moves: "1111111"))
        XCTAssertNil(DayBoard(moves: "9"))
    }
}
