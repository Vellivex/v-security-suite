// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class LocationPointTests: XCTestCase {
    private let owner = "@test:messenger.vellivex.com"
    private let at: Int64 = 1_880_000_000_000

    func testFixRespectsAndroidPrecisionUncertaintyAndPermissionChanges() throws {
        let precise = try XCTUnwrap(VxLocationPoint.fix(latitude:52.577884,longitude:-0.241238,accuracy:8.3,precise:true))
        let approximate = try XCTUnwrap(VxLocationPoint.fix(latitude:52.577884,longitude:-0.241238,accuracy:8.3,precise:false))
        XCTAssertEqual(precise.uri,"geo:52.57788,-0.24124;u=9")
        XCTAssertEqual(approximate.uri,"geo:52.58,-0.24;u=1500")
        XCTAssertEqual(VxLocationPoint(uri:approximate.uri),approximate)
        XCTAssertEqual(VxLocationPoint(uri:"geo:0,-180;u=4.4")?.uri,"geo:0,-180;u=5")
        XCTAssertEqual(VxLocationPoint(uri:"GEO:-0.000000000001,180")?.uri,"geo:-0.000000000001,180")
        XCTAssertEqual(precise.description,"Shared location")
        let fix = VxLocationFix(point:precise,precise:true,timestamp:1000,uptime:12)
        XCTAssertTrue(fix.usable(time:1120,elapsed:132,permitted:true,preciseGrant:true))
        XCTAssertFalse(fix.usable(time:1121,elapsed:132,permitted:true,preciseGrant:true))
        XCTAssertFalse(fix.usable(time:1020,elapsed:133,permitted:true,preciseGrant:true))
        XCTAssertFalse(fix.usable(time:999,elapsed:10,permitted:true,preciseGrant:true))
        XCTAssertFalse(fix.usable(time:1020,elapsed:30,permitted:true,preciseGrant:false))
        XCTAssertFalse(fix.usable(time:1020,elapsed:30,permitted:false,preciseGrant:true))
        XCTAssertNil(VxLocationPoint.fix(latitude:.nan,longitude:0,accuracy:1,precise:true))
        XCTAssertNil(VxLocationPoint.fix(latitude:0,longitude:0,accuracy:-1,precise:false))
    }
    func testLocationCardsUseSealedExpiryAndNeverBecomeTextOrForwardTargets() throws {
        let point = try XCTUnwrap(VxLocationPoint(uri:"geo:51.5,-0.125;u=1500"))
        for timer: Int64 in [0,37_000,2_419_200_000] {
            let bytes = try point.packet(timer:timer)
            let expires = try VxSealedRoute.expiry(bytes,at:at,owner:owner)
            XCTAssertEqual(expires,timer > 0 ? at+timer : Int64.max)
            let row = VxLine(id:"$point",own:false,body:bytes,at:at,expires:expires)
            XCTAssertEqual(row.location,point)
            XCTAssertNil(row.text)
            XCTAssertFalse(row.canRespond)
            XCTAssertEqual(VxDirectItem.timeline([row],now:at).first?.row.location,point)
            XCTAssertTrue(VxDirectItem.timeline([row],now:expires).isEmpty)
            if timer > 0 {
                let object = try vxObject(bytes)
                XCTAssertEqual(object["body"] as? String,VxConversation.timerFallback)
                let timed = try XCTUnwrap(object[VxSealedRoute.timed] as? VXJSON)
                XCTAssertEqual(try vxInt(timed["version"]),5)
                XCTAssertThrowsError(try VxLocationPoint.decode(object,at:Int64.max))
                XCTAssertThrowsError(try VxLocationPoint.decode(object,at:Int64.max-timer))
            }
        }
    }
    func testRejectsExtraFieldsLinksOutOfRangeAndInvalidDurations() throws {
        for input in ["geo:91,0","geo:0,-181","geo:NaN,0","geo:0,0?url=https://example.test",
                      "https://example.test/1,2","geo:3,4;u=-1","geo:1,3\n","geo:0,0;u=99999999","geo:1.0e1,1"] {
            XCTAssertNil(VxLocationPoint(uri:input))
        }
        let point = try XCTUnwrap(VxLocationPoint(uri:"geo:0,180"))
        XCTAssertThrowsError(try point.packet(timer:500))
        var permanent = try vxObject(point.packet(timer:0))
        permanent["link"] = "unrequested"
        XCTAssertThrowsError(try VxSealedRoute.expiry(vxData(permanent),at:at,owner:owner))
        var timed = try vxObject(point.packet(timer:1_000))
        var card = try XCTUnwrap(timed[VxSealedRoute.timed] as? VXJSON)
        card["duration_ms"] = true
        timed[VxSealedRoute.timed] = card
        XCTAssertThrowsError(try VxSealedRoute.expiry(vxData(timed),at:at,owner:owner))
    }
}
