// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class ContactScanTests: XCTestCase {
    private let direct = VxMatrixPair(roomID:"!local:fixture.test", owner:"@alice:messenger.vellivex.com",
        peer:"@bob:messenger.vellivex.com", ownerKey:vxDigest("alice"), peerKey:vxDigest("bob"))

    private var other: VxMatrixPair {
        VxMatrixPair(roomID:direct.roomID, owner:direct.peer, peer:direct.owner,
                     ownerKey:direct.peerKey, peerKey:direct.ownerKey)
    }

    #if targetEnvironment(simulator)
    func testAndroidAndIPhoneAcceptEachOthersContactCards() throws {
        let peer = try KotlinPeer()
        for (iphone,android) in [(direct,other),(other,direct)] {
            let local = try VxContactScan(iphone)
            let counterpart = try peer.call("contactQR",["owner":android.owner,"peer":android.peer,
                "ownerKey":android.ownerKey,"peerKey":android.peerKey,"scan":local.display])
            XCTAssertEqual(counterpart["comparison"] as? String,"Match")
            let remote = try vxText(counterpart,"qr")
            XCTAssertEqual(try VxContactScan(android).display,remote)
            XCTAssertEqual(local.result(remote,current:iphone),.match)
        }
    }
    #endif

    func testContactCardChecksOppositeSideAndLiveSelectionOnly() throws {
        let a = try VxContactScan(direct), b = try VxContactScan(other)
        XCTAssertEqual(a.digits,b.digits)
        XCTAssertTrue(a.display.hasPrefix("VELLIVEX:CONTACT:1/0/"))
        XCTAssertTrue(b.display.hasPrefix("VELLIVEX:CONTACT:1/1/"))
        XCTAssertEqual(a.result(b.display,current:direct),.match)
        XCTAssertEqual(b.result(a.display,current:other),.match)
        XCTAssertEqual(a.result(a.display,current:direct),.own)
        XCTAssertEqual(a.result(b.display,current:nil),.stale)
        let moved = VxMatrixPair(roomID:"!other:fixture.test",owner:direct.owner,peer:direct.peer,
                                 ownerKey:direct.ownerKey,peerKey:direct.peerKey)
        let rotated = VxMatrixPair(roomID:direct.roomID,owner:direct.owner,peer:direct.peer,
                                   ownerKey:direct.ownerKey,peerKey:vxDigest("other"))
        XCTAssertEqual(a.result(b.display,current:moved),.stale)
        XCTAssertEqual(a.result(b.display,current:rotated),.stale)
        XCTAssertEqual(try VxContactScan(rotated).result(b.display,current:rotated),.different)
        for frame in [b.display+"\n",String(b.display.dropLast()),b.display.lowercased(),
                      VxContactScan.prefix+"2/"+a.digits, "https://fixture.test/"+b.display,
                      VxContactScan.prefix+"1/"+String(repeating:"G",count:64)] {
            XCTAssertEqual(a.result(frame,current:direct),.malformed)
        }
        for value in [a.display,String(describing:a)] {
            XCTAssertFalse(value.contains(direct.owner))
            XCTAssertFalse(value.contains(direct.peerKey))
        }
    }

    func testConcealedMessageSearchNeverInspectsBodyOrRevealsMatches() throws {
        func hidden() -> String { XCTFail("A concealed row was inspected"); return "" }
        for query in ["secret","unrelated",""] {
            XCTAssertTrue(VxMessageSearch.include(hidden(),expires:101,now:100,query:query,concealed:true))
            XCTAssertFalse(VxMessageSearch.include(hidden(),expires:100,now:100,query:query,concealed:true))
        }
        XCTAssertTrue(VxMessageSearch.include("Meeting",expires:101,now:100,query:"MEET",concealed:false))
        XCTAssertFalse(VxMessageSearch.include("Meeting",expires:101,now:100,query:"Mint",concealed:false))
        XCTAssertFalse(VxMessageSearch.include(nil,expires:101,now:100,query:"anything",concealed:false))
        XCTAssertFalse(VxMessageSearch.include(hidden(),expires:100,now:100,query:"Meeting",concealed:false))
        XCTAssertFalse(VxMessageSearch.include(#"{"type":"VCMESSAGE2"}"#,expires:101,now:100,query:"VCMESSAGE",concealed:false))
    }
}
