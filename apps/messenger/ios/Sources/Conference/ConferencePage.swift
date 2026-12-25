// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

// The page, workers and media guards ship together. A network location,
// invitation or Matrix message can never select the code loaded by WebKit.
struct ConferencePage {
    let html: String
    let setup: String

    init(fragment: String, voice: String, blur: Bool, saveData: Bool,
         root: URL? = Bundle.main.url(forResource:"messenger-call",withExtension:nil)) throws {
        guard let root, root.isFileURL, fragment.hasPrefix("#?"), fragment.utf8.count <= 32_768,
              ["Original","Lower","Higher","Deep","Bright"].contains(voice) else { throw VxFailure.invalid }
        func script(_ name: String, _ digest: String) throws -> String {
            let bytes = try Data(contentsOf:root.appendingPathComponent(name+".js"))
            guard SHA256.hash(data:bytes).map({String(format:"%02x",$0)}).joined() == digest,
                  let value = String(data:bytes,encoding:.utf8) else { throw VxFailure.unsupported }
            return value
        }
        let page = try Data(contentsOf:root.appendingPathComponent("conference.html"),options:.mappedIfSafe)
        guard page.count <= 20*1024*1024, let text = String(data:page,encoding:.utf8),
              text.hasPrefix("<!doctype html>"), text.contains("default-src 'none'"),
              text.contains("frame-src 'none'"), text.contains("base-uri 'none'"),
              text.contains("connect-src blob: data: https://messenger.vellivex.com wss://messenger.vellivex.com")
        else { throw VxFailure.unsupported }
        html = text
        // These are data values in a locally compiled WKUserScript, never HTML.
        let stamp = String(decoding:try JSONEncoder().encode(fragment),as:UTF8.self)
        var scripts = [Self.bootstrap,"setLocation(" + stamp + ");"]
        if saveData {
            scripts.append(try script("conference-data","2d5ea1a51bb3ea14bb9a8b840596c5a9557ef4c61a122dcfd8a8ab19860c77a7"))
        }
        if voice != "Original" || blur {
            scripts.append(try script("voice-worklet-source","59959778967f6fff00b5e011adb548f00803527eada3676fc9bcfa071f280d3f"))
            scripts.append(try script("voice-chain","bc279ccbdfe01fd7cf7b76a2d6d37d067aaf2225296f0150eae473aca64acbbc"))
            scripts.append(try script("camera-mask","eefd0ea20e2f1e1f8b0c702afb74a2e7b9da4b8bcb4fc207860128480bce4516"))
            let policy = try script("conference-protection","95db24ea982b0ecb45c1adb534b2ac7539f9326f0050016e6b5148245379d5fd")
            // Use the same bundled Blob audio worklet as direct iPhone calls.
            let androidPath = ",'/element-call/vellivex-voice-processor.js'"
            guard policy.components(separatedBy:androidPath).count == 2 else { throw VxFailure.unsupported }
            scripts.append(policy.replacingOccurrences(of:androidPath,with:""))
            scripts.append("window.VellivexConferenceProtection('" + voice + "'," + String(blur) + ");")
        }
        scripts.append(Self.guardICE)
        setup = scripts.joined(separator:"\n")
    }

    private static let bootstrap = #"""
    (() => {
      'use strict';
      const host = window.webkit.messageHandlers.vxConference;
      Object.defineProperty(window,'VellivexCallHost',{value:host});
      try {
        if (!window.isSecureContext || location.origin !== 'https://call.invalid' ||
            window.top !== window || !navigator.mediaDevices?.getUserMedia || !crypto.subtle ||
            typeof RTCRtpScriptTransform !== 'function' || typeof Worker !== 'function' ||
            !('transform' in RTCRtpSender.prototype) || !('transform' in RTCRtpReceiver.prototype)) throw Error();
        function setLocation(fragment) {
          const url = new URL(location.href);
          url.hash = fragment;
          history.replaceState(null,'',url.href);
          if (location.hash !== fragment) throw Error();
        }
    """#

    // HTTP CSP does not govern ICE. Filter both construction and every later
    // reconfiguration, stripping legacy URL aliases and third-party discovery.
    private static let guardICE = #"""
        const allowed = address => {
          if (typeof address !== 'string' || /[\x00-\x20\x7f]/.test(address)) return false;
          const parts = /^(?:stun|stuns|turn|turns):messenger\.vellivex\.com(?::([1-9][0-9]{0,4}))?(?:\?transport=(?:udp|tcp))?$/i.exec(address);
          return !!parts && (!parts[1] || Number(parts[1])<=65535);
        };
        const clean = input => {
          const iceServers = [];
          for (const server of input?.iceServers ?? []) {
            const urls = (Array.isArray(server.urls) ? server.urls : [server.urls]).filter(allowed);
            if (urls.length) iceServers.push({...server,url:undefined,urls});
          }
          return {...input,iceServers};
        };
        const native = globalThis.RTCPeerConnection;
        const configure = native.prototype.setConfiguration;
        if (typeof configure !== 'function') throw Error();
        native.prototype.setConfiguration = function(input) { return configure.call(this,clean(input)); };
        if (native.prototype.setConfiguration === configure) throw Error();
        const guarded = new Proxy(native,{
          construct(target,args,receiver) { return Reflect.construct(target,[clean(args[0])],receiver); }
        });
        if (globalThis.webkitRTCPeerConnection) {
          if (globalThis.webkitRTCPeerConnection!==native) throw Error();
          globalThis.webkitRTCPeerConnection=guarded;
          if (globalThis.webkitRTCPeerConnection!==guarded) throw Error();
        }
        globalThis.RTCPeerConnection=guarded;
        if (globalThis.RTCPeerConnection!==guarded) throw Error();
        addEventListener('message', event => {
          if (event.origin !== location.origin || event.source !== window) return;
          const value = event.data;
          if (value && typeof value==='object' &&
              ((value.api==='fromWidget' && !('response' in value)) ||
               (value.api==='toWidget' && 'response' in value))) {
            host.postMessage(JSON.stringify(value));
          }
        });
        document.addEventListener('visibilitychange',()=>{
          if (document.hidden) host.postMessage('conference-hidden');
        });
        host.postMessage('conference-ice-ready');
      } catch {
        window.stop();
        host.postMessage('conference-ice-unavailable');
      }
    })();
    """#
}
