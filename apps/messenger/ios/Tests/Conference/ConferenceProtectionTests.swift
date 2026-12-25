// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

// Two independent in-memory libsignal endpoints. Simulate only the authenticated
// transport boundary. No device, account, capture or network listener is needed.
@MainActor private final class ConferenceFixture {
    let first = ConferenceDevice(user:"@alex:messenger.vellivex.com",id:"TEST-A")
    let second = ConferenceDevice(user:"@beth:messenger.vellivex.com",id:"TEST-B")
    var live = true
    var secondSeat = "seat-B"
    var endpoints = [ConferenceDevice:ConferenceProtection]()
    var delivered = [ConferenceDevice:Int]()
    var challenged = Set<ConferenceDevice>()
    var forwardedClearKey = false

    func open(_ local: ConferenceDevice, invite: PrivateCallInvite) throws -> ConferenceProtection {
        let users = [first.user,second.user]
        let channel = try ConferenceProtection(local:local,invite:invite,members:users,lease:{ [weak self] in
            guard let self else { throw VxFailure.access }
            let rows = [[self.first.user,self.first.id,"seat-A",self.first.member],
                        [self.second.user,self.second.id,self.secondSeat,self.second.member]]
            return try vxData(["epoch":"epoch-1","devices":rows] as VXJSON)
        },directory:{ peer in
            VxPair(owner:local.user,peer:peer.user,room:invite.proofID,mine:local.id,other:peer.id,
                   tag:vxDigest("fixture-binding"),continuity:vxDigest("fixture-pair"))
        },post:{ [weak self] type,peer,data in
            guard let self, let receiver = self.endpoints[peer] else { throw VxFailure.access }
            if type == ConferenceWire.challenge { self.challenged.insert(local) }
            if String(decoding:data,as:UTF8.self).contains("media_key") { self.forwardedClearKey = true }
            if let body = try await receiver.receive(type,peer:local,data:data) {
                guard type == ConferenceWire.protectedKey, body[ConferenceWire.binding] == nil,
                      ConferenceWire.validKey(body,room:invite.proofID,from:local) else { throw VxFailure.invalid }
                self.delivered[peer,default:0] += 1
            }
        },current:{ [weak self] in self?.live == true })
        endpoints[local] = channel
        return channel
    }
}

final class ConferenceProtectionTests: XCTestCase {
    @MainActor func testConfirmedSeatsExchangeOnlyProtectedDeviceKeys() async throws {
        let fixture = ConferenceFixture()
        let a = fixture.first, b = fixture.second
        let scope = try PrivateCallInvite.scope(group:"test",creator:a.user,members:[a.user,b.user],revision:1)
        let invite = try PrivateCallInvite.make(scope:scope,video:false)
        let alice = try fixture.open(a,invite:invite), bob = try fixture.open(b,invite:invite)
        defer { alice.close(); bob.close() }
        func key(_ sender: ConferenceDevice) -> VXJSON {
            ["room_id":invite.proofID,"member_id":sender.member,"member":["claimed_device_id":sender.id],
             "media_key":["index":0,"key":"YWJjZGVmZ2hpamtsbW5vcA"] as VXJSON]
        }
        let early = await alice.send(key(a),to:b)
        XCTAssertFalse(early)
        var ready = false
        for _ in 0..<5 {
            let (_,local) = try await alice.prepare()
            let (_,remote) = try await bob.prepare()
            if local.contains(b) && remote.contains(a) { ready = true; break }
        }
        XCTAssertTrue(ready)
        let sent = await alice.send(key(a),to:b)
        let returned = await bob.send(key(b),to:a)
        XCTAssertTrue(sent && returned)
        XCTAssertEqual(fixture.challenged.count,2)
        XCTAssertEqual(fixture.delivered[a],1)
        XCTAssertEqual(fixture.delivered[b],1)
        XCTAssertFalse(fixture.forwardedClearKey)
        // The admission cache cannot survive a fresh seat incarnation.
        fixture.secondSeat = "replacement"
        try await Task.sleep(for:.milliseconds(550))
        let stale = await alice.send(key(a),to:b)
        XCTAssertFalse(stale)
        fixture.live = false
        let closed = await bob.send(key(b),to:a)
        XCTAssertFalse(closed)
        XCTAssertEqual(fixture.delivered[b],1)
    }

    func testDeviceSessionsCannotBeConstructedForDirectRooms() throws {
        let direct = VxPair(owner:"a",peer:"b",room:"!direct:example.test",mine:"A",other:"B",
                            tag:vxDigest("binding"),continuity:vxDigest("trust"))
        let proof = VxPair(owner:"a",peer:"b",room:vxDigest("proof"),mine:"A",other:"B",
                           tag:vxDigest("binding"),continuity:vxDigest("trust"))
        XCTAssertThrowsError(try VxRatchet(pair:direct,conference:true))
        XCTAssertThrowsError(try VxRatchet(pair:proof))
    }
}
