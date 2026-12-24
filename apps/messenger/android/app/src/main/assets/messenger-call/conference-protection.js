// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// Installed by the signed APK before the packaged conference widget loads.
// Every capture, including device changes and lobby probes, goes through
// the same saved policy. Never supply a raw fallback on errors.
window.VellivexConferenceProtection = (voice, masked) => {
  const host = window.VellivexCallHost;
  const chains = new Map();
  const allowed = new WeakMap();
  const media = navigator.mediaDevices;
  const protect = kind => kind === 'audio' ? voice !== 'Original' : masked;
  let retired = false;
  function close() {
    if (retired) return;
    retired = true;
    for (const [chain,tracks] of chains) {
      for (const track of tracks) track.stop();
      chain.close();
    }
    chains.clear();
  }
  function fail() {
    if (retired) return;
    try { close(); } finally { host.postMessage('conference-effects-unavailable'); }
  }
  function requireSafe(track) {
    if (track && typeof track !== 'string' && protect(track.kind) &&
        (retired || !allowed.has(track) || track.readyState !== 'live')) {
      fail();
      throw Error('Conference capture unavailable');
    }
  }
  function install(target, name, value) {
    // The packaged WebRTC adapter assigns compatibility shims in strict
    // mode, even on current Chromium. Accept the assignment without letting
    // it replace the protected entry point or abort widget start-up.
    Object.defineProperty(target,name,{get(){return value;},set(){},configurable:false});
    if (target[name] !== value) throw Error();
  }
  function wrap(target,name,verify) {
    const original = target[name];
    if (typeof original !== 'function') throw Error();
    install(target,name,function(...args) {
      verify(...args);
      return original.apply(this,args);
    });
  }
  try {
    const capture = media.getUserMedia;
    const devices = Object.getPrototypeOf(media);
    const tracks = MediaStreamTrack.prototype;
    const clone = tracks.clone;
    const stop = tracks.stop;
    const enabled = Object.getOwnPropertyDescriptor(tracks,'enabled');
    const voiceChain = window.VellivexVoiceChain;
    const cameraMask = window.VellivexCameraMask;
    if (typeof capture !== 'function' || typeof clone !== 'function' || typeof stop !== 'function' ||
        !enabled?.set || !enabled?.get || typeof masked !== 'boolean' ||
        !['Original','Lower','Higher','Deep','Bright'].includes(voice) ||
        (protect('audio') && typeof voiceChain !== 'function') ||
        (masked && typeof cameraMask !== 'function')) throw Error();

    // The widget may clone output tracks for a preview. Keep each original
    // camera or microphone only until the last consumer stops using it.
    function retain(track,chain) {
      allowed.set(track,chain);
      chains.get(chain).add(track);
      return track;
    }
    function sync(chain) {
      const consumers = chains.get(chain);
      if (!consumers) return;
      if (!consumers.size) {
        chains.delete(chain);
        chain.close();
      } else {
        chain.mute(!Array.from(consumers).some(t=>enabled.get.call(t)));
      }
    }
    install(tracks,'clone',function() {
      const chain = allowed.get(this);
      const copy = clone.call(this);
      return chain && chains.has(chain) && copy.readyState === 'live' ? retain(copy,chain) : copy;
    });
    const cloneStream = MediaStream.prototype.clone;
    install(MediaStream.prototype,'clone',function() {
      const list = this.getTracks();
      return list.some(t => allowed.has(t)) ? new MediaStream(list.map(t=>t.clone())) : cloneStream.call(this);
    });
    install(tracks,'stop',function() {
      const chain = allowed.get(this);
      stop.call(this);
      if (chain && chains.has(chain)) {
        allowed.delete(this);
        chains.get(chain).delete(this);
        sync(chain);
      }
    });
    Object.defineProperty(tracks,'enabled',{
      get:enabled.get,enumerable:enabled.enumerable,configurable:false,
      set(value) {
        enabled.set.call(this,value);
        const chain = allowed.get(this);
        if (chain) sync(chain);
      }
    });

    async function process(raw) {
      if (!protect(raw.kind)) return raw;
      const audio = raw.kind === 'audio';
      const result = audio ?
        await voiceChain(raw,voice,false,fail,'/element-call/vellivex-voice-processor.js') :
        cameraMask(raw,false,fail);
      if (audio) raw.stop();
      try {
        if (retired || !result.track || result.track === raw || result.track.kind !== raw.kind ||
            result.track.readyState !== 'live') throw Error();
        const chain = {
          mute: audio ? result.mute : muted=>{ raw.enabled = !muted; },
          close:result.close
        };
        chains.set(chain,new Set());
        // Retain an unexposed producer so muting or stopping a single public
        // clone never turns off a sibling clone or exposes an input track.
        return retain(result.track.clone(),chain);
      } catch (error) { result.close(); throw error; }
    }
    async function guarded(request) {
      if (retired) throw Error('Closed conference');
      const stream = await capture.call(media,request);
      const outgoing = [];
      try {
        for (const raw of stream.getTracks()) {
          if (retired || !['audio','video'].includes(raw.kind)) throw Error();
          outgoing.push(await process(raw));
        }
        if (retired) throw Error();
        outgoing.forEach(requireSafe);
        return new MediaStream(outgoing);
      } catch (error) {
        for (const t of [...stream.getTracks(),...outgoing]) t.stop();
        fail();
        throw error;
      }
    }
    install(media,'getUserMedia',guarded);
    install(devices,'getUserMedia',guarded);
    for (const name of ['getUserMedia','webkitGetUserMedia']) {
      if (navigator[name]) install(navigator,name,(options,ok,bad)=>guarded(options).then(ok,bad));
    }
    // A second guard also covers renegotiation and replacement paths.
    const peer = RTCPeerConnection.prototype;
    wrap(peer,'addTrack',requireSafe);
    wrap(peer,'addTransceiver',requireSafe);
    if (peer.addStream) wrap(peer,'addStream',stream=>stream.getTracks().forEach(requireSafe));
    wrap(RTCRtpSender.prototype,'replaceTrack',requireSafe);
    window.addEventListener('pagehide',close,{once:true});
    host.postMessage('conference-effects-ready');
  } catch {
    window.stop();
    fail();
  }
};
