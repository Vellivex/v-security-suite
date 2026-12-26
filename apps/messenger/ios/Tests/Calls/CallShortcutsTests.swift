// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class CallShortcutsTests: XCTestCase {
    private let now: Int64 = 1_900_000_000_000
    private let user = "@first:messenger.vellivex.com"
    private func room(_ n: Int, trusted: Bool = true) -> VxMatrixRoom {
        VxMatrixRoom(id:"!chat\(n):fixture.test",title:"Private",peer:"@second:messenger.vellivex.com",
                     invited:false,trusted:trusted)
    }

    func testCallShortcutsAreOptInBoundedAndForgetOnChange() {
        var cache = CallShortcuts()
        let rooms = (0..<10).map { room($0) }
        cache.connected(user,room:rooms[0].id)
        XCTAssertTrue(cache.list(user,available:rooms,blocked:[]).isEmpty)
        cache.enable(user,true)
        for item in rooms { cache.connected(user,room:item.id) }
        cache.connected(user,room:rooms[5].id)
        let recent = cache.list(user,available:rooms,blocked:[])
        XCTAssertEqual(recent.count,8)
        XCTAssertEqual(recent.first,rooms[5])
        XCTAssertEqual(Set(recent.map(\.id)).count,8)
        XCTAssertTrue(cache.list(user,available:rooms,blocked:[rooms[0].peer]).isEmpty)
        XCTAssertTrue(cache.list(user,available:[room(5,trusted:false)],blocked:[]).isEmpty)
        XCTAssertTrue(cache.list(rooms[0].peer,available:rooms,blocked:[]).isEmpty)
        cache.enable(user,false)
        cache.enable(user,true)
        XCTAssertTrue(cache.list(user,available:rooms,blocked:[]).isEmpty)
    }

    func testCallLinksNeverAdmitNewUnverifiedBlockedOrExpiredRooms() throws {
        let first = room(1)
        for duration in DirectCallLink.Duration.allCases {
            let link = try DirectCallLink(room:first.id,duration:duration,now:now)
            let copy = try DirectCallLink(link.url)
            XCTAssertEqual(copy,link)
            XCTAssertFalse(link.url.contains(first.peer))
            XCTAssertFalse(link.url.contains(first.id))
            XCTAssertFalse(link.description.contains(link.url))
            XCTAssertEqual(copy.resolve([first,room(2)],now:link.expires-1,blocked:[]),first)
            XCTAssertNil(copy.resolve([first],now:link.expires,blocked:[]))
            XCTAssertNil(copy.resolve([first],now:0,blocked:[]))
            XCTAssertNil(copy.resolve([first,first],now:now,blocked:[]))
            XCTAssertNil(copy.resolve([first],now:now,blocked:[first.peer]))
            XCTAssertNil(copy.resolve([room(1,trusted:false)],now:now,blocked:[]))
            XCTAssertNil(copy.resolve([room(2)],now:now,blocked:[]))
            for bad in [link.url+"=",link.url+"\n",link.url.replacingOccurrences(of:"https:",with:"http:"),
                        link.url.replacingOccurrences(of:".com/",with:".com.invalid/"),String(link.url.dropLast())] {
                XCTAssertThrowsError(try DirectCallLink(bad))
            }
        }
        XCTAssertThrowsError(try DirectCallLink(room:first.id,duration:.hour,now:.max))
        XCTAssertThrowsError(try DirectCallLink(room:"bad",duration:.hour,now:now))
    }

    func testDataSavingAffectsOnlyVideoAndPreservesRelayChoice() throws {
        let id = UUID()
        let old = VoicePreferences(account:id)
        var new = old
        new.relayOnly = true
        new.reduceCallVideo = true
        let data = try new.encoded(replacing:old,entitled:false)
        let read = try VoicePreferences.read(data,account:id)
        XCTAssertTrue(read.call(video:true).saveData)
        XCTAssertFalse(read.call(video:false).saveData)
        XCTAssertTrue(read.call(video:true).relayOnly)
        XCTAssertTrue(read.call(video:false).relayOnly)
    }

    #if targetEnvironment(simulator)
    func testAndroidDirectCallLinksResolveBothDirections() throws {
        let current = vxNow()
        let first = room(1)
        let outgoing = try DirectCallLink(room:first.id,duration:.brief,now:current)
        let peer = try KotlinPeer()
        let response = try peer.call("callLink",["url":outgoing.url,"room":first.id])
        let reply = try DirectCallLink(vxText(response,"url"))
        XCTAssertNotEqual(outgoing,reply)
        XCTAssertEqual(reply.resolve([first],now:vxNow(),blocked:[]),first)
        XCTAssertNil(reply.resolve([room(2)],now:vxNow(),blocked:[]))
    }
    #endif
}
