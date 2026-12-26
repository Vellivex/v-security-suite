// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import XCTest
@testable import Vellivex

final class CallPrivacyTests: XCTestCase {
    private let room = "!room:example.test", caller = "@a:example.test", callee = "@b:example.test"

    func testOldPreferencesRetainEffectsAndCorruptionCannotRemoveRelayPolicy() throws {
        let account = UUID()
        var old = VoicePreferences(account:account)
        old.voiceCall = .lower
        old.videoCall = .bright
        old.blur = true
        let bytes = try old.encoded(replacing:old,entitled:true)
        var record = try XCTUnwrap(JSONSerialization.jsonObject(with:bytes) as? [String:Any])
        record.removeValue(forKey:"direct")
        let partial = try JSONSerialization.data(withJSONObject:record)
        XCTAssertThrowsError(try VoicePreferences.read(partial,account:account))
        record["version"] = 1
        let legacy = try JSONSerialization.data(withJSONObject:record)
        let loaded = try VoicePreferences.read(legacy,account:account)
        XCTAssertEqual(loaded,old)
        XCTAssertEqual(loaded.incomingAlert,.tap)
        XCTAssertFalse(loaded.relayOnly)
        var protected = loaded
        protected.relayOnly = true
        protected.incomingAlert = .ring
        let current = try protected.encoded(replacing:loaded,entitled:false)
        XCTAssertEqual(try VoicePreferences.read(current,account:account),protected)
        XCTAssertTrue(protected.call(video:true).relayOnly)
        XCTAssertTrue(protected.call(video:false).relayOnly)
        XCTAssertThrowsError(try VoicePreferences.read(current,account:UUID()))
        XCTAssertEqual(loaded.call(video:false).problem(current:protected.call(video:false),
            voice:.lower,blur:false,camera:false,entitled:true),.changed)
    }

    func testCallAlertRequiresLiveInvitationAndProtectionState() {
        let now: Int64 = 10_000
        func pulse(_ mode: ForegroundCallSignal, _ index: Int = 0, _ review: Bool = true,
                   foreground: Bool = true, captured: Bool = false, remaining: Int64 = 5_000) -> Bool {
            mode.pulse(at:index,review:review,foreground:foreground,captured:captured,expires:now+remaining,now:now)
        }
        XCTAssertFalse(pulse(.quiet))
        XCTAssertFalse(pulse(.ring,foreground:false))
        XCTAssertFalse(pulse(.ring,captured:true))
        XCTAssertFalse(pulse(.ring,remaining:0))
        XCTAssertFalse(pulse(.ring,remaining:CallInvitation.lifetime+10_001))
        XCTAssertTrue(pulse(.ring,0,false))
        XCTAssertFalse(pulse(.ring,1,false))
        XCTAssertTrue(pulse(.tap))
        XCTAssertFalse(pulse(.tap,1))
        XCTAssertTrue(pulse(.ring,3))
        XCTAssertFalse(pulse(.ring,4))
        XCTAssertEqual(ForegroundCallSignal.ring.effective(maximum:true),.tap)
        XCTAssertEqual(ForegroundCallSignal.quiet.effective(maximum:true),.quiet)
        XCTAssertEqual(ForegroundCallSignal.ring.effective(maximum:false),.ring)
    }

    @MainActor func testShortLocalAlertDecodesWithoutStartingPlayback() async throws {
        let player = try AVAudioPlayer(data:ForegroundCallAlert.tone)
        XCTAssertEqual(player.numberOfChannels,1)
        XCTAssertEqual(player.duration,0.3,accuracy:0.01)
        XCTAssertFalse(player.isPlaying)
    }

    func testMaximumOnlyAcceptsRelayForVoiceVideoAndCameraOffAnswers() {
        for video in [true,false] {
            for incoming in [true,false] {
                for route: CallRoute? in [nil,.direct,.discover,.relay] {
                    var choices = CallChoices()
                    choices.route = route
                    for off in [true,false] {
                        choices.withoutCamera = off
                        XCTAssertEqual(choices.valid(video:video,incoming:incoming,hardened:true,requireRelay:true),
                                       route == .relay && (!off || (video && incoming)))
                    }
                }
            }
        }
    }

    @MainActor func testRequiredRelayNeverAttemptsDirectOrSendsWithoutGrant() async throws {
        let invite = try CallInvitation.make(roomID:room,caller:caller,callee:callee,video:true)
        for maximum in [true,false] {
            var requests = [String]()
            let connection = CallConnection(request:{ _,path,_ in
                requests.append(path)
                return Data("{}".utf8)
            },verified:{ _,_ in true },send:{ _,_ in XCTFail("Unapproved invitation") },
               hardened:{ true },requiresRelay:{ maximum })
            let outgoing = try CallRelay(invite,userID:caller,connection:connection,alwaysRelay:!maximum)
            let incoming = try CallRelay(invite,userID:callee,connection:connection,alwaysRelay:!maximum)
            defer { outgoing.close(notify:false); incoming.close(notify:false) }
            for route in [CallRoute.direct,.discover] {
                do { _ = try await outgoing.turn(route); XCTFail("Direct route permitted") }
                catch CallFailure.relay {}
                do { _ = try await incoming.turn(route); XCTFail("Direct answer permitted") }
                catch CallFailure.relay {}
            }
            XCTAssertTrue(requests.isEmpty)
            do { _ = try await outgoing.turn(.relay); XCTFail("Invalid grant accepted") }
            catch CallFailure.relay {}
            do { try await outgoing.create(); XCTFail("Issued without grant") }
            catch CallFailure.relay {}
            do { try await incoming.write("accept"); XCTFail("Answered without grant") }
            catch CallFailure.relay {}
            XCTAssertEqual(requests,["/_matrix/client/v3/voip/turnServer"])
        }
    }

    @MainActor func testValidGrantAllowsOneInvitationAndPolicyChangeStopsReuse() async throws {
        let invite = try CallInvitation.make(roomID:room,caller:caller,callee:callee,video:false)
        var maximum = true, invites = 0, requests = [String]()
        let connection = CallConnection(request:{ method,path,_ in
            requests.append(path)
            if method == "GET" {
                let grant: [String:Any] = ["uris":["turn:turn.vellivex.com:3478?transport=udp"],
                    "username":"\(CallInvitation.now/1000 + 300):test","password":"synthetic-password","ttl":300]
                return try JSONSerialization.data(withJSONObject:grant)
            }
            return Data("{}".utf8)
        },verified:{ _,_ in true },send:{ _,_ in invites += 1 },hardened:{ true },requiresRelay:{ maximum })
        let channel = try CallRelay(invite,userID:caller,connection:connection)
        defer { channel.close(notify:false) }
        let turn = try await channel.turn(.relay)
        XCTAssertNotNil(turn)
        try await channel.create()
        XCTAssertEqual(invites,1)
        maximum = false
        do { try await channel.write("offer"); XCTFail("Call outlived the reviewed policy") }
        catch CallFailure.denied {}
        XCTAssertEqual(requests,["/_matrix/client/v3/voip/turnServer","/_synapse/client/vellivex/call/create"])
    }
}
