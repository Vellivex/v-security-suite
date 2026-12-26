// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class ProtectionTypingLayoutTests: XCTestCase {
    typealias Layout = ProtectionTypingLayout

    func testEveryLanguageAndPageFitsExtensionAndKeepsEveryKey() {
        var layout = Layout()
        for language in Layout.Language.allCases {
            layout.select(language)
            for page in Layout.Page.allCases {
                layout.show(page)
                let original = page.rows(language)
                let expected = original.flatMap { $0.map(String.init) }
                XCTAssertTrue((1...4).contains(original.count))
                XCTAssertTrue(original.allSatisfy { (1...10).contains($0.count) })
                for _ in 0..<16 {
                    let old = layout.rows
                    layout.shuffle()
                    let actual = layout.rows.flatMap { $0 }
                    XCTAssertEqual(layout.rows.map(\.count), original.map(\.count))
                    XCTAssertNotEqual(old, layout.rows)
                    XCTAssertNotEqual(actual, expected)
                    XCTAssertEqual(actual.sorted(), expected.sorted())
                }
            }
        }
    }

    func testPrintablesAndMultiScalarEmojiAreSingleKeys() {
        var layout = Layout()
        var available = Set<String>()
        for page in Layout.Page.allCases {
            layout.show(page)
            available.formUnion(layout.rows.flatMap { $0 })
            layout.shift()
            available.formUnion(layout.rows.flatMap { $0 })
            XCTAssertEqual(layout.upper, page == .letters)
        }
        for value in 33...126 { XCTAssertTrue(available.contains(String(UnicodeScalar(value)!))) }
        for emoji in ["❤️", "☀️", "👍", "🌍"] { XCTAssertTrue(available.contains(emoji)) }
        layout.select(.german)
        layout.shift()
        XCTAssertTrue(layout.rows.flatMap { $0 }.contains("ẞ"))
        layout.committed()
        XCTAssertFalse(layout.upper)
    }

    func testShuffleCadenceAndPageSwitching() {
        var layout = Layout()
        let first = layout.rows
        layout.committed()
        XCTAssertNotEqual(first, layout.rows)
        for timing in Layout.Timing.allCases where timing != .each {
            layout.select(timing)
            let initial = layout.rows
            layout.show(.numbers)
            let numbers = layout.rows
            layout.show(.letters)
            XCTAssertEqual(initial, layout.rows)
            for _ in 0..<3 { layout.committed() }
            XCTAssertEqual(initial, layout.rows)
            switch timing {
            case .interval: layout.committed()
            case .send: layout.sent()
            case .open: layout.opened()
            case .manual:
                layout.opened()
                layout.sent()
                XCTAssertEqual(initial, layout.rows)
                layout.shuffle()
            default: XCTFail()
            }
            XCTAssertNotEqual(initial, layout.rows)
            layout.show(.numbers)
            XCTAssertNotEqual(numbers, layout.rows)
            layout.show(.letters)
        }
    }

    func testFixedLayoutDoesNotMoveOrChangeDuringConcealment() {
        var layout = Layout()
        layout.toggleShuffle()
        XCTAssertFalse(layout.shuffled)
        layout.toggleConcealment()
        XCTAssertTrue(layout.concealed)
        layout.shuffle()
        layout.committed()
        layout.toggleConcealment()
        XCTAssertFalse(layout.concealed)
        let fixed = Layout.Language.english.rows.map { $0.map(String.init) }
        XCTAssertEqual(layout.rows, fixed)
        layout.toggleShuffle()
        XCTAssertTrue(layout.shuffled)
        XCTAssertNotEqual(layout.rows, fixed)
    }
}
