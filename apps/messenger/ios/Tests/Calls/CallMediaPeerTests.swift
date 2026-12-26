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

    @MainActor func request(_ body: [String: Any]) async throws -> [String: Any] {
        try Task.checkCancellation()
        let data = try JSONSerialization.data(withJSONObject: body) + Data([10])
        let bytes: Data = try await withCheckedThrowingContinuation { continuation in
            queue.async { [self] in
                continuation.resume(with: Result { try exchange(data) })
            }
        }
        try Task.checkCancellation()
        guard let reply = try JSONSerialization.jsonObject(with: bytes) as? [String: Any],
              reply["ok"] as? Bool == true else { throw CallFailure.media }
        return reply
    }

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
        return bytes
    }
}

final class CallMediaPeerTests: XCTestCase {
    // Shared exact generator extracted by call_media_peer.mjs. No native capture,
    // external ICE services, rewritten SDP or synthetic getStats() results.
    private static let generator = #"""
    (() => {
      'use strict';
      const NativePeer = window.RTCPeerConnection;
      const tones = new Set(), timers = [], tracks = [];
      let preparedTone, preparing = false, disposed = false;
      // Test diagnostics are fixed flags. Never collect a key, worker payload,
      // address, SDP, exception text or media sample in the failure report.
      let peer;
      const seen = new Set();
      window.vxProgress = () => [
        seen.has('worker'), seen.has('initAck'), seen.has('enable'),
        seen.has('workerError'), seen.has('workerMessageError'), seen.has('keyError'),
        seen.has('capture'), tracks.length>0, seen.has('construct'), !!peer,
        seen.has('audio'), seen.has('video'), seen.has('sendTransform'),
        seen.has('receiveTransform'), seen.has('local'), seen.has('remote'),
        seen.has('candidate'), seen.has('pair'), seen.has('track'), fixtureReady(),
        seen.has('sendKey'), seen.has('receiveKey'), seen.has('sentKeys'), seen.has('cloneError'),
        seen.has('tone'), seen.has('clock'), seen.has('rebuild'), seen.has('rejected'),
        seen.has('interrupted'), seen.has('stalled'), seen.has('handoff')
      ];
      window.Worker = new Proxy(window.Worker, {construct(target,args) {
        const worker = Reflect.construct(target,args);
        seen.add('worker');
        const deliver = worker.postMessage.bind(worker);
        worker.postMessage = (packet,...args) => {
          try {
            const result = deliver(packet,...args);
            if (packet?.kind === 'setKey') seen.add('sentKeys');
            return result;
          } catch (error) {
            seen.add('cloneError');
            throw error;
          }
        };
        worker.addEventListener('error', () => seen.add('workerError'));
        worker.addEventListener('messageerror', () => seen.add('workerMessageError'));
        worker.addEventListener('message', event => {
          if (event.data?.kind === 'initAck') seen.add('initAck');
          if (event.data?.kind === 'enable') {
            seen.add('enable');
            if (event.data.data?.participantIdentity === 'send') seen.add('sendKey');
            if (event.data.data?.participantIdentity === 'receive') seen.add('receiveKey');
          }
          if (event.data?.kind === 'error') seen.add('keyError');
        });
        return worker;
      }});
      window.RTCPeerConnection = class extends NativePeer {
        constructor(config) {
          if (!Array.isArray(config.iceServers) || config.iceServers.length || config.iceTransportPolicy !== 'all') throw Error();
          seen.add('construct');
          super(config);
          peer = this;
          this.addEventListener('icecandidate', event => { if (event.candidate) seen.add('candidate'); });
          this.addEventListener('iceconnectionstatechange', () => {
            if (['connected','completed'].includes(this.iceConnectionState)) seen.add('pair');
          });
          this.addEventListener('track', () => seen.add('track'));
        }
        close() {
          try {
            if (this.localDescription) seen.add('local');
            if (this.remoteDescription) seen.add('remote');
            for (const slot of this.getTransceivers()) {
              if (slot.receiver.track.kind === 'audio') seen.add('audio');
              if (slot.receiver.track.kind === 'video') seen.add('video');
              if (slot.sender.transform) seen.add('sendTransform');
              if (slot.receiver.transform) seen.add('receiveTransform');
            }
          } finally { super.close(); }
        }
        setConfiguration(config) {
          if (config.iceServers?.length) throw Error();
          super.setConfiguration(config);
        }
      };
      // Retain the actual MediaDevices wrapper for this page across worker
      // setup. A newly materialised WebKit wrapper could otherwise lose a
      // test-only override and request a real microphone from the simulator.
      const owner = navigator, devices = owner.mediaDevices;
      // Synthetic audio stays in a MediaStream destination. Never connect to
      // speakers, request permission, start a camera or construct a peer here.
      function discardTone(source) {
        if (!tones.delete(source)) return;
        source.track?.stop();
        try { source.tone?.stop(); } catch {}
        try { source.ctx.close().catch(()=>{}); } catch {}
      }
      function liveTone(source) {
        return !disposed && !document.hidden && tones.has(source) &&
          source.ctx.state==='running' && source.track.readyState==='live';
      }
      async function makeTone() {
        const source = {ctx:new AudioContext({latencyHint:'interactive'})};
        tones.add(source);
        try {
          const ctx=source.ctx;
          source.tone=ctx.createOscillator();
          source.level=ctx.createGain();
          source.output=ctx.createMediaStreamDestination();
          source.track=source.output.stream.getAudioTracks()[0];
          source.tone.frequency.value=490;
          source.level.gain.value=0.045;
          source.tone.connect(source.level).connect(source.output);
          source.tone.start();
          seen.add('tone');
          // A resume promise can remain pending. A promise resolving alone
          // also cannot prove that Web Audio renders. Require a live track
          // and a moving audio clock while this page stays in the foreground.
          const first=ctx.currentTime, end=performance.now()+4000;
          let rejected=false;
          if (ctx.state!=='running') ctx.resume().catch(()=>{ rejected=true; });
          while (!disposed && !document.hidden && !rejected && performance.now()<end &&
                 ctx.state!=='closed' && source.track?.readyState==='live') {
            if (ctx.state==='interrupted') seen.add('interrupted');
            if (liveTone(source) && ctx.currentTime-first>=0.01) {
              seen.add('clock');
              return source;
            }
            await new Promise(resolve=>setTimeout(resolve,25));
          }
          seen.add(rejected?'rejected':'stalled');
          throw Error();
        } catch (error) {
          discardTone(source);
          throw error;
        }
      }
      window.vxPrepareTone = async () => {
        const allowed=()=>!disposed && !document.hidden && !preparedTone &&
          !seen.has('capture') && fixtureReady() && !peer;
        if (preparing || !allowed()) return false;
        preparing=true;
        try {
          // One clean replacement is allowed only before the invitation.
          // Never restart an exchange or manufacture a successful result.
          for (let attempt=0;attempt<2 && allowed();attempt++) {
            if (attempt) seen.add('rebuild');
            let source;
            try { source=await makeTone(); } catch { continue; }
            if (!allowed() || !liveTone(source)) { discardTone(source); return false; }
            preparedTone=source;
            return true;
          }
          return false;
        } finally { preparing=false; }
      };
      const sample = async request => {
        if (disposed || preparing || document.hidden) throw Error();
        seen.add('capture');
        const stream = new MediaStream();
        if (request.audio) {
          const source=preparedTone || await makeTone();
          preparedTone=undefined;
          if (!liveTone(source)) { discardTone(source); throw Error(); }
          stream.addTrack(source.track);
          seen.add('handoff');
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
      };
      Object.defineProperty(devices,'getUserMedia',{value:sample});
      Object.defineProperty(owner,'mediaDevices',{value:devices});
      const fixtureReady = () => navigator===owner && navigator.mediaDevices===devices &&
        devices.getUserMedia===sample;
      window.vxLocalOnly = () => fixtureReady() && !peer;
      // Do not queue a stats request ahead of exchanging an offer or answer.
      // The same fixture runs in Chromium and WebKit. A pending or replaced
      // transport provides no evidence of received media on either endpoint.
      const measurable = pc => pc && pc.signalingState==='stable' &&
        (pc.iceConnectionState==='connected' || pc.iceConnectionState==='completed');
      const waiting = () => ({audio:false,frames:0,capturedVideo:tracks.some(t=>t.kind==='video')});
      window.vxSample = async () => {
        const current = peer;
        if (!measurable(current)) return waiting();
        const report = await current.getStats();
        if (current!==peer || !measurable(current)) return waiting();
        const stats = [...report.values()].filter(row =>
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
      window.vxDisposeSample = () => {
        if (disposed) return;
        disposed=true;
        preparedTone=undefined;
        timers.forEach(clearInterval);
        tracks.forEach(t=>t.stop());
        tones.forEach(discardTone);
      };
      return fixtureReady();
    })()
    """#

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

    @MainActor private func progress(_ browser: CallBrowser) async -> String {
        let labels = ["wk","in","en","wkErr","msgErr","keyErr","cap","src",
                      "new","pc","a","v","tx","rx","loc","rem","ice","pair","track","fixture","keyTx","keyRx","sentKeys","cloneError",
                      "tone","clock","rebuild","rejected","interrupted","stalled","handoff"]
        guard let output = try? await browser.view.evaluateJavaScript("window.vxProgress()"),
              let flags = output as? [Bool], flags.count == labels.count else { return browser.startupState }
        return "seen=" + labels.indices.filter { flags[$0] }.map { labels[$0] }.joined(separator: ",")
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
        // Never send exception text, envelopes or device details to CI.
        // A missing loopback fixture must still be a skip outside CI.
        var stage = "foreground"
        do {
            try await runExchange(video: video, iPhoneCaller: iPhoneCaller, receiveOnly: receiveOnly) { stage = $0 }
        } catch {
            if stage == "open fixture" { throw error }
            let category: String
            if let cause = error as? CallFailure {
                switch cause {
                case .signal: category = "signal"
                case .media: category = "media"
                case .stale: category = "stale"
                case .sequence: category = "sequence"
                case .denied: category = "denied"
                default: category = "call"
                }
            } else if error is CancellationError {
                category = "cancelled"
            } else if let web = error as? WKError {
                category = "WebKit " + String(web.code.rawValue)
            } else {
                category = "other"
            }
            XCTFail("Paired exchange failed during " + stage + " (" + category + ")")
        }
    }

    @MainActor private func runExchange(video: Bool, iPhoneCaller: Bool, receiveOnly: Bool,
                                        stage: (String) -> Void) async throws {
        let window = try await hostWindow()
        var pending = [String](), failure: String?, status = "waiting"
        let reasons = ["media","negotiation","network","protection","voice","route","background","preview"]
        stage("create web view")
        let browser = try CallBrowser(microphone: false, camera: false, authorized: { true }) { kind, value in
            switch kind {
            case "send":
                if let message = value as? String { pending.append(message) } else { failure = "signal" }
            case "failure":
                let reason = reasons.first { $0 == (value as? String) } ?? "other"
                failure = failure ?? reason
            case "cameraOff": failure = failure ?? "cameraOff"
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
        do {
            try await browser.waitUntilReady(preview: false)
        } catch {
            let summary = await readiness(browser)
            XCTFail("Protected WebKit startup failed. " + summary)
            return
        }
        stage("install generator")
        let installed = try await browser.view.evaluateJavaScript(Self.generator)
        guard installed as? Bool == true else { XCTFail("Generated media setup failed"); return }
        stage("prepare synthetic audio")
        let toneReady = try await browser.view.callAsyncJavaScript(
            "return await window.vxPrepareTone() && window.vxLocalOnly()",
            arguments: [:], in: nil, contentWorld: .page)
        guard toneReady as? Bool == true, pending.isEmpty, failure == nil else {
            let stages = await progress(browser)
            XCTFail("Synthetic audio did not start before signalling. " + stages)
            return
        }
        // Opening the loopback peer earlier needlessly burns its idle budget
        // while WebKit starts on slower runners.
        stage("open fixture")
        let peer = try CallFixtureSocket()
        // The Android process constructs or validates an actual invitation.
        // The in-process Swift endpoint sends and receives sealed SDP only.
        let room = "!test:example.test", android = "@android:example.test", ios = "@iphone:example.test"
        stage("invitation")
        let invite: CallInvitation
        if iPhoneCaller {
            invite = try CallInvitation.make(roomID: room, caller: ios, callee: android, video: video)
            let content = String(decoding: try invite.content(), as: UTF8.self)
            stage("start counterpart")
            _ = try await peer.request(["op":"start", "caller":false, "video":video, "invite":content])
        } else {
            stage("start counterpart")
            let response = try await peer.request(["op":"start", "caller":true, "video":video])
            stage("parse invitation")
            let content = try XCTUnwrap(response["invite"] as? String)
            invite = try CallInvitation.parse(content: Data(content.utf8), roomID: room, sender: android, userID: ios)
        }
        XCTAssertEqual(invite.video, video)
        stage("prepare exchange")
        let cipher = try CallSignalCipher(invite, userID: ios)
        defer { cipher.close() }
        let camera = video && !receiveOnly
        var sequence = 0, challenged = false
        stage("start WebKit")
        try await browser.apply(.start, [iPhoneCaller,video,false,NSNull(),false,camera,receiveOnly,false,false,
            try invite.mediaKeys(for:ios), video ? "Lower" : "Original",camera])
        let deadline = ContinuousClock.now.advanced(by:.seconds(55))
        var stable = 0
        var previousLocal = 0, previousRemote = 0, previousPicture = 0, previousSent = 0
        while .now < deadline {
            if let failure {
                let stages = await progress(browser)
                XCTFail("Protected iPhone media stopped. " + failure + " " + stages)
                return
            }
            stage("send signal")
            let outgoing = try pending.map { try cipher.seal($0) }
            pending.removeAll()
            stage("exchange with counterpart")
            let result: [String:Any]
            do {
                result = try await peer.request(["op":"exchange","signals":outgoing])
            } catch {
                // Report only the fixed capability flags, never messages or signaling data.
                stage("exchange with counterpart " + (await progress(browser)))
                throw error
            }
            guard let incoming = result["signals"] as? [String] else { throw CallFailure.signal }
            for encrypted in incoming {
                sequence += 1
                stage("read signal")
                let signal = try cipher.open(encrypted, sequence: sequence)
                guard let packet = try JSONSerialization.jsonObject(with: Data(signal.utf8)) as? [String: Any],
                      let kind = packet["type"] as? String, ["accept","offer","answer"].contains(kind)
                else { throw CallFailure.signal }
                stage("deliver signal")
                try await browser.apply(.receive,[packet])
            }
            stage("read media counters")
            let counters = try await browser.view.callAsyncJavaScript("return await window.vxSample()",
                arguments:[:], in:nil, contentWorld:.page) as? [String: Any]
            let sound = result["audio"] as? Bool == true && counters?["audio"] as? Bool == true
            if !camera {
                XCTAssertEqual(counters?["capturedVideo"] as? Bool, false)
                XCTAssertEqual(result["frames"] as? Int, 0)
                if receiveOnly && sound && !challenged {
                    challenged = true
                    stage("camera permission challenge")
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
                    stage("finish counterpart")
                    _ = try await peer.request(["op":"finish"])
                    return
                }
            } else { stable = 0 }
            stage("observe stability")
            try await Task.sleep(for:.milliseconds(220))
        }
        let stages = await progress(browser)
        XCTFail("No stable, bidirectional decoded \(video ? "audio and video" : "audio") before timeout " + stages)
    }
}
#endif
