// Single-use check. Both endpoints live here, with no signalling service, remote
// playback or user media. Only the authenticated relay can see test packets.
(() => {
  'use strict';
  let phase = 'ready', done = false, alarm, tick;
  const peers = [], sources = [], contexts = [], tracks = [];
  function stop(value) {
    if (done) return;
    done = true;
    phase = value;
    clearTimeout(alarm);
    clearTimeout(tick);
    for (const pc of peers) { pc.onicecandidate = null; pc.close(); }
    for (const t of tracks) t.stop();
    for (const source of sources) { source.stop(); source.disconnect(); }
    for (const ctx of contexts) ctx.close().catch(() => {});
    peers.length = sources.length = contexts.length = tracks.length = 0;
  }
  function expired() {
    stop(phase === 'allocating' ? 'no-relay' : phase === 'connecting' ? 'no-route'
      : phase === 'receiving' ? 'no-audio' : 'unavailable');
  }
  function live() { if (done) throw new Error('Stopped'); }
  function candidate(pc) {
    return new Promise(resolve => {
      pc.onicecandidate = event => {
        const row = event.candidate;
        if (!row) return resolve(null);
        if (row.type === 'relay' && / typ relay(?: |$)/.test(row.candidate)) {
          pc.onicecandidate = null;
          resolve(row);
        }
      };
    });
  }
  async function heard(pc) {
    const rows = await pc.getStats();
    live();
    let selectedRelay = false, audio = false;
    rows.forEach(row => {
      if (row.type === 'candidate-pair' && row.state === 'succeeded' && row.nominated &&
          rows.get(row.localCandidateId)?.candidateType === 'relay') selectedRelay = true;
      if (row.type === 'inbound-rtp' && (row.kind || row.mediaType) === 'audio' &&
          row.packetsReceived >= 5 && row.bytesReceived > 0) audio = true;
    });
    return {selectedRelay, audio};
  }
  async function poll() {
    try {
      live();
      const report = await Promise.all(peers.map(heard));
      live();
      if (report.length === 2 && report.every(x => x.selectedRelay)) {
        phase = 'receiving';
        if (report.every(x => x.audio)) { stop('passed'); return; }
      }
      tick = setTimeout(poll, 200);
    } catch { stop('unavailable'); }
  }
  async function start(relay) {
    if (phase !== 'ready' || done) return;
    phase = 'starting';
    alarm = setTimeout(expired, 13500);
    try {
      if (!relay || !Array.isArray(relay.urls) || !relay.urls.length ||
          !relay.urls.every(u => /^turns?:/.test(u)) || !relay.username || !relay.credential) {
        stop('no-relay'); return;
      }
      const ctx = new AudioContext();
      contexts.push(ctx);
      await ctx.resume();
      live();
      for (const frequency of [420, 660]) {
        const pc = new RTCPeerConnection({iceServers:[relay], iceTransportPolicy:'relay', bundlePolicy:'max-bundle'});
        peers.push(pc);
        if (pc.getConfiguration().iceTransportPolicy !== 'relay') { stop('unavailable'); return; }
        const source = ctx.createOscillator();
        const sink = ctx.createMediaStreamDestination();
        const track = sink.stream.getAudioTracks()[0];
        tracks.push(track);
        source.frequency.value = frequency;
        source.connect(sink);
        source.start();
        sources.push(source);
        pc.addTrack(track, sink.stream);
      }
      phase = 'allocating';
      const [a,b] = peers, fromA = candidate(a), fromB = candidate(b);
      // Use pre-gather offers and answers. Only explicitly validated relay
      // candidates are then exchanged between these local peer connections.
      const offer = await a.createOffer();
      live(); await a.setLocalDescription(offer);
      live(); await b.setRemoteDescription(offer);
      live(); const answer = await b.createAnswer();
      live(); await b.setLocalDescription(answer);
      live(); await a.setRemoteDescription(answer);
      const [first, second] = await Promise.all([fromA, fromB]);
      live();
      if (!first || !second) { stop('no-relay'); return; }
      phase = 'connecting';
      await Promise.all([a.addIceCandidate(second), b.addIceCandidate(first)]);
      await poll();
    } catch { stop('unavailable'); }
  }
  Object.defineProperty(window,'relayProbe',{value:Object.freeze({
    start: relay => { void start(relay); },
    status: () => phase,
    stop: () => stop('cancelled')
  })});
  window.addEventListener('pagehide', () => stop('cancelled'), {once:true});
})();
