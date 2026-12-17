'use strict';
// This channel shares the verified media transport. No call activity is added to the chat,
// signaling service or disk. The native UI maps seats to its already-verified roster.
(() => {
  const label = 'vellivex-call-events-v1';
  const allowed = new Set(['up', 'down', 'wave', 'heart', 'clap', 'laugh', 'yes', 'no']);
  const channels = new Map();
  function attach(pc, offerer, seat, notify) {
    function bind(channel) {
      if (channel.label !== label || channels.has(seat)) { channel.close(); return; }
      const entry = {channel,ready:false};
      channels.set(seat,entry);
      let last = -Infinity;
      function send(value) {
        if (channel.readyState !== 'open' || channel.bufferedAmount > 512) return;
        try { channel.send(value); } catch { /* Closing an optional channel must not end the call. */ }
      }
      entry.send = send;
      channel.onopen = () => send('hello');
      channel.onclose = () => {
        if (channels.get(seat) === entry) {
          channels.delete(seat);
          if (entry.ready) notify(seat,'left');
        }
      };
      channel.onmessage = event => {
        if (channels.get(seat) !== entry || typeof event.data !== 'string' || event.data.length > 6) return;
        const value = event.data;
        if (value === 'hello' && !entry.ready) {
          entry.ready = true;
          notify(seat,'ready');
          return;
        }
        if (!entry.ready || !allowed.has(value)) return;
        const now = performance.now();
        if (now - last < 125) return;
        last = now;
        notify(seat,value);
      };
    }
    if (offerer) {
      if (typeof pc.createDataChannel === 'function') {
        try { bind(pc.createDataChannel(label)); } catch { /* optional on older WebViews */ }
      }
    } else pc.ondatachannel = event => bind(event.channel);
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
