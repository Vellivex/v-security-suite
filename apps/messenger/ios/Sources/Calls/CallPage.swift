// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

// No hosted page or remote javascript. These digests also guard the exact source
// boundaries of the WebKit adapter. Review the adapter on every Android upgrade.
enum CallPage {
    static let assets = [
        ("media-library", "55ca72c59dd25aac10091e5ff9a916a52d16e43c23828d903cdd75ead9968515"),
        ("media", "c172af46e22d18c03070424c327354e82a039baab676864586cfb09276669b32"),
        ("controls", "93469d39ca6c46e5ac8860e5322ede7d50f3ce8fd0b5ed94dd7727ce7d6e85b2"),
        ("voice-worklet-source", "59959778967f6fff00b5e011adb548f00803527eada3676fc9bcfa071f280d3f"),
        ("voice-chain", "bc279ccbdfe01fd7cf7b76a2d6d37d067aaf2225296f0150eae473aca64acbbc"),
        ("camera-mask", "eefd0ea20e2f1e1f8b0c702afb74a2e7b9da4b8bcb4fc207860128480bce4516"),
        ("client", "887db1060f1646fb5813d2dfefc64d09aa40ff28b8ca3b0ab86f2636f923bda6")
    ]

    static func render(_ root: URL? = Bundle.main.url(forResource: "messenger-call", withExtension: nil)) throws -> String {
        guard let root, root.isFileURL else { throw CallFailure.unsupported }
        var scripts = [bridge]
        for (name, digest) in assets {
            let data = try Data(contentsOf: root.appendingPathComponent(name + ".js"))
            guard SHA256.hash(data: data).map({ String(format:"%02x", $0) }).joined() == digest,
                  let source = String(data: data, encoding: .utf8),
                  !source.lowercased().contains("</script") else { throw CallFailure.unsupported }
            scripts.append(name == "media" ? try adapt(source) : source)
        }
        let nonce = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let tag = scripts.map { "<script nonce=\"\(nonce)\">\n\($0)\n</script>" }.joined()
        return """
        <!doctype html><html lang="en"><head><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-\(nonce)' blob:; worker-src blob:; style-src 'unsafe-inline'; media-src blob:; connect-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>
        html,body {margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:#0b131e;color:white}
        #picture,#preview {position:absolute;inset:0;width:100%;height:100%;object-fit:contain}
        #picture {touch-action:manipulation}
        #preview {transform:scaleX(-1)}
        </style></head><body>
        <audio id="remote" autoplay aria-label="Contact audio"></audio>
        <video id="picture" muted autoplay playsinline role="button" tabindex="0" aria-label="Contact video. Show or hide call controls"></video>
        <video id="local" hidden muted autoplay playsinline aria-label="Your camera"></video>
        <video id="preview" hidden muted autoplay playsinline aria-label="Local camera preview"></video>
        \(tag)</body></html>
        """
    }

