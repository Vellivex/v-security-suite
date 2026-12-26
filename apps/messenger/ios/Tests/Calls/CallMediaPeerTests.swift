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
private struct PeerMediaStopped: Error {
    let reason: String
    init(_ value: Any?) {
        let code = value as? String ?? ""
        let known = ["network","route","protection","voice","media","negotiation","background","preview","cameraOff"]
        reason = known.contains(code) ? code : "other"
    }
}

private final class CallFixtureSocket: @unchecked Sendable {
    // The descriptor is immutable and only the serial queue reads and writes.
    // A slow JVM startup must not stall UIKit or WebKit's message handlers.
    private let queue = DispatchQueue(label: "com.vellivex.tests.call.media")
    private let fd: Int32
    init() throws {
        let socketID = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP)
        guard socketID >= 0 else { throw CallFailure.signal }
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = UInt16(39742).bigEndian
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        // A fresh Android context and JVM may both cold-start while the
        // simulator is busy. The exchange keeps its original media deadline.
        var timeout = timeval(tv_sec: 65, tv_usec: 0)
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

    @MainActor func request(_ body: [String: Any]) async throws -> [String: Any] {
        try Task.checkCancellation()
        let data = try JSONSerialization.data(withJSONObject: body) + Data([10])
        let bytes: Data = try await withCheckedThrowingContinuation { continuation in
            queue.async { [self] in
                continuation.resume(with: Result { try exchange(data) })
            }
        }
        try Task.checkCancellation()
        guard let reply = try JSONSerialization.jsonObject(with: bytes) as? [String: Any] else { throw CallFailure.media }
        guard reply["ok"] as? Bool == true else { throw PeerMediaStopped(reply["reason"]) }
        return reply
    }

    // The serial queue owns the subsequent, shorter per-message timeout.
    private func exchange(_ data: Data) throws -> Data {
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
        guard bytes.count <= 260_000, bytes.last == 10 else { throw CallFailure.signal }
        var timeout = timeval(tv_sec:20,tv_usec:0)
        _ = setsockopt(fd,SOL_SOCKET,SO_RCVTIMEO,&timeout,socklen_t(MemoryLayout.size(ofValue:timeout)))
        _ = setsockopt(fd,SOL_SOCKET,SO_SNDTIMEO,&timeout,socklen_t(MemoryLayout.size(ofValue:timeout)))
        return bytes
    }
}

