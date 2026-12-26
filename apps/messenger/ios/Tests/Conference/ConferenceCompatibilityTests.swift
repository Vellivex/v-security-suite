// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class ConferenceCompatibilityTests: XCTestCase {
    private let a = ConferenceDevice(user:"@alex:messenger.vellivex.com",id:"A")
    private let b = ConferenceDevice(user:"@beth:messenger.vellivex.com",id:"B")
    private let c = "@casey:messenger.vellivex.com"
    private let room = "!fixture:example.test"
    private let now: Int64 = 1_800_000_000_000
    private let scope = "WV-OErkZr0GG4qlsPoyTmGrrIl-dRYDYbi779eg5fNI"
    private let slot = "vpc1.1800003600000.AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private var users: [String] { [a.user,b.user,c] }
    private var invite: VXJSON {
        ["msgtype":"m.text","body":"Video call invitation",PrivateCallInvite.field:[
            "v":1,"slot":slot,"scope":scope,"video":true] as VXJSON]
    }

    func testAndroidInvitationAndPrivateTicket() throws {
        let computed = try PrivateCallInvite.scope(group:"vx-fixture",creator:a.user,members:users.reversed(),revision:7)
        XCTAssertEqual(computed,scope)
        let call = try XCTUnwrap(PrivateCallInvite.parse(vxData(invite)))
        XCTAssertEqual(call.proofID,"LtjUtu/m3pWkGseshe89akUCiVcBge6b6fInzR8k0wU=")
        XCTAssertEqual(call,try PrivateCallInvite.parse(call.content()))
        XCTAssertFalse(call.current(now:call.expires))
        XCTAssertFalse(call.current(now:now-60_001))
        let ticket = try vxObject(ConferenceWire.issue(call,local:a,now:now))
        XCTAssertEqual(ticket as? [String:String],["room_id":slot,"slot_id":"m.call#ROOM","url":ConferenceWire.sfu,"member_id":a.member])
        XCTAssertThrowsError(try ConferenceWire.issue(call,local:a,now:call.expires))
        let fresh = try PrivateCallInvite.make(scope:computed,video:true,now:now)
        XCTAssertNotEqual(fresh.slot,call.slot)
        XCTAssertNotEqual(fresh.proofID,call.proofID)
        XCTAssertFalse(String(describing:fresh).contains(fresh.slot))
    }

    func testMalformedOrRelabelledInvitesRejected() throws {
        for (field,value) in [("v",true as Any),("v",1.5),("video",1),("slot",slot+"="),("scope",scope+"="),("extra",true)] {
            var bad = invite
            var item = try XCTUnwrap(bad[PrivateCallInvite.field] as? VXJSON)
            item[field] = value
            bad[PrivateCallInvite.field] = item
            XCTAssertNil(try PrivateCallInvite.parse(vxData(bad)))
        }
        var wrong = invite
        wrong["body"] = "Voice call invitation"
        XCTAssertNil(try PrivateCallInvite.parse(vxData(wrong)))
        XCTAssertThrowsError(try PrivateCallInvite.scope(group:"vx-fixture",creator:a.user,members:[a.user,a.user],revision:7))
    }

    func testMembershipPermissionsAndConfirmationAreLive() throws {
        let call = try XCTUnwrap(PrivateCallInvite.parse(vxData(invite)))
        func roster(_ revision: Int64 = 7, readOnly: Set<String> = [], paused: Bool = false,
                    conflict: Bool = false, confirmed: Bool = true, uncertain: Bool = false) throws -> VxRoster {
            let message = try VxRosterMessage(id:"event-1",sender:a.user,content:call.content(),at:now,
                expires:call.expires,sequence:1,confirmed:confirmed,uncertain:uncertain,quote:nil)
            return VxRoster(id:"vx-fixture",creator:a.user,title:"Synthetic",members:users,pending:[],
                readOnly:readOnly,admins:[],awaiting:[],unsent:[],status:.joined,revision:revision,
                paused:paused,keyConflict:conflict,messages:[message])
        }
        let good = try roster()
        let approved = try PrivateCallReview(group:good,invite:call,owner:b.user,now:now)
        XCTAssertTrue(approved.valid(good,now:now))
        for change in try [roster(8),roster(readOnly:[a.user]),roster(paused:true),roster(conflict:true),
                           roster(confirmed:false),roster(uncertain:true)] {
            XCTAssertFalse(call.fits(change,owner:b.user,now:now))
            XCTAssertFalse(approved.valid(change,now:now))
        }
        XCTAssertFalse(approved.valid(try roster(readOnly:[b.user]),now:now))
        XCTAssertFalse(approved.valid(good,now:call.expires))
        XCTAssertFalse(approved.valid(nil,now:now))
    }

    func testPinnedServiceAndTokenOnly() throws {
        let advert: VXJSON = ["serviceUrl":ConferenceWire.home,"sfuUrl":ConferenceWire.sfu,
            "protocol":"matrixrtc-volatile-v1","maxParticipants":20,"privateInvites":"direct-v1"]
        func capabilities(_ service: VXJSON) throws -> Data {
            try vxData(["version":1,"maxMembers":3,"conference":service] as VXJSON)
        }
        try ConferenceWire.check(capabilities(advert))
        for name in ["sfuUrl","serviceUrl","protocol","maxParticipants","privateInvites"] {
            var bad = advert
            bad[name] = "unavailable"
            XCTAssertThrowsError(try ConferenceWire.check(capabilities(bad)))
        }
        let result = try ConferenceWire.grant(vxData(["jwt":"test.header.payload","url":"https://other.invalid"]))
        XCTAssertEqual(Set(result.keys),["jwt"])
        XCTAssertThrowsError(try ConferenceWire.grant(vxData(["jwt":"bad token"])))
    }

    private func seats(_ own: ConferenceDevice, _ other: ConferenceDevice, user: String = "seat-B") throws -> ConferenceRoster {
        try ConferenceRoster(vxData(["epoch":"epoch-7","devices":[[own.user,own.id,"seat-A",own.member],
            [other.user,other.id,user,other.member]]] as VXJSON),allowed:Set(users),local:own)
    }

    func testTwentyDistinctSeatsOnlyFromReviewedRoster() throws {
        let attendees = (1...21).map { n in
            ConferenceDevice(user:"@test\(n):messenger.vellivex.com",id:"PHONE\(n)")
        }
        let allowed = Set(attendees.map(\.user))
        let local = attendees[0]
        let rows = attendees.enumerated().map { index, device in
            [device.user,device.id,"seat-\(index)",device.member]
        }
        func parse(_ list: [[String]], members: Set<String>) throws -> ConferenceRoster {
            try ConferenceRoster(vxData(["epoch":"fixture","devices":list] as VXJSON),allowed:members,local:local)
        }
        let full = Array(rows.prefix(20))
        let roster = try parse(full,members:allowed)
        XCTAssertEqual(roster.seats.count,20)
        XCTAssertNil(roster.pair(local))
        for peer in attendees[1..<20] {
            XCTAssertEqual(roster.pair(peer)?.remote.device,peer)
        }
        XCTAssertThrowsError(try parse(rows,members:allowed))
        XCTAssertThrowsError(try parse(full,members:allowed.subtracting([attendees[1].user])))
        XCTAssertThrowsError(try parse(Array(rows.dropFirst()),members:allowed))
    }

    func testSeatAndDeviceBindingAndFrameShape() throws {
        let current = try seats(a,b)
        let peer = try XCTUnwrap(current.pair(b))
        let base = VxPair(owner:a.user,peer:b.user,room:"proof",mine:a.id,other:b.id,tag:"U/P+",continuity:"test")
        XCTAssertEqual(try peer.bound(base,room:"proof").tag,"z+rWhkTTGCqq6HVm2N82LzpwCkX7YPcM1wsqHBmdkeU=")
        let reversed = ConferencePair(epoch:peer.epoch,local:peer.remote,remote:peer.local)
        let data: VXJSON = ["room_id":"proof","member_id":a.member,"member":["claimed_device_id":a.id],
                "media_key":["index":0,"key":"YWJjZGVmZ2hpamtsbW5vcA"] as VXJSON]
        let bound = try peer.wrap(data,room:"proof")
        XCTAssertNil(try reversed.unwrap(bound,room:"proof")[ConferenceWire.binding])
        XCTAssertThrowsError(try peer.unwrap(bound,room:"proof"))
        let replacement = try XCTUnwrap(seats(a,b,user:"seat-new").pair(b))
        let changed = ConferencePair(epoch:replacement.epoch,local:replacement.remote,remote:replacement.local)
        XCTAssertThrowsError(try changed.unwrap(bound,room:"proof"))
        XCTAssertThrowsError(try seats(a,a))
        XCTAssertThrowsError(try seats(a,b,user:"seat-A"))
        XCTAssertThrowsError(try seats(a,ConferenceDevice(user:"@other:messenger.vellivex.com",id:"X")))
        XCTAssertThrowsError(try seats(a,ConferenceDevice(user:b.user,id:"*")))
        var wrong = data
        wrong["media_key"] = ["index":true,"key":"YWJjZGVmZ2hpamtsbW5vcA"] as VXJSON
        XCTAssertThrowsError(try peer.wrap(wrong,room:"proof"))
    }

    func testNoRoomWritesOrUnverifiedParticipants() throws {
        var time: Int64 = 1
        var projection = try ConferenceProjection(widget:"test",room:room,local:a,clock:{time})
        func event(_ type: String, _ data: VXJSON) -> VXJSON {
            ["api":"fromWidget","widgetId":"test","action":type,"requestId":"test-1","data":data]
        }
        let reads: VXJSON = ["type":"m.room.member","room_ids":[room],"state_key":true]
        XCTAssertTrue(projection.forward(ConferenceWire.read,reads))
        for name in ["get_openid","send_event","send_to_device","m.reaction",ConferenceWire.admission] {
            XCTAssertFalse(projection.forward(name,[:]))
        }
        let raw: VXJSON = ["room_id":room,"state_key":b.user,"type":"m.room.member",
                           "content":["membership":"join","displayname":"Not admitted"]]
        let cleaned = try projection.sanitized(projection.request("update_state",["state":[raw]]))
        let state = try XCTUnwrap((cleaned["data"] as? VXJSON)?["state"] as? [VXJSON])
        XCTAssertTrue(state.isEmpty)
        let own: VXJSON = ["application":"m.call","call_id":"","scope":"m.room","device_id":a.id,
            "membershipID":a.member,"expires":3600000,"focus_active":["type":"livekit","focus_selection":"multi_sfu"],
            "foci_preferred":[["type":"livekit","url":ConferenceWire.sfu]]]
        var post: VXJSON = ["room_id":room,"state_key":a.stateKey,"type":ConferenceWire.memberEvent,"content":own]
        XCTAssertEqual(try projection.handle(event("send_event",post)).count,1)
        XCTAssertFalse(projection.joined)
        try projection.admitted()
        XCTAssertEqual(try projection.handle(event("send_event",post)).count,2)
        let fresh = try seats(a,b)
        XCTAssertNil(try projection.refresh(fresh,ready:[a]))
        XCTAssertNotNil(try projection.refresh(fresh,ready:[a,b]))
        let departure = try XCTUnwrap(projection.refresh(nil,ready:[]))
        let rows = try XCTUnwrap((departure["data"] as? VXJSON)?["state"] as? [VXJSON])
        XCTAssertEqual(rows.count,2)
        post["content"] = VXJSON()
        post["delay"] = 2000
        _ = try projection.handle(event("send_event",post))
        time = 2001
        XCTAssertThrowsError(try projection.check())
    }
}
