'use strict';
(() => {
  // The same pinned LiveKit E2EE worker used by the embedded conference client
  // performs all key derivation, framing, encryption and authentication.
  const source = window.VellivexFrameSource;
  delete window.VellivexFrameSource;
  const blocked = () => { throw Error('Protected media unavailable'); };

  async function keyMaterial(value) {
    if (typeof value !== 'string' || !/^[A-Za-z0-9_-]{43}$/.test(value)) blocked();
    const base64 = value.replace(/-/g, '+').replace(/_/g, '/') + '=';
    const raw = atob(base64);
    if (raw.length !== 32 || btoa(raw) !== base64) blocked();
    const bytes = Uint8Array.from(raw, c => c.charCodeAt(0));
    try {
      return await crypto.subtle.importKey('raw', bytes, 'HKDF', false, ['deriveBits', 'deriveKey']);
    } finally { bytes.fill(0); }
  }

  window.VellivexMedia = async (keys, context, failed) => {
    // Require the fail-closed Chromium configuration. Unattached streams must
    // not emit untransformed frames, even while a new transceiver is arriving.
    if (!source || !window.isSecureContext || typeof RTCRtpSender.prototype.createEncodedStreams !== 'function' ||
        typeof RTCRtpReceiver.prototype.createEncodedStreams !== 'function' ||
        !Array.isArray(keys) || keys.length !== 2 || keys[0] === keys[1] ||
        typeof context !== 'string' || !context) blocked();
    const materials = await Promise.all(keys.map(keyMaterial));
    keys = undefined;
    const url = URL.createObjectURL(new Blob([source], {type:'text/javascript;charset=utf-8'}));
    let worker, timer, closed = false;
    const endpoints = new WeakSet();
    const identities = ['send', 'receive'];
    let next = 0;
    function close() {
      if (closed) return;
      closed = true;
      clearTimeout(timer);
      worker?.terminate();
      URL.revokeObjectURL(url);
    }
    function fatal() {
      if (closed) return;
      close();
      failed();
    }
    try {
      worker = new Worker(url, {type:'module', name:'call-media'});
      // The SDK processes messages serially. Wait for the acknowledgement
      // after each setKey before attaching even the first microphone track.
      await new Promise((resolve, reject) => {
        const pending = new Set(identities);
        let ready = false;
        function fault() {
          if (ready) fatal();
          else reject(Error('Media key setup failed'));
        }
        timer = setTimeout(fault, 6000);
        worker.onerror = worker.onmessageerror = fault;
        worker.onmessage = ({data: message}) => {
          if (closed) return;
          if (message.kind === 'error') return fault();
          if (message.kind === 'initAck') {
            if (ready || !materials.length) return fault();
            identities.forEach((participantIdentity, i) => {
              worker.postMessage({kind:'setKey', data:{participantIdentity, key:materials[i],
                isPublisher:i===0, keyIndex:0, updateCurrentKeyIndex:true}});
              worker.postMessage({kind:'enable', data:{participantIdentity, enabled:true}});
            });
            materials.length = 0;
          } else if (message.kind === 'enable') {
            if (message.data.enabled !== true || !pending.delete(message.data.participantIdentity)) return fault();
            if (!pending.size) {
              ready = true;
              clearTimeout(timer);
              resolve();
            }
          }
        };
        worker.postMessage({kind:'init', data:{loglevel:5, keyProviderOptions:{
          sharedKey:false, ratchetSalt:context, keySize:256, keyringSize:1,
          ratchetWindowSize:0, failureTolerance:0,
        }}});
      });
    } catch (error) {
      close();
      throw error;
    }

    function endpoint(rtp, kind, video) {
      if (endpoints.has(rtp)) return;
      const {readable, writable} = rtp.createEncodedStreams();
      const data = {
        participantIdentity:kind==='encode' ? 'send' : 'receive', trackId:String(++next),
        codec:video ? 'vp8' : undefined, hasPacketTrailer:false,
        readableStream:readable, writableStream:writable,
      };
      worker.postMessage({kind, data}, [readable, writable]);
      endpoints.add(rtp);
    }
    function attach(pc) {
      try {
        if (closed || pc.getConfiguration().encodedInsertableStreams !== true) blocked();
        const slots = pc.getTransceivers();
        if (!slots.length) blocked();
        for (const slot of slots) {
          const kind = slot.receiver.track.kind;
          if (kind !== 'audio' && kind !== 'video') blocked();
          if (!endpoints.has(slot.sender)) {
            // Explicit codecs keep the encoded payload format stable.
            const mime = kind === 'video' ? 'video/vp8' : 'audio/opus';
            const codecs = RTCRtpSender.getCapabilities(kind).codecs.filter(c => c.mimeType.toLowerCase() === mime);
            if (!codecs.length) blocked();
            slot.setCodecPreferences(codecs);
          }
          endpoint(slot.sender, 'encode', kind === 'video');
          endpoint(slot.receiver, 'decode', kind === 'video');
        }
        if (pc.getSenders().some(x=>!endpoints.has(x)) || pc.getReceivers().some(x=>!endpoints.has(x))) blocked();
      } catch (error) {
        fatal();
        throw error;
      }
    }
    return {attach, close};
  };
})();
