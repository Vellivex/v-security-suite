'use strict';
// This channel shares the verified media transport. No call activity is added to the chat,
// signaling service or disk. The native UI maps seats to its already-verified roster.
(() => {
  const label = 'vellivex-call-events-v1';
  const allowed = new Set(['up', 'down', 'wave', 'heart', 'clap', 'laugh', 'yes', 'no']);
  const channels = new Map();
  const helloDelays = [150, 400, 900, 1800];
  function attach(pc, offerer, seat, notify, recovery) {
    // The direct call alone opts in. These three fixed messages never reach
    // native gestures, group calls, SDP or a signalling server.
    if (recovery && seat === 0) {
      // A direct peer may have been replaced before first audio. Its old
      // channel can outlive the peer and must never occupy the new seat.
      const previous = channels.get(seat);
      if (previous) {
        channels.delete(seat);
        try { previous.channel.close(); } catch { /* Already gone. */ }
        if (previous.ready) notify(seat,'left');
      }
    }
    let direct, requested = false;
    function bind(channel) {
      if (channel.label !== label || channels.has(seat)) { channel.close(); return; }
      const entry = {channel,ready:false};
      channels.set(seat,entry);
      if (recovery && seat === 0) direct = entry;
      let last = -Infinity;
      let started = false, heard = false, sent = false, sending = false;
      let timer = null, retry = 0;
      const live = () => channels.get(seat) === entry && channel.readyState === 'open';
      function send(value) {
        if (!live() || channel.bufferedAmount > 512) return false;
        try { channel.send(value); return true; }
        catch { return false; } // The optional channel must never end the call.
      }
      entry.send = send;
      function ready() {
        if (!entry.ready && heard && sent && live()) {
          entry.ready = true;
          notify(seat,'ready');
        }
      }
      function greet() {
        timer = null;
        if (!live()) return;
        // A peer can send its hello before it has received ours. Keep one reply
        // scheduled after hearing it, then stop. A silent peer gets at most five probes.
        const answering = heard;
        sending = true;
        const delivered = send('hello');
        sending = false;
        if (delivered) sent = true;
        ready();
        if (live() && !(answering && delivered) && retry < helloDelays.length) {
          timer = setTimeout(greet, helloDelays[retry++]);
        }
      }
      function open() {
        if (started || !live()) return;
        started = true;
        greet();
      }
      channel.onopen = open;
      channel.onclose = () => {
        if (timer !== null) clearTimeout(timer);
        timer = null;
        if (channels.get(seat) === entry) {
          channels.delete(seat);
          if (entry.ready) notify(seat,'left');
        }
      };
      channel.onmessage = event => {
        if (channels.get(seat) !== entry || typeof event.data !== 'string' || event.data.length > 6) return;
        const value = event.data;
        if (value === 'hello') {
          if (heard) return;
          heard = true;
          if (!started) open();
          // An older v1 peer can first appear after the bounded retry window.
          // Only its first greeting can earn this final reply.
          else if (!sending && timer === null) greet();
          ready();
          return;
        }
        if (!entry.ready || !live()) return;
        if (entry === direct) {
          // A delayed report alone cannot consume the single restart. Ask for
          // a fresh check on this exact channel and accept one timely reply.
          if (offerer && value === 'stall' && !requested && recovery.canRetry()) {
            requested = true;
            entry.until = performance.now() + 3000;
            if (!send('check')) entry.until = 0;
          } else if (offerer && value === 'still' && performance.now() < entry.until) {
            entry.until = 0;
            if (recovery.canRetry()) recovery.retry();
          } else if (!offerer && value === 'check' && entry.confirm && performance.now() < entry.until) {
            const confirm = entry.confirm;
            entry.confirm = null;
            confirm().then(valid => {
              if (valid && performance.now() < entry.until) send('still');
            }).catch(() => {}); // No stats or closed transport: keep the original deadline.
          }
        }
        if (!allowed.has(value)) return;
        const now = performance.now();
        if (now - last < 125) return;
        last = now;
        notify(seat,value);
      };
      // Incoming RTCDataChannels may already be open at the datachannel event.
      // Install the listener first and tolerate a later duplicate open event.
      open();
    }
    if (offerer) {
      if (typeof pc.createDataChannel === 'function') {
        try { bind(pc.createDataChannel(label)); } catch { /* optional on older WebViews */ }
      }
    } else pc.ondatachannel = event => bind(event.channel);
    if (!offerer && recovery && seat === 0) return confirm => {
      if (requested || !direct?.ready) return;
      requested = true;
      direct.until = performance.now() + 3000;
      direct.confirm = confirm;
      if (!direct.send('stall')) direct.confirm = null;
    };
  }
  function share(value) {
    if (!allowed.has(value)) return;
    for (const entry of channels.values()) if (entry.ready) entry.send(value);
  }

  // Never let a renderer or relay failure silently change a private call to a direct call.
  function relayDescription(sdp) {
    const lines = sdp.split(/\r?\n/);
    const candidates = lines.filter(line => line.startsWith('a=candidate:'));
    if (!candidates.length || candidates.some(line =>
        !/ typ relay( |$)/.test(line) || / raddr (?!0\.0\.0\.0(?: |$)|::(?: |$))/.test(line))) return false;
    const addresses = new Set(['0.0.0.0','::','127.0.0.1','::1',...candidates.map(line => line.split(' ')[4])]);
    return lines.every(line => !/^(c=|o=|a=rtcp:\d+ )/.test(line) ||
        !line.includes(' IN IP') && !line.startsWith('c=IN IP') || addresses.has(line.split(' ').pop()));
  }
  window.VellivexCallControls = Object.freeze({attach,share,relayDescription});
})();
