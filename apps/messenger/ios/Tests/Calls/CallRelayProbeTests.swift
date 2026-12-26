// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import JavaScriptCore
import XCTest
@testable import Vellivex

final class CallRelayProbeTests: XCTestCase {
    func testBundledProbeIsPinnedAndCannotLoadExternalScripts() throws {
        let html = try CallProbePage.render()
        XCTAssertTrue(html.contains("default-src 'none'"))
        XCTAssertTrue(html.contains("connect-src 'none'"))
        XCTAssertTrue(html.contains("media-src 'none'"))
        XCTAssertTrue(html.contains("iceTransportPolicy:'relay'"))
        XCTAssertFalse(html.contains("getUserMedia"))
        XCTAssertFalse(html.contains("messageHandlers"))
        XCTAssertFalse(html.contains("script src="))
        XCTAssertThrowsError(try CallProbePage.script(nil))
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:folder, withIntermediateDirectories:true)
        defer { try? FileManager.default.removeItem(at:folder) }
        let source = try CallProbePage.script()
        try Data((source + " ").utf8).write(to:folder.appendingPathComponent("probe.js"))
        XCTAssertThrowsError(try CallProbePage.script(folder))
    }

    @MainActor func testRelayTestNeedsLiveConsentAndNoStaleSettingsCanStartIt() async throws {
        var allowed = false, count = 0, completions = 0
        var pending: CheckedContinuation<Data, Never>?
        let connection = CallConnection(request:{ method, path, body in
            XCTAssertEqual(method,"GET")
            XCTAssertEqual(path,CallTurn.settings)
            XCTAssertNil(body)
            count += 1
            return await withCheckedContinuation { pending = $0 }
        },verified:{ _,_ in XCTFail("Contact lookup"); return false },
            send:{ _,_ in XCTFail("Unexpected invitation") },hardened:{ false })
        let denied = CallRelayProbe()
        denied.begin(connection,starting:{ XCTFail("Forbidden probe") },permitted:{ allowed }) { tcp in
            XCTAssertNil(tcp)
            completions += 1
        }
        XCTAssertEqual(count,0)
        XCTAssertEqual(denied.step,.stopped)
        XCTAssertNil(denied.window)
        allowed = true
        let probe = CallRelayProbe()
        probe.begin(connection,starting:{ XCTFail("Unexpected peer") },permitted:{ allowed }) { tcp in
            XCTAssertNil(tcp)
            completions += 1
        }
        for _ in 0..<100 {
            if pending != nil { break }
            try await Task.sleep(for:.milliseconds(10))
        }
        XCTAssertNotNil(pending)
        allowed = false
        probe.stop()
        probe.stop()
        let grant: [String:Any] = ["uris":["turn:turn.vellivex.com:3478?transport=udp"],
            "username":"\(CallInvitation.now/1000+300):sample","password":"synthetic-password","ttl":300]
        pending?.resume(returning:try JSONSerialization.data(withJSONObject:grant))
        await Task.yield()
        XCTAssertEqual(probe.step,.stopped)
        XCTAssertNil(probe.window)
        XCTAssertEqual(completions,2)
        XCTAssertEqual(count,1)
    }

    // JavaScriptCore has no networking, WebRTC, capture or playback. Exercise
    // the exact bundled Android probe with two in-memory peer doubles.
    private static let doubles = #"""
    var window = globalThis, expiry, made = 0, closed = 0, stopped = 0;
    function addEventListener() {}
    function setTimeout(fn, delay) { if (delay > 10000) expiry = fn; return delay; }
    function clearTimeout() {}
    class AudioContext {
      async resume() {}
      async close() {}
      createOscillator() { return {frequency:{},connect(){},start(){},stop(){},disconnect(){}}; }
      createMediaStreamDestination() {
        return {stream:{getAudioTracks:() => [{stop(){ stopped++; }}]}};
      }
    }
    class RTCPeerConnection {
      constructor(config) {
        this.num = made++;
        if (config.iceTransportPolicy !== 'relay' || config.iceServers.length !== 1) throw Error();
        this.config = config;
      }
      getConfiguration() { return this.config; }
      addTrack() {}
      close() { closed++; }
      async createOffer() { return {}; }
      async createAnswer() { return {}; }
      async setRemoteDescription() {}
      async setLocalDescription() {
        this.onicecandidate({candidate:{type:'host',candidate:'candidate:0 typ host'}});
        if (mode !== 'host') this.onicecandidate({candidate:{type:'relay',candidate:'candidate:1 typ relay'}});
        else this.onicecandidate({candidate:null});
      }
      async addIceCandidate(item) { if (item.type !== 'relay') throw Error(); }
      async getStats() {
        return new Map([
          ['rtc',{type:'candidate-pair',state:'succeeded',nominated:true,localCandidateId:'route'}],
          ['route',{candidateType:mode === 'direct' && this.num ? 'host' : 'relay'}],
          ['in',{type:'inbound-rtp',kind:'audio',packetsReceived:mode === 'oneway' && this.num ? 4 : 5,bytesReceived:80}]
        ]);
      }
    }
    """#

    @MainActor func testProbeRequiresTwoRelaySelectionsAndAudioBothWaysThenStopsBothPeers() async throws {
        let source = try CallProbePage.script()
        for (mode,status) in [("ok","passed"),("host","no-relay"),("direct","no-route"),("oneway","no-audio")] {
            let context = try XCTUnwrap(JSContext())
            context.setObject(mode,forKeyedSubscript:"mode" as NSString)
            context.evaluateScript(Self.doubles)
            context.evaluateScript(source)
            context.evaluateScript("relayProbe.start({urls:['turn:'],username:'sample',credential:'sample'})")
            for _ in 0..<50 {
                let phase = context.evaluateScript("relayProbe.status()")?.toString()
                if phase == "passed" || phase == "no-relay" || phase == "receiving" ||
                    (mode == "direct" && phase == "connecting") { break }
                try await Task.sleep(for:.milliseconds(10))
            }
            XCTAssertNil(context.exception)
            context.evaluateScript("expiry(); relayProbe.stop()")
            XCTAssertEqual(context.evaluateScript("relayProbe.status()")?.toString(),status)
            XCTAssertEqual(context.evaluateScript("made === 2 && stopped === 2 && closed === 2")?.toBool(),true)
        }
    }
}
