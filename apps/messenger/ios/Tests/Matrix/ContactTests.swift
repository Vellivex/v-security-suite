// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class ContactTests: XCTestCase {
    let owner = "@vx_" + String(repeating:"a",count:32) + ":messenger.vellivex.com"
    let peer = "@vx_" + String(repeating:"b",count:32) + ":messenger.vellivex.com"
    let token = String(repeating:"A",count:43)

    func testExactNamesAndAndroidLinks() throws {
        XCTAssertEqual(try VxContactTarget.parse("@First_Name3"),.username("first_name3"))
        XCTAssertEqual(try VxContactTarget.parse("https://matrix.to/#/" + peer),.direct(peer))
        let link = try VxContactTarget.linkAddress(token)
        XCTAssertEqual(link,"https://www.vellivex.com/invite#/contact/aHR0cHM6Ly9tZXNzZW5nZXIudmVsbGl2ZXguY29t/" + token)
        let target = try VxContactTarget.parse(link)
        XCTAssertEqual(target,.link(token))
        XCTAssertFalse(String(reflecting:target).contains(token))
        for bad in [link + "=",link + "/extra",link.replacingOccurrences(of:"aHR0",with:"bHR0"),
                    link.replacingOccurrences(of:"www.",with:""), "@vx_1234","123","böb",
                    "@alice:example.invalid","a b","@_name","o","a\nb",String(link.dropLast())+"B"] {
            XCTAssertThrowsError(try VxContactTarget.parse(bad))
        }
    }

    func testProfileRevisionAndLinkReplacement() throws {
        let body: VXJSON = ["user_id":owner, "username":NSNull(),"revision":2,"link_active":false]
        let profile = try VxContactProfile.decode(vxData(body),owner:owner)
        XCTAssertThrowsError(try VxContactProfile.decode(vxData(body),owner:peer))
        for value: Any in [true,-1,2.5,"3",9_007_199_254_740_992] {
            var wrong = body
            wrong["revision"] = value
            XCTAssertThrowsError(try VxContactProfile.decode(vxData(wrong),owner:owner))
        }
        var reset = body
        reset["revision"] = 3
        reset["link_active"] = true
        XCTAssertThrowsError(try profile.updated(.reset,response:vxData(reset)))
        reset["token"] = token
        let (active,link) = try profile.updated(.reset,response:vxData(reset))
        XCTAssertTrue(active.active)
        XCTAssertEqual(link,try VxContactTarget.linkAddress(token))
        XCTAssertThrowsError(try active.updated(.reset,response:vxData(reset)))
        XCTAssertThrowsError(try VxContactProfile.decode(vxData(reset),owner:owner))
        var revoke = body
        revoke["revision"] = 4
        let (inactive,old) = try active.updated(.revoke,response:vxData(revoke))
        XCTAssertFalse(inactive.active)
        XCTAssertNil(old)
        XCTAssertThrowsError(try VxContactProfile.Change.username("admin").body(4))
        let remove = try vxObject(VxContactProfile.Change.username(nil).body(4))
        XCTAssertTrue(remove["username"] is NSNull)
    }

    @MainActor func testContactCheckAndReconfirmationAreSeparate() async throws {
        let target = VxContactTarget.username("testuser")
        var routes = [String]()
        let hit: VxContactRequest = { path, data in
            routes.append(path)
            let query = try vxObject(data)
            if path == VxContactTarget.service + "self" {
                XCTAssertTrue(query.isEmpty)
                return try vxData(["user_id":self.owner,"revision":0,"link_active":false,"username":NSNull()] as VXJSON)
            }
            XCTAssertEqual(query["username"] as? String,"testuser")
            return try vxData(["user_id":self.peer])
        }
        let match = try await target.resolve(owner:owner,initial:true,request:hit)
        let generation = UUID()
        let item = VxContactReview(peer:match,existingRoom:nil,owner:owner,device:"ONE",generation:generation,query:target)
        let again = try await target.resolve(owner:owner,initial:false,request:hit)
        XCTAssertEqual(again,peer)
        XCTAssertEqual(routes,["self","resolve","resolve"].map { VxContactTarget.service + $0 })
        try item.validate(owner:owner,device:"ONE",generation:generation,peer:again,existing:nil)
        XCTAssertThrowsError(try item.validate(owner:owner,device:"TWO",generation:generation,peer:again,existing:nil))
        XCTAssertThrowsError(try item.validate(owner:owner,device:"ONE",generation:generation,peer:owner,existing:nil))
        XCTAssertThrowsError(try item.validate(owner:owner,device:"ONE",generation:UUID(),peer:again,existing:nil))
        let room = VxMatrixRoom(id:"!new:example.invalid",title:"",peer:peer,invited:true,trusted:false)
        XCTAssertThrowsError(try item.validate(owner:owner,device:"ONE",generation:generation,peer:again,existing:room))
    }
}
