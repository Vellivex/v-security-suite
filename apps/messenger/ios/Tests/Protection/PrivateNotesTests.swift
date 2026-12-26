// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class PrivateNotesTests: XCTestCase {
    private func account() throws -> VxSession {
        try VxSession(vxData(["user_id": "@fixture:messenger.vellivex.com",
                             "device_id": "LOCAL", "access_token": "test-only"]))
    }

    func testNotesKeepOnlyEncryptedAccountDataAndRejectStaleChanges() throws {
        let previous = try account(), next = try account()
        let store = VxStore(service: "com.vellivex.iphone.xctest.notes." + UUID().uuidString)
        defer {
            if let saved = try? store.read() { try? store.erase(saved) }
        }
        try store.save(previous, fresh: true)
        let empty = try PrivateNotebook.read(store: store, session: previous)
        let body = "A synthetic private note with a unique marker"
        let written = try empty.commit(.append(body, .day), store: store, session: previous, now: 1_000)
        XCTAssertEqual(try PrivateNotebook.read(store: store, session: previous), written)
        XCTAssertEqual(written.entries.first?.body, body)
        let fileManager = FileManager.default
        let directory = try store.directory(previous)
        let files = try fileManager.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "vx" }
        XCTAssertEqual(files.count, 1)
        let file = try XCTUnwrap(files.first)
        XCTAssertNil(try Data(contentsOf: file).range(of: Data(body.utf8)))
        XCTAssertThrowsError(try empty.commit(.append("stale draft", .keep), store: store, session: previous, now: 1_001))
        let entry = try XCTUnwrap(written.entries.first)
        XCTAssertThrowsError(try written.commit(.delete(UUID()), store: store, session: previous, now: 1_002))
        let deleted = try written.commit(.delete(entry.id), store: store, session: previous, now: 1_003)
        XCTAssertTrue(deleted.entries.isEmpty)
        XCTAssertEqual(try PrivateNotebook.read(store: store, session: previous), deleted)
        try store.erase(previous)
        XCTAssertFalse(fileManager.fileExists(atPath: directory.path))
        try store.save(next, fresh: true)
        XCTAssertThrowsError(try PrivateNotebook.read(store: store, session: previous))
        XCTAssertThrowsError(try written.commit(.append("stale draft", .keep), store: store, session: next, now: 1_004))
        XCTAssertTrue(try PrivateNotebook.read(store: store, session: next).entries.isEmpty)
    }

    func testNotesBoundTextCountExpiryAndClockChanges() throws {
        let store = VxStore(service: "com.vellivex.iphone.xctest.notes." + UUID().uuidString)
        let session = try account()
        try store.save(session, fresh: true)
        defer { try? store.erase(session) }
        let empty = try PrivateNotebook.read(store: store, session: session)
        for text in ["", " \n ", "\0", String(repeating: "🔒", count: 1025)] {
            XCTAssertThrowsError(try empty.applying(.append(text, .keep), now: 1))
        }
        XCTAssertTrue(PrivateNotebook.accepts(String(repeating: "🔒", count: 1024)))
        XCTAssertThrowsError(try empty.applying(.append("late", .minutes), now: .max))
        XCTAssertThrowsError(try empty.applying(.append("invalid", .keep), now: 0))
        let book = try empty.applying(.append("temporary", .minutes), now: 50)
        let note = try XCTUnwrap(book.entries.first)
        XCTAssertFalse(note.active(49))
        XCTAssertTrue(note.active(50))
        XCTAssertTrue(note.active(300_049))
        XCTAssertFalse(note.active(300_050))
        XCTAssertEqual(try book.applying(.prune, now: 300_049), book)
        XCTAssertTrue(try book.applying(.prune, now: 300_050).entries.isEmpty)
        var large = empty
        for i in 0..<PrivateNotebook.limit {
            large = try large.applying(.append("note-\(i)", .keep), now: 60 + Int64(i))
        }
        XCTAssertThrowsError(try large.applying(.append("limit", .keep), now: 10_000))
        XCTAssertEqual(large.entries.count, PrivateNotebook.limit)
    }

    @MainActor func testNotesNeverOpenBeforeSignIn() throws {
        let model = VxMessenger()
        let device = DeviceProtection()
        model.bindMaximum(device)
        XCTAssertNil(model.notesSession(device))
        XCTAssertThrowsError(try model.readNotes(device))
    }
}
