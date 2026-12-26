// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class ChatWallpaperTests: XCTestCase {
    func testWallpaperRejectsStaleAccountChangedPairAndUnreviewedImage() async throws {
        let session = UUID()
        let pair = VxPair(owner:"@first:fixture.test",peer:"@second:fixture.test",room:"!room:fixture.test",
                          mine:"A",other:"B",tag:"bound",continuity:"verified")
        let changed = VxPair(owner:pair.owner,peer:pair.peer,room:pair.room,mine:"A",other:"C",
                             tag:"changed",continuity:"changed")
        let small = try await DayMemory.make(StudioRendererTests.photo())
        let item = ChatWallpaper(session:session,pair:pair,picture:small)
        XCTAssertNoThrow(try item.validate(session,pair))
        XCTAssertThrowsError(try item.validate(session,changed))
        XCTAssertThrowsError(try item.validate(UUID(),pair))
        XCTAssertThrowsError(try ChatWallpaper(session:session,pair:pair,picture:Data([1,2])).validate(session,pair))
        XCTAssertNoThrow(try ChatWallpaper(session:session,pair:pair,picture:nil).validate(session,pair))
        XCTAssertFalse(item.description.contains(pair.owner))
    }
}