final class CallMediaPeerTests: XCTestCase {
    // Shared exact generator extracted by call_media_peer.mjs. No native capture,
    // external ICE services, rewritten SDP or synthetic getStats() results.
    private static let generator = #"""
    (() => {
      'use strict';
      const NativePeer = window.RTCPeerConnection, fixtureNavigator = window.navigator;
      const contexts = [], timers = [], tracks = [], nodes = [];
      let peer, route, final;
      // Return only test milestones and standard exception names, never messages.
      let stage='setup', fault='none';
      function failed(error) {
        const known=['AbortError','InvalidStateError','NotAllowedError','NotFoundError','NotReadableError',
          'NotSupportedError','OperationError','RangeError','SecurityError','TypeError','TimeoutError'];
        fault=known.includes(error?.name)?error.name:'other';
      }
      // One immutable choice per page. Allow no public TURN or STUN endpoint.
      window.vxSetRoute = relay => {
        if (route!==undefined || peer || navigator!==fixtureNavigator || navigator.mediaDevices!==devices) return false;
        if (relay===null) { route=null; return true; }
        if (!Array.isArray(relay?.urls) || relay.urls.length!==1 || typeof relay.urls[0]!=='string') return false;
        const match=/^turn:127\.0\.0\.1:([1-9]\d{0,4})\?transport=udp$/.exec(relay.urls[0]);
        if (!match || Number(match[1])>65535 || typeof relay.username!=='string' || !relay.username ||
            typeof relay.credential!=='string' || !relay.credential) return false;
        route=relay.urls[0];
        return true;
      };
      function checkRoute(config) {
        const servers=config.iceServers;
        if (route===undefined || !Array.isArray(servers) ||
            config.iceTransportPolicy!==(route?'relay':'all') || servers.length!==(route?1:0)) throw Error();
        if (route && (!Array.isArray(servers[0].urls) || servers[0].urls.length!==1 ||
            servers[0].urls[0]!==route || servers[0].url!==undefined)) throw Error();
      }
      // Snapshot milestones before callStop closes the peer. Never return
      // descriptions, browser messages, TURN credentials or ICE addresses.
      let candidate=false, iceError=false, paired=false, remoteAudio=false;
      window.vxDiagnostic = () => final ?? [
        stage, fault, !!route, tracks.some(t=>t.kind==='audio'), contexts.some(c=>c.state==='running'), !!peer,
        !!peer?.getTransceivers().some(t=>t.sender.transform),
        !!peer?.getTransceivers().some(t=>t.receiver.transform),
        !!peer?.localDescription, candidate, iceError, !!peer?.remoteDescription, paired, remoteAudio
      ];
      window.RTCPeerConnection = class extends NativePeer {
        constructor(config) {
          stage='config';
          try {
            checkRoute(config);
            stage='construct';
            super(config);
          } catch (error) { failed(error); throw error; }
          stage='peer';
          peer = this;
          final=undefined;
          this.addEventListener('icecandidate',e=>{if (e.candidate?.candidate) candidate=true;});
          this.addEventListener('icecandidateerror',()=>{iceError=true;});
          this.addEventListener('iceconnectionstatechange',()=>{
            if (['connected','completed'].includes(this.iceConnectionState)) paired=true;
          });
          this.addEventListener('track',e=>{if (e.track.kind==='audio') remoteAudio=true;});
        }
        setConfiguration(config) {
          checkRoute(config);
          super.setConfiguration(config);
        }
        close() {
          try { final=window.vxDiagnostic(); } catch {}
          super.close();
        }
      };
      async function resume(ctx) {
        // WebKit may resolve resume before its audio service reports a
        // running graph. Never create tracks on a suspended context.
        let timer, changed;
        const running = new Promise((resolve,reject)=>{
          changed = () => {
            if (ctx.state==='running') resolve();
            if (ctx.state==='closed') reject(new DOMException('','InvalidStateError'));
          };
          ctx.addEventListener('statechange',changed);
          changed();
        });
        try {
          const limit = new Promise((_,reject)=>{
            timer=setTimeout(()=>reject(new DOMException('','TimeoutError')),8000);
          });
          await Promise.race([Promise.all([ctx.resume(),running]),limit]);
          if (ctx.state!=='running') throw new DOMException('','InvalidStateError');
        } finally {
          clearTimeout(timer);
          ctx.removeEventListener('statechange',changed);
        }
      }
      async function capture(request) {
        stage='stream';
        const stream = new MediaStream();
        if (request.audio) {
          const ctx = contexts[0];
          if (ctx.state!=='running') { stage='resume'; await resume(ctx); }
          stage='tone';
          const tone = ctx.createOscillator(), level = ctx.createGain();
          stage='destination';
          const output = ctx.createMediaStreamDestination();
          tone.frequency.value = 490;
          level.gain.value = 0.045;
          stage='connect';
          tone.connect(level);
          level.connect(output);
          nodes.push(tone,level,output);
          tone.start();
          stage='audio';
          const track=output.stream.getAudioTracks()[0];
          if (track?.readyState!=='live') throw new DOMException('','InvalidStateError');
          stream.addTrack(track);
          tracks.push(track);
        }
        if (request.video) {
          stage='canvas';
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
          const track=canvas.captureStream(10).getVideoTracks()[0];
          stream.addTrack(track);
          tracks.push(track);
        }
        stage='acquired';
        return stream;
      }
      // Keep the same Navigator and synthetic capture function across worker
      // startup, even if WebKit recreates its native MediaDevices wrapper.
      // The fixture has no reference to native capture and no fallback to it.
      const devices=Object.freeze({getUserMedia:async request=>{
        try { return await capture(request); }
        catch (error) { failed(error); throw error; }
      }});
      window.vxLocalOnly = () => !peer;
      window.vxSample = async () => {
        if (!peer) return {audio:false,frames:0,capturedVideo:tracks.some(t=>t.kind==='video')};
        const stats = [...(await peer.getStats()).values()].filter(row =>
          row.type==='inbound-rtp' && row.bytesReceived>0 && row.packetsReceived>2);
        const audio = stats.find(x => (x.kind||x.mediaType)==='audio');
        const video = stats.find(x => (x.kind||x.mediaType)==='video');
        const speaker = document.getElementById('remote'), screen = document.getElementById('picture');
        const playing = !speaker.muted && !speaker.paused && speaker.currentTime>0 &&
          speaker.srcObject?.getAudioTracks().some(t=>t.readyState==='live' && !t.muted);
        return {
          packets:audio?.packetsReceived || 0,
          processedAudio:peer.getSenders().some(s=>s.track?.kind==='audio' && !tracks.includes(s.track)),
          audio:!!(playing && audio && (audio.totalAudioEnergy>0 ||
            (audio.totalAudioEnergy===undefined && audio.totalSamplesReceived>0))),
          capturedVideo:tracks.some(t=>t.kind==='video'),
          transformed:peer.getSenders().filter(s=>s.track).length===2 &&
            peer.getSenders().filter(s=>s.track).every(s=>!tracks.includes(s.track)),
          frames:video && screen.videoWidth>0 && screen.currentTime>0 ? (video.framesDecoded||0) : 0
        };
      };
      window.vxDisposeSample = async () => {
        timers.forEach(clearInterval);
        tracks.forEach(t=>t.stop());
        nodes.forEach(node=>node.disconnect());
        await Promise.all(contexts.map(ctx=>ctx.state==='closed'?undefined:ctx.close()));
        return contexts.every(ctx=>ctx.state==='closed') &&
          tracks.every(t=>t.readyState==='ended') && (!peer || peer.signalingState==='closed');
      };
      // Start a silent Web Audio graph during the browser evaluation. Do not
      // rely on user activation surviving IPC, invitation and worker setup.
      // Create tracks only when the protected call actually requests them.
      return (async () => {
        try {
          stage='devices';
          Object.defineProperty(fixtureNavigator,'mediaDevices',{value:devices,configurable:false});
          if (navigator.mediaDevices!==devices) return false;
          stage='context';
          const ctx=new AudioContext({sampleRate:48000,latencyHint:'interactive'});
          contexts.push(ctx);
          stage='warmup';
          await resume(ctx);
          stage='ready';
          return true;
        } catch (error) { failed(error); return false; }
      })();
    })()
    """#

    // Standalone WebKit check on a fresh page. Delay only the initial start
    // signal. No acknowledgement is simulated, logged or sent to a peer.
    private static let delayedStartup = #"""
    (async () => {
      const Native = window.Worker;
      const material = () => btoa(String.fromCharCode(...crypto.getRandomValues(new Uint8Array(32))))
        .replaceAll('+','-').replaceAll('/','_').replaceAll('=','');
      async function check(stalled) {
        let launches=0, acknowledgements=0, sent=false, fault=false, timer, channel;
        window.Worker = function(...args) {
          const worker = new Native(...args);
          const post = worker.postMessage.bind(worker);
          worker.addEventListener('message',event=>{
            if (event.data?.kind==='enable' && event.data.data?.enabled===true) acknowledgements++;
          });
          worker.postMessage = function(body,...rest) {
            if (body?.kind!=='init') return post(body,...rest);
            launches++;
            if (!stalled) timer=setTimeout(()=>{sent=true;post(body,...rest);},6500);
          };
          return worker;
        };
        const started=performance.now();
        try {
          channel=await window.VellivexMedia([material(),material()],'Vellivex direct media 2',()=>{fault=true;});
          return !stalled && sent && launches===1 && acknowledgements===2 && !fault;
        } catch {
          return stalled && launches===1 && !sent && acknowledgements===0 && performance.now()-started>=17500;
        } finally {
          clearTimeout(timer);
          channel?.close();
          window.Worker=Native;
        }
      }
      return (await check(false)) && (await check(true));
    })()
    """#

    @MainActor func testAcknowledgedWorkerStartupAndBoundedFailureBeforeCapture() async throws {
        let window = try await hostWindow()
        var unexpected = false
        let browser = try CallBrowser(microphone:false,camera:false,authorized:{ true }) { kind,_ in
            if kind == "send" || kind == "failure" { unexpected = true }
        }
        defer { browser.stop() }
        browser.view.frame = window.bounds
        window.addSubview(browser.view)
        try await browser.waitUntilReady(preview:false)
        let valid = try await browser.view.callAsyncJavaScript("return await " + Self.delayedStartup,
            arguments:[:], in:nil, contentWorld:.page)
        XCTAssertEqual(valid as? Bool,true,"Slow protection startup or bounded failure did not meet the media gate")
        XCTAssertFalse(unexpected)
        XCTAssertEqual(browser.view.microphoneCaptureState,.none)
        XCTAssertEqual(browser.view.cameraCaptureState,.none)
    }

    @MainActor func testGeneratedVoiceFromIPhoneToAndroid() async throws {
        try await exchange(video: false, iPhoneCaller: true)
    }

    @MainActor func testProtectedVideoFromAndroidToIPhoneWithLocalEffects() async throws {
        try await exchange(video: true, iPhoneCaller: false)
    }

    @MainActor func testGeneratedVoiceFromAndroidToIPhone() async throws {
        try await exchange(video: false, iPhoneCaller: false)
    }

    @MainActor func testProtectedVideoFromIPhoneToAndroidWithLocalEffects() async throws {
        try await exchange(video: true, iPhoneCaller: true)
    }

    @MainActor func testAnswerVideoWithoutCamera() async throws {
        try await exchange(video: true, iPhoneCaller: false, receiveOnly: true)
    }

    // Ask only about fixed, public browser capabilities. Never forward a
    // returned string or raw exception to CI. Diagnostic results cannot grant
    // permission, install fallback transforms, or mark the app ready.
    @MainActor private func readiness(_ browser: CallBrowser) async -> String {
        let state = browser.startupState
        let checks = #"""
        (() => [
          window.isSecureContext === true,
          location.origin === 'https://call.invalid',
          document.readyState === 'interactive' || document.readyState === 'complete',
          !document.hidden,
          typeof window.webkit?.messageHandlers?.vxCall?.postMessage === 'function',
          typeof window.vxSupported === 'function',
          typeof window.MessengerCall?.ready === 'function',
          typeof window.callStart === 'function',
          typeof navigator.mediaDevices?.getUserMedia === 'function',
          typeof RTCPeerConnection === 'function',
          typeof RTCRtpScriptTransform === 'function',
          'transform' in (window.RTCRtpSender?.prototype ?? {}),
          'transform' in (window.RTCRtpReceiver?.prototype ?? {}),
          typeof window.RTCRtpTransceiver?.prototype?.setCodecPreferences === 'function',
          !!window.crypto?.subtle,
          typeof Worker === 'function'
        ])()
        """#
        let names = ["secure","origin","dom","visible","handler","adapter","bridge","client","capture",
                     "peer","scriptTransform","senderTransform","receiverTransform","codec","subtle","worker"]
        guard let output = try? await browser.view.evaluateJavaScript(checks),
              let capabilities = output as? [Bool], capabilities.count == names.count
        else { return state + " probe=unavailable" }
        let missing = names.indices.filter { !capabilities[$0] }.map { names[$0] }
        return state + " missing=" + (missing.isEmpty ? "none" : missing.joined(separator: ","))
    }

    @MainActor private func diagnostics(_ browser: CallBrowser) async -> String {
        let names = ["turn","mic","running","pc","sender","receiver","local","ice","iceError","remote","paired","speaker"]
        let stages = ["setup","devices","context","warmup","ready","stream","resume","tone","destination",
                      "connect","audio","canvas","acquired","config","construct","peer"]
        let faults = ["none","AbortError","InvalidStateError","NotAllowedError","NotFoundError","NotReadableError",
                      "NotSupportedError","OperationError","RangeError","SecurityError","TypeError","TimeoutError","other"]
        guard let data = (try? await browser.view.evaluateJavaScript("window.vxDiagnostic()")) as? [Any],
              data.count == names.count + 2, let stage = data[0] as? String, stages.contains(stage),
              let fault = data[1] as? String, faults.contains(fault),
              let flags = Array(data.dropFirst(2)) as? [Bool] else { return "probe=unavailable" }
        return "stage=" + stage + " error=" + fault + " " +
            names.indices.map { names[$0] + (flags[$0] ? "=1" : "=0") }.joined(separator:" ")
    }

    @MainActor func testCallOptionsKeepBooleanAndNullTypes() throws {
        let encoded = try CallBrowser.argumentData([true,false,NSNull(),["relay":true],0,1,"sample"])
        XCTAssertEqual(encoded,#"[true,false,null,{"relay":true},0,1,"sample"]"#)
        XCTAssertThrowsError(try CallBrowser.argumentData([Date()]))
        XCTAssertThrowsError(try CallBrowser.argumentData([Double.infinity]))
    }

    @MainActor private func hostWindow() async throws -> UIWindow {
        for _ in 0..<300 {
            if UIApplication.shared.applicationState == .active,
               let window = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene })
                .flatMap(\.windows).first(where: { $0.isKeyWindow }) { return window }
            try await Task.sleep(for: .milliseconds(100))
        }
        throw CallFailure.denied
    }

    @MainActor private func exchange(video: Bool, iPhoneCaller: Bool, receiveOnly: Bool = false) async throws {
        let window = try await hostWindow()
        var pending = [String](), failure: String?, status = "waiting"
        let browser = try CallBrowser(microphone: false, camera: false, authorized: { true }) { kind, value in
            switch kind {
            case "send":
                if let message = value as? String { pending.append(message) } else { failure = "signal" }
            case "cameraOff": failure = "cameraOff"
            case "failure": failure = PeerMediaStopped(value).reason
            case "status": status = value as? String ?? ""
            default: break
            }
        }
        browser.view.frame = window.bounds
        window.addSubview(browser.view)
        // Await teardown on every exit before the next XCTest opens a new
        // WebKit audio context. A detached view may suspend unfinished work.
        addTeardownBlock { @MainActor in
            defer { browser.stop() }
            let stopped = try await browser.view.callAsyncJavaScript(
                "window.vxClose?.(); return window.vxDisposeSample ? await window.vxDisposeSample() : true",
                arguments:[:], in:nil, contentWorld:.page)
            XCTAssertEqual(stopped as? Bool,true,"Generated tracks or audio context outlived the call")
        }
        do {
            try await browser.waitUntilReady(preview: false)
        } catch {
            let summary = await readiness(browser)
            XCTFail("Protected WebKit startup failed. " + summary)
            return
        }
        let installed = try? await browser.view.callAsyncJavaScript("return await " + Self.generator,
            arguments:[:], in:nil, contentWorld:.page)
        guard installed as? Bool == true else {
            let summary = await diagnostics(browser)
            XCTFail("Generated media setup failed. " + summary)
            return
        }
        // Opening the loopback peer earlier needlessly burns its idle budget
        // while WebKit starts on slower runners.
        let peer = try CallFixtureSocket()
        // The Android process constructs or validates an actual invitation.
        // The in-process Swift endpoint sends and receives sealed SDP only.
        let room = "!test:example.test", android = "@android:example.test", ios = "@iphone:example.test"
        let invite: CallInvitation
        let response: [String: Any]
        if iPhoneCaller {
            invite = try CallInvitation.make(roomID: room, caller: ios, callee: android, video: video)
            let content = String(decoding: try invite.content(), as: UTF8.self)
            response = try await peer.request(["op":"start", "caller":false, "video":video, "invite":content])
        } else {
            response = try await peer.request(["op":"start", "caller":true, "video":video])
            let content = try XCTUnwrap(response["invite"] as? String)
            invite = try CallInvitation.parse(content: Data(content.utf8), roomID: room, sender: android, userID: ios)
        }
        XCTAssertEqual(invite.video, video)
        let cipher = try CallSignalCipher(invite, userID: ios)
        defer { cipher.close() }
        let camera = video && !receiveOnly
        var sequence = 0, challenged = false
        let relay: Any = response["relay"] ?? NSNull()
        let allowed = try await browser.view.callAsyncJavaScript("return window.vxSetRoute(relay)",
            arguments:["relay":relay], in:nil, contentWorld:.page)
        guard allowed as? Bool == true else { XCTFail("Invalid local media fixture"); return }
        try await browser.apply(.start, [iPhoneCaller,video,false,relay,response["relay"] != nil,camera,receiveOnly,false,false,
            try invite.mediaKeys(for:ios), video ? "Lower" : "Original",camera])
        let deadline = ContinuousClock.now.advanced(by:.seconds(55))
        var stable = 0
        var progress = "awaiting first sample"
        var previousLocal = 0, previousRemote = 0, previousPicture = 0, previousSent = 0
        while .now < deadline {
            if let failure {
                let summary = await diagnostics(browser)
                XCTFail("Protected iPhone media stopped. \(failure) received=\(sequence) \(summary) \(progress)")
                return
            }
            let outgoing = try pending.map { try cipher.seal($0) }
            pending.removeAll()
            let result: [String: Any]
            do {
                result = try await peer.request(["op":"exchange","signals":outgoing])
            } catch let stop as PeerMediaStopped {
                let summary = await diagnostics(browser)
                XCTFail("Android peer stopped. \(stop.reason) received=\(sequence) \(summary) \(progress)")
                return
            }
            guard let incoming = result["signals"] as? [String] else { throw CallFailure.signal }
            for encrypted in incoming {
                sequence += 1
                let signal = try cipher.open(encrypted, sequence: sequence)
                guard let packet = try JSONSerialization.jsonObject(with: Data(signal.utf8)) as? [String: Any],
                      let kind = packet["type"] as? String, ["accept","offer","answer"].contains(kind)
                else { throw CallFailure.signal }
                try await browser.apply(.receive,[packet])
            }
            let counters = try await browser.view.callAsyncJavaScript("return await window.vxSample()",
                arguments:[:], in:nil, contentWorld:.page) as? [String: Any]
            let sound = result["audio"] as? Bool == true && counters?["audio"] as? Bool == true
            // A timeout should distinguish a missing transport from failed playback.
            // The summary contains booleans only, with iPhone first in each pair.
            let flags = [status == "connected", result["connected"] as? Bool == true,
                         (counters?["packets"] as? Int ?? 0) > 0, (result["packets"] as? Int ?? 0) > 0,
                         counters?["audio"] as? Bool == true, result["audio"] as? Bool == true,
                         (counters?["frames"] as? Int ?? 0) > 0, (result["frames"] as? Int ?? 0) > 0]
            progress = "connected/packets/audio/video=" + flags.map { $0 ? "1" : "0" }.joined()
            if !camera {
                XCTAssertEqual(counters?["capturedVideo"] as? Bool, false)
                XCTAssertEqual(result["frames"] as? Int, 0)
                if receiveOnly && sound && !challenged {
                    challenged = true
                    try await browser.apply(.camera, [true])
                    try await browser.apply(.flip, [])
                    try await browser.apply(.mask, [true])
                    continue
                }
            }
            let sentVideo = counters?["transformed"] as? Bool == true && (result["frames"] as? Int ?? 0) >= 3
            let picture = !video || ((receiveOnly || sentVideo) && (counters?["frames"] as? Int ?? 0) >= 3)
            if status == "connected" && result["connected"] as? Bool == true && sound && picture {
                let local = counters?["packets"] as? Int ?? 0
                let remote = result["packets"] as? Int ?? 0
                let received = counters?["frames"] as? Int ?? 0
                let sent = result["frames"] as? Int ?? 0
                if local > previousLocal && remote > previousRemote &&
                    (!video || received > previousPicture) && (!camera || sent > previousSent) {
                    stable += 1
                    previousLocal = local
                    previousRemote = remote
                    previousPicture = received
                    previousSent = sent
                }
                if stable == 3 {
                    if receiveOnly { XCTAssertTrue(challenged) }
                    _ = try await peer.request(["op":"finish"])
                    return
                }
            } else { stable = 0 }
            try await Task.sleep(for:.milliseconds(220))
        }
        let summary = await diagnostics(browser)
        XCTFail("No stable, bidirectional decoded \(video ? "audio and video" : "audio") before timeout. \(summary) \(progress)")
    }
}
#endif