    // Use LiveKit's native ScriptTransform path. Crypto, codec restrictions,
    // worker acknowledgement, frame format and endpoint inventory remain shared.
    private static func adapt(_ source: String) throws -> String {
        var js = source
        func replace(_ start: String, _ stop: String, with text: String) throws {
            guard let a = js.range(of: start),
                  let b = js.range(of: stop, range: a.upperBound..<js.endIndex) else { throw CallFailure.unsupported }
            js.replaceSubrange(a.lowerBound..<b.lowerBound, with: text)
        }
        try replace("// Require the fail-closed", "!Array.isArray(keys)", with: """
        if (!source || !window.isSecureContext || !window.vxSupported() ||
        """)
        try replace("[source],", "{type:'text/javascript", with: #"""
        [source + '\nif (typeof self.onrtctransform !== "function") throw Error();\n'],
        """#)
        // Hold the exact WebKit RTP wrappers across awaits and remote SDP
        // application. Releasing a wrapper can lose its WeakMap entry while
        // its native endpoint still owns the transform. Never adopt a transform
        // we did not install. Both setup errors and normal shutdown call close().
        try replace("new WeakSet()", ";", with: "new Map()")
        try replace("worker?.terminate();", "try {\n      worker = new Worker", with: """
          endpoints.clear();
          materials.length = 0;
          try { worker?.terminate(); } finally { URL.revokeObjectURL(url); }
        }
        function fatal() {
          if (closed) return;
          try { close(); } finally { failed(); }
        }
        """)
        // A cold WebKit worker can use most of its start budget before its
        // first reply. Grant a separate key-setup interval exactly once, on
        // initAck. Unrelated traffic cannot extend it. The outer native
        // deadline still bounds the call and capture needs both confirmations.
        try replace("timer = setTimeout(fault, 6000);", "identities.forEach(", with: """
        const started = performance.now();
        const setupLimit = started + 25000;
        let waitingUntil = started + 18000;
        let initialized = false;
        timer = setTimeout(fault, 18000);
        worker.onerror = worker.onmessageerror = fault;
        worker.onmessage = ({data: message}) => {
          if (closed) return;
          const now = performance.now();
          if ((!ready && now >= waitingUntil) || !message || message.kind === 'error') return fault();
          if (message.kind === 'enable' && (!initialized || !message.data)) return fault();
          if (message.kind === 'initAck') {
            if (initialized || ready || !materials.length) return fault();
            initialized = true;
            clearTimeout(timer);
            waitingUntil = Math.min(setupLimit, now + 20000);
            timer = setTimeout(fault, waitingUntil - now);
            try {
        """)
        try replace("materials.length = 0;\n          } else if", "message.kind === 'enable'", with: """
            } catch { return fault(); }
            finally { materials.length = 0; }
          } else if (
        """)
        try replace("function endpoint(", "function attach(pc)", with: """
        function endpoint(rtp, kind, video) {
          if (endpoints.has(rtp)) {
            if (rtp.transform !== endpoints.get(rtp)) blocked();
            return;
          }
          if (rtp.transform) blocked();
          const transform = new RTCRtpScriptTransform(worker, {
            kind, participantIdentity:kind==='encode'?'send':'receive', trackId:String(++next),
            codec:video?'vp8':undefined, hasPacketTrailer:false
          });
          rtp.transform = transform;
          if (rtp.transform !== transform) blocked();
          endpoints.set(rtp,transform);
        }
        """)
        try replace("pc.getConfiguration().encodedInsertableStreams !== true", ") blocked();",
                    with: "!worker || !pc.getTransceivers")
        return js
    }

    private static let bridge = #"""
    'use strict';
    (() => {
      const post = (kind, value='') => window.webkit.messageHandlers.vxCall.postMessage({kind,value});
      window.vxSupported = () => window.isSecureContext && !!navigator.mediaDevices?.getUserMedia &&
        typeof RTCRtpScriptTransform === 'function' && typeof RTCPeerConnection === 'function' &&
        'transform' in RTCRtpSender.prototype && 'transform' in RTCRtpReceiver.prototype &&
        typeof RTCRtpTransceiver.prototype.setCodecPreferences === 'function' && !!crypto.subtle;
      // Confirm that the WebKit worker can receive a non-extractable
      // CryptoKey before signalling or handing off actual media keys.
      // Use a disposable key, without deriving data or requesting media.
      let cancelProbe;
      window.vxProbeWorker = async budget => {
        if (closed || document.hidden || cancelProbe || !window.vxSupported() ||
            !Number.isFinite(budget) || budget <= 0 || budget > 45000) return false;
        const until = performance.now() + budget;
        const code = `self.onmessage = ({data}) => {
          self.postMessage(data instanceof CryptoKey && data.type === 'secret' &&
            data.extractable === false && data.algorithm.name === 'HKDF' &&
            data.usages.length === 2 && data.usages.includes('deriveBits') &&
            data.usages.includes('deriveKey'));
        };`;
        const valid = () => !closed && !document.hidden && performance.now() < until;
        return new Promise(resolve => {
          let url, worker, expired, settled = false;
          const finish = ok => {
            if (settled) return;
            settled = true;
            cancelProbe = undefined;
            clearTimeout(expired);
            try { worker?.terminate(); }
            finally {
              if (url) URL.revokeObjectURL(url);
              resolve(ok === true && valid());
            }
          };
          cancelProbe = () => finish(false);
          expired = setTimeout(cancelProbe, budget);
          try {
            url = URL.createObjectURL(new Blob([code], {type:'text/javascript'}));
            worker = new Worker(url, {type:'module',name:'call-readiness'});
            worker.onerror = worker.onmessageerror = cancelProbe;
            worker.onmessage = event => finish(event.data);
            const bytes = crypto.getRandomValues(new Uint8Array(32));
            let imported;
            try {
              imported = crypto.subtle.importKey('raw',bytes,'HKDF',false,['deriveBits','deriveKey']);
            } finally { bytes.fill(0); }
            imported.then(key => {
              if (settled || !valid()) return finish(false);
              worker.postMessage(key);
            }).catch(() => finish(false));
          } catch { finish(false); }
        });
      };
      window.MessengerCall = Object.freeze({
        ready:()=>post('ready'), status:v=>post('status',v), send:v=>post('send',v),
        failure:v=>post('failure',v), voiceChanged:v=>post('voice',v),
        routeHint:v=>{
          if (['audio','mic','nosend','sent','arrived','stats','relay','mixed','secure','busy','local','pairing'].includes(v))
            post('routeHint',v);
        },
        relayAudio:v=>{ if (typeof v === 'boolean') post('relayAudio',v ? 'tcp' : 'udp'); },
        cameraUnavailable:()=>post('cameraOff'), playbackPaused:v=>post('paused',!!v),
        canCaptureCamera:()=>!document.hidden, callActivity:()=>{}, toggleVideoControls:()=>post('toggleVideo')
      });
      // The native bars sit outside the page. Let the self-view travel
      // across the full web view, including short landscape layouts.
      document.addEventListener('DOMContentLoaded',()=>window.callPreviewInsets?.(0,0),{once:true});
      // Preview creates neither an RTCPeerConnection nor an invitation.
      // A fresh page is used for each preview and again for a real call.
      let closed=false, stream, chain, audio, recorder, url, timer;
      const preview = document.getElementById('preview');
      const stopCapture = () => {
        clearTimeout(timer);
        chain?.close();
        stream?.getTracks().forEach(t=>t.stop());
      };
      window.vxClose = () => {
        if (closed) return;
        closed=true;
        cancelProbe?.();
        window.callStop?.();
        if (recorder?.state === 'recording') recorder.stop();
        audio?.pause();
        if (url) URL.revokeObjectURL(url);
        stopCapture();
        preview.srcObject = null;
        preview.hidden = true;
      };
      function failure() {
        if (!closed) { window.vxClose(); post('failure','preview'); }
      }
      window.vxPreview = async (camera,voice,blur) => {
        stream = await navigator.mediaDevices.getUserMedia(camera ?
          {audio:false,video:{facingMode:'user',width:{ideal:640,max:960},height:{ideal:480,max:720},frameRate:{ideal:15,max:24}}} :
          {audio:{echoCancellation:true,noiseSuppression:true},video:false});
        if (closed) return stopCapture();
        if (camera) {
          const raw = stream.getVideoTracks()[0];
          if (blur) chain = window.VellivexCameraMask(raw,false,failure);
          const track = blur ? chain.track : raw;
          if (track.readyState !== 'live' || (blur && track === raw)) throw Error();
          preview.hidden = false;
          preview.srcObject = new MediaStream([track]);
          await preview.play();
          if (!closed) post('preview','camera');
          return;
        }
        const raw = stream.getAudioTracks()[0];
        if (voice !== 'Original') chain = await window.VellivexVoiceChain(raw,voice,false,failure);
        if (closed) return stopCapture();
        const track = voice==='Original' ? raw : chain.track;
        if (track.readyState !== 'live' || (voice!=='Original' && track===raw)) throw Error();
        recorder = new MediaRecorder(new MediaStream([track]));
        const chunks = [];
        recorder.onerror = failure;
        recorder.ondataavailable = e => { if (!closed && e.data.size) chunks.push(e.data); };
        recorder.onstop = () => {
          stopCapture();
          if (closed) return;
          if (!chunks.length) return failure();
          url = URL.createObjectURL(new Blob(chunks,{type:recorder.mimeType}));
          audio = new Audio(url);
          audio.onended = () => { if (!closed) post('preview','done'); };
          audio.onerror = failure;
          post('preview','play');
          audio.play().catch(failure);
        };
        recorder.start();
        timer = setTimeout(()=>{if (recorder.state==='recording') recorder.stop();},2500);
        post('preview','record');
      };
      document.addEventListener('visibilitychange',()=>{if(document.hidden && !closed) {
        window.vxClose(); post('failure','background');
      }});
    })();
    """#
}
