// SPDX-License-Identifier: AGPL-3.0-only
#if targetEnvironment(simulator)
import Darwin
import Foundation
import UIKit
import WebKit
import XCTest
@testable import Vellivex

// Xcode test target only. The app never requests permission for a synthetic
// stream. The dedicated peer accepts generated tracks on loopback only.
private final class CallFixtureSocket {
    private let fd: Int32
    init() throws {
        let socketID = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP)
        guard socketID >= 0 else { throw CallFailure.signal }
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = UInt16(39742).bigEndian
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        var timeout = timeval(tv_sec: 20, tv_usec: 0)
        var yes: Int32 = 1
        _ = setsockopt(socketID,SOL_SOCKET,SO_RCVTIMEO,&timeout,socklen_t(MemoryLayout.size(ofValue:timeout)))
        _ = setsockopt(socketID,SOL_SOCKET,SO_SNDTIMEO,&timeout,socklen_t(MemoryLayout.size(ofValue:timeout)))
        _ = setsockopt(socketID,SOL_SOCKET,SO_NOSIGPIPE,&yes,socklen_t(MemoryLayout.size(ofValue:yes)))
        let status = withUnsafePointer(to:&address) { pointer in
            pointer.withMemoryRebound(to:sockaddr.self,capacity:1) {
                Darwin.connect(socketID,$0,socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard status == 0 else {
            Darwin.close(socketID)
            throw XCTSkip("Start Scripts/call_media_peer.mjs for the Android Chromium peer")
        }
        fd = socketID
    }
    deinit { Darwin.close(fd) }

    func request(_ body: [String: Any]) throws -> [String: Any] {
        let data = try JSONSerialization.data(withJSONObject: body) + Data([10])
        try data.withUnsafeBytes { pointer in
            guard let start = pointer.baseAddress else { throw CallFailure.signal }
            var offset = 0
            while offset < data.count {
                let n = Darwin.write(fd, start.advanced(by: offset), data.count-offset)
                guard n > 0 else { throw CallFailure.signal }
                offset += n
            }
        }
        var bytes = Data(), buffer = [UInt8](repeating: 0, count: 8192)
        while bytes.last != 10 && bytes.count < 260_000 {
            let size = buffer.withUnsafeMutableBytes { Darwin.read(fd,$0.baseAddress,$0.count) }
            guard size > 0 else { throw CallFailure.signal }
            bytes.append(contentsOf: buffer.prefix(size))
        }
        guard let reply = try JSONSerialization.jsonObject(with:bytes) as? [String: Any],
              reply["ok"] as? Bool == true else { throw CallFailure.media }
        return reply
    }
}

final class CallMediaPeerTests: XCTestCase {
    // Shared exact generator extracted by call_media_peer.mjs. No native capture,
    // external ICE services, rewritten SDP or synthetic getStats() results.
    private static let generator = #"""
    (() => {
      'use strict';
      const NativePeer = window.RTCPeerConnection;
      const contexts = [], timers = [], tracks = [], nodes = [];
      let peer;
      window.RTCPeerConnection = class extends NativePeer {
        constructor(config) {
          if (!Array.isArray(config.iceServers) || config.iceServers.length || config.iceTransportPolicy !== 'all') throw Error();
          super(config);
          peer = this;
        }
        setConfiguration(config) {
          if (config.iceServers?.length) throw Error();
          super.setConfiguration(config);
        }
      };
      Object.defineProperty(navigator.mediaDevices,'getUserMedia',{configurable:true,value:async request => {
        const stream = new MediaStream();
        if (request.audio) {
          const ctx = new AudioContext();
          contexts.push(ctx);
          const tone = ctx.createOscillator(), level = ctx.createGain(), output = ctx.createMediaStreamDestination();
          tone.frequency.value = 490;
          level.gain.value = 0.045;
          tone.connect(level).connect(output);
          nodes.push(tone,level,output);
          tone.start();
          await ctx.resume();
          stream.addTrack(output.stream.getAudioTracks()[0]);
        }
        if (request.video) {
          const canvas = document.createElement('canvas');
          canvas.width = 320; canvas.height = 240;
          const paint = canvas.getContext('2d');
          let n = 0;
          const draw = () => {
            paint.fillStyle = n%2===0?'#22ae96':'#296fb1';
            paint.fillRect(0,0,320,240);
            paint.fillStyle = 'white';
            paint.fillRect((n++*8)%260,48,60,110);
          };
          draw();
          timers.push(setInterval(draw,100));
          stream.addTrack(canvas.captureStream(10).getVideoTracks()[0]);
        }
        tracks.push(...stream.getTracks());
        return stream;
      }});
      window.vxLocalOnly = () => !peer;
      window.vxSample = async () => {
        if (!peer) return {audio:false,frames:0};
        const stats = [...(await peer.getStats()).values()].filter(row =>
          row.type==='inbound-rtp' && row.bytesReceived>0 && row.packetsReceived>2);
        const audio = stats.find(x => (x.kind||x.mediaType)==='audio');
        const video = stats.find(x => (x.kind||x.mediaType)==='video');
        const speaker = document.getElementById('remote'), screen = document.getElementById('picture');
        const playing = !speaker.muted && !speaker.paused && speaker.currentTime>0 &&
          speaker.srcObject?.getAudioTracks().some(t=>t.readyState==='live' && !t.muted);
        return {
          audio:!!(playing && audio && (audio.totalAudioEnergy>0 ||
            (audio.totalAudioEnergy===undefined && audio.totalSamplesReceived>0))),
          transformed:peer.getSenders().filter(s=>s.track).length===2 &&
            peer.getSenders().filter(s=>s.track).every(s=>!tracks.includes(s.track)),
          frames:video && screen.videoWidth>0 && screen.currentTime>0 ? (video.framesDecoded||0) : 0
        };
      };
      window.vxDisposeSample = () => {
        timers.forEach(clearInterval);
        tracks.forEach(t=>t.stop());
        contexts.forEach(c=>c.close());
      };
      return true;
    })()
    """#

    @MainActor func testGeneratedVoiceFromIPhoneToAndroid() async throws {
        try await exchange(video: false, iPhoneCaller: true)
    }

    @MainActor func testProtectedVideoFromAndroidToIPhoneWithLocalEffects() async throws {
        try await exchange(video: true, iPhoneCaller: false)
    }

    @MainActor private func exchange(video: Bool, iPhoneCaller: Bool) async throws {
        let peer = try CallFixtureSocket()
        let window = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .flatMap(\.windows).first(where: { $0.isKeyWindow }))
        var pending = [String](), failed = false, status = "waiting"
        let browser = try CallBrowser(microphone: false, camera: false, authorized: { true }) { kind, value in
            switch kind {
            case "send":
                if let message = value as? String { pending.append(message) } else { failed = true }
            case "failure", "cameraOff": failed = true
            case "status": status = value as? String ?? ""
            default: break
            }
        }
        browser.view.frame = window.bounds
        window.addSubview(browser.view)
        defer {
            browser.view.evaluateJavaScript("window.vxDisposeSample?.()", completionHandler: nil)
            browser.stop()
        }
        try await browser.waitUntilReady(preview: false)
        let installed = try await browser.view.evaluateJavaScript(Self.generator)
        XCTAssertEqual(installed as? Bool, true)
        let caller = "@caller:fixture.test", callee = "@callee:fixture.test"
        let invite = try CallInvitation.make(roomID: "!fixture:fixture.test", caller: caller, callee: callee, video: video)
        let own = iPhoneCaller ? caller : callee, other = iPhoneCaller ? callee : caller
        let start: [String: Any] = ["op":"start", "caller":!iPhoneCaller, "video":video, "keys":try invite.mediaKeys(for:other)]
        _ = try peer.request(start)
        try await browser.apply(.start, [iPhoneCaller,video,false,NSNull(),false,video,false,false,false,
            try invite.mediaKeys(for:own), video ? "Lower" : "Original",video])
        let deadline = ContinuousClock.now.advanced(by:.seconds(55))
        var stable = 0
        while .now < deadline {
            if failed { XCTFail("Protected iPhone media stopped"); return }
            let outgoing = pending
            pending.removeAll()
            let result = try peer.request(["op":"exchange","signals":outgoing])
            guard let incoming = result["signals"] as? [String] else { throw CallFailure.signal }
            for signal in incoming {
                guard let packet = try JSONSerialization.jsonObject(with: Data(signal.utf8)) as? [String: Any],
                      let kind = packet["type"] as? String, ["accept","offer","answer"].contains(kind)
                else { throw CallFailure.signal }
                try await browser.apply(.receive,[packet])
            }
            let counters = try await browser.view.callAsyncJavaScript("return await window.vxSample()",
                arguments:[:], in:nil, contentWorld:.page) as? [String: Any]
            let sound = result["audio"] as? Bool == true && counters?["audio"] as? Bool == true
            let picture = !video || (counters?["transformed"] as? Bool == true && (result["frames"] as? Int ?? 0) >= 3 && (counters?["frames"] as? Int ?? 0) >= 3)
            if status == "connected" && result["connected"] as? Bool == true && sound && picture {
                stable += 1
                if stable == 3 {
                    _ = try peer.request(["op":"finish"])
                    return
                }
            } else { stable = 0 }
            try await Task.sleep(for:.milliseconds(220))
        }
        XCTFail("No stable, bidirectional decoded \(video ? "audio and video" : "audio") before timeout")
    }
}
#endif
