'use strict';

// Best effort, separate from admission quotas. Never change a call's audio or ICE policy.
// Wait for negotiation so the sender has its final encoding list. Reapply on ICE restart.
window.VellivexReduceVideo = (peer, bits) => {
  const apply = async () => {
    if (peer.connectionState !== 'connected' || peer.signalingState !== 'stable') return;
    for (const sender of peer.getSenders()) {
      if (sender.track?.kind !== 'video' || sender.track.readyState !== 'live') continue;
      try {
        const params = sender.getParameters();
        if (params.encodings?.length !== 1) continue;
        const layer = params.encodings[0];
        layer.maxBitrate = Math.min(layer.maxBitrate ?? bits, bits);
        layer.maxFramerate = Math.min(layer.maxFramerate ?? 10, 10);
        await sender.setParameters(params);
      } catch { /* Some WebViews support only the lower camera constraints. */ }
    }
  };
  peer.addEventListener('connectionstatechange', apply);
  peer.addEventListener('signalingstatechange', apply);
  return apply;
};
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

// Local presentation only, shared by the one-to-one and three-way pages.
// Moving or minimising a preview must never manipulate capture, its MediaStream,
// or a sender. Only the camera controls may change whether video is shared.
window.VellivexSelfView = (local, stage, toggleControls) => {
  if (!local?.parentElement) return;
  const style = document.createElement('style');
  style.textContent = `
    #self-view {
      position: fixed; z-index: 1; top: 0; left: 0; overflow: hidden;
      border-radius: 18px; background: #111d2c;
      box-shadow: 0 3px 18px #0007, 0 0 0 1px #ffffff70;
      touch-action: none; user-select: none; -webkit-user-select: none;
      -webkit-tap-highlight-color: transparent;
    }
    #self-view video { width: 100%; height: 100%; object-fit: cover; transform: scaleX(-1) }
    #self-view button {
      position: absolute; padding: 0; border: none; margin: 0;
      touch-action: none; color: white; background: transparent;
    }
    #self-view button:focus-visible { outline: 3px solid #84e1ff; outline-offset: -4px }
    #move-self-view { inset: 0; width: 100%; height: 100%; cursor: grab; border-radius: inherit }
    #move-self-view:active { cursor: grabbing }
    #move-self-view::after {
      content: ""; position: absolute; inset: auto 35% 8px; height: 4px;
      border-radius: 2px; background: #fffe; box-shadow: 0 1px 4px #000c;
    }
    #toggle-self-view { top: 0; right: 0; width: 48px; height: 48px; cursor: pointer; border-radius: 50% }
    #toggle-self-view::before, #toggle-self-view::after {
      position: absolute; content: ""; background: white; border-radius: 3px;
    }
    #toggle-self-view::before { inset: 8px; border-radius: 50%; background: #0b131edb }
    #toggle-self-view::after { inset: 22.5px 16px }
    #self-view.minimised { border-radius: 50%; background: #12283b }
    #self-view.minimised video, #self-view.minimised #move-self-view { visibility: hidden }
    #self-view.minimised #toggle-self-view::before {
      inset: 15px 19px 15px 10px; border: 2px solid white; border-radius: 5px;
      background: linear-gradient(white, white) center / 9px 2px no-repeat,
                  linear-gradient(white, white) center / 2px 9px no-repeat;
    }
    #self-view.minimised #toggle-self-view::after {
      inset: 16px 10px 16px 30px; background: #80efd3; clip-path: polygon(0 33%,100% 0,100% 100%,0 67%);
    }
  `;
  document.head.append(style);
  const tile = document.createElement('div');
  tile.id = 'self-view';
  tile.hidden = true;
  local.before(tile);
  tile.append(local);
  function button(id, label) {
    const element = document.createElement('button');
    element.type = 'button';
    element.id = id;
    element.setAttribute('aria-label', label);
    tile.append(element);
    return element;
  }
  const move = button('move-self-view', 'Move self view to next corner');
  const toggle = button('toggle-self-view', 'Minimise self view. Camera stays on');
  let top = 64, bottom = 96, left = 0, right = 0;
  let x = 1, y = 0, minimised = false;
  let startX, startY, rangeX, rangeY, drag, moved;
  const clamp = value => Math.max(0, Math.min(1, value));
  function position() {
    const px = Math.round(startX + rangeX * x), py = Math.round(startY + rangeY * y);
    tile.style.transform = 'translate(' + px + 'px,' + py + 'px)';
  }
  function layout() {
    const availableW = window.innerWidth - left - right;
    const availableH = window.innerHeight - top - bottom;
    const short = Math.min(availableW, availableH);
    // A transient banner, split screen or rotation can leave no safe tap target.
    tile.hidden = local.hidden || short < 48;
    if (tile.hidden) { drag = undefined; return; }
    const margin = Math.min(12, Math.floor((short - 48) / 2));
    startX = left + margin;
    startY = top + margin;
    const w = availableW - margin * 2, h = availableH - margin * 2;
    const wide = local.videoWidth > local.videoHeight;
    const side = Math.round(Math.max(90, Math.min(144, Math.min(innerWidth, innerHeight) * .30)));
    const width = minimised ? 48 : Math.min(w, wide ? Math.round(side * 4/3) : side);
    const height = minimised ? 48 : Math.min(h, wide ? side : Math.round(side * 4/3));
    tile.style.width = width + 'px';
    tile.style.height = height + 'px';
    rangeX = w - width;
    rangeY = h - height;
    position();
  }
  // The native overlays are measured in dp. Keep the user's position relative to
  // the free space as bars open or close, the lens changes, or the phone rotates.
  window.callPreviewInsets = (t, b, l = 0, r = 0) => {
    if (![t,b,l,r].every(n => Number.isFinite(n) && n >= 0)) return;
    [top, bottom, left, right] = [t,b,l,r].map(Math.ceil);
    // Group captions share the same safe edges as the camera preview.
    stage.style.setProperty('--call-left', left + 'px');
    stage.style.setProperty('--call-right', right + 'px');
    stage.style.setProperty('--call-bottom', bottom + 'px');
    layout();
  };
  window.addEventListener('resize', layout);
  local.addEventListener('resize', layout);
  new MutationObserver(layout).observe(local, {attributes:true, attributeFilter:['hidden']});
  layout();

  tile.addEventListener('pointerdown', event => {
    if (!event.isPrimary || event.button !== 0) return;
    moved = false;
    drag = {id:event.pointerId, px:event.clientX, py:event.clientY, x, y};
    event.target.setPointerCapture(event.pointerId);
  });
  tile.addEventListener('pointermove', event => {
    if (event.pointerId !== drag?.id) return;
    const dx = event.clientX - drag.px, dy = event.clientY - drag.py;
    if (!moved && dx*dx + dy*dy < 36) return;
    moved = true;
    if (rangeX) x = clamp(drag.x + dx / rangeX);
    if (rangeY) y = clamp(drag.y + dy / rangeY);
    position();
  });
  for (const name of ['pointerup','pointercancel','lostpointercapture']) {
    tile.addEventListener(name, event => {
      if (event.pointerId !== drag?.id) return;
      if (name === 'pointercancel') moved = true;
      drag = undefined;
    });
  }
  // After a fast drag, a WebView can swallow the next synthetic mouse click.
  // Finish a single-finger tap once on lift. Cancel its extra mouse events, so
  // the tap cannot also hit the remote video exposed by a shrinking preview.
  tile.addEventListener('touchstart', event => {
    if (event.touches.length > 1) moved = true;
  }, {passive:true});
  tile.addEventListener('touchend', event => {
    if (!event.cancelable) return;
    event.preventDefault();
    if (!moved && !event.touches.length && (event.target === toggle || event.target === move)) {
      event.target.click();
    }
  }, {passive:false});
  tile.addEventListener('contextmenu', event => event.preventDefault());
  // A drag can still dispatch a click. Leave keyboard and screen-reader clicks intact.
  move.addEventListener('click', event => {
    if (moved && event.detail) return;
    [x,y] = [y < .5 ? 1 : 0, x < .5 ? 0 : 1];
    position();
  });
  toggle.addEventListener('click', event => {
    if (moved && event.detail) return;
    minimised = !minimised;
    tile.classList.toggle('minimised', minimised);
    toggle.setAttribute('aria-label', minimised ? 'Restore self view. Camera is on' :
      'Minimise self view. Camera stays on');
    layout();
  });
  stage.addEventListener('click', toggleControls);
  stage.addEventListener('keydown', event => {
    if (!event.repeat && (event.key === 'Enter' || event.key === ' ')) {
      event.preventDefault();
      toggleControls();
    }
  });
};
