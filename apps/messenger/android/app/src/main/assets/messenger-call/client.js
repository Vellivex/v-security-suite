'use strict';
(() => {
  const remote = document.getElementById('remote');
  const local = document.getElementById('local');
  const bridge = window.MessengerCall;
  let pc, stream, ready = false, closed = false, video = false, caller = false, useStun = false, stage = 'new';
  let watchdog, deadline, videoSender, mediaRelay;
  let cameraChange = 0, rear = false, relayOnly = false;
  const videoConstraints = {facingMode:'user',width:{ideal:640,max:960},height:{ideal:480,max:720},frameRate:{ideal:15,max:24}};
  let chain = Promise.resolve();

  function stop() {
    if (closed) return;
    closed = true;
    clearTimeout(watchdog);
    clearTimeout(deadline);
    if (stream) stream.getTracks().forEach(track => track.stop());
    if (pc) pc.close();
    mediaRelay = undefined;
    local.srcObject = remote.srcObject = null;
  }
  function fail(reason) {
    if (closed) return;
    stop();
    bridge.failure(reason);
  }
  function queue(fn) {
    chain = chain.then(async () => { if (!closed) await fn(); }).catch(() => fail('media'));
  }
  function watchCamera(track) {
    track.onended = () => {
      window.callCamera(false);
      if (!closed) bridge.cameraUnavailable();
    };
  }
  async function makePeer() {
    if (pc || closed) throw Error();
    if (relayOnly && !mediaRelay) return fail('route');
    if (!navigator.mediaDevices || !window.RTCPeerConnection) throw Error();
    const acquired = await navigator.mediaDevices.getUserMedia({
      audio: {echoCancellation:true, noiseSuppression:true},
      video: video ? videoConstraints : false
    });
    if (closed) { acquired.getTracks().forEach(track => track.stop()); throw Error(); }
    stream = acquired;
    local.srcObject = acquired;
    const iceServers = useStun && !relayOnly ? [{urls:'stun:stun.cloudflare.com:3478'}] : [];
    if ((useStun || relayOnly) && mediaRelay) iceServers.push(mediaRelay);
    pc = new RTCPeerConnection({iceServers, iceTransportPolicy:relayOnly?'relay':'all', iceCandidatePoolSize:0, bundlePolicy:'max-bundle'});
    if (relayOnly && pc.getConfiguration?.().iceTransportPolicy !== 'relay') return fail('route');
    window.VellivexCallControls?.attach(pc,caller,0,(seat,token)=>bridge.callActivity(seat,token));
    pc.ontrack = event => {
      if (event.streams.length && remote.srcObject !== event.streams[0]) {
        remote.srcObject = event.streams[0];
        remote.play().catch(() => fail('media'));
      }
    };
    pc.oniceconnectionstatechange = () => {
      if (closed) return;
      const state = pc.iceConnectionState;
      if (state === 'connected' || state === 'completed') {
        clearTimeout(watchdog);
        clearTimeout(deadline);
        bridge.status('connected');
      } else if (state === 'failed') {
        fail('route');
      } else if (state === 'disconnected') {
        clearTimeout(watchdog);
        watchdog = setTimeout(() => fail('route'), 10000);
        bridge.status('reconnecting');
      }
    };
    for (const track of stream.getTracks()) {
      if (track.kind === 'video') watchCamera(track);
      else track.onended = () => fail('media');
      const sender = pc.addTrack(track, stream);
      if (track.kind === 'video') videoSender = sender;
    }
    bridge.status('connecting');
    deadline = setTimeout(() => fail('route'), 35000);
  }
  async function sendDescription(description) {
    await pc.setLocalDescription(description);
    if (closed) return;
    // Send one authenticated SDP with gathered candidates. The relay never sees candidate addresses.
    if (pc.iceGatheringState !== 'complete') {
      await new Promise(resolve => {
        const timer = setTimeout(done, 5000);
        function done() {
          clearTimeout(timer);
          pc.removeEventListener('icegatheringstatechange', changed);
          resolve();
        }
        function changed() { if (pc.iceGatheringState === 'complete') done(); }
        pc.addEventListener('icegatheringstatechange', changed);
        changed();
      });
    }
    if (closed) return;
    const desc = pc.localDescription;
    if (!desc.sdp || desc.sdp.length > 65000 || !desc.sdp.includes('a=fingerprint:sha-256 ') ||
        !desc.sdp.includes('a=candidate:')) return fail('route');
    if (relayOnly && !window.VellivexCallControls?.relayDescription(desc.sdp)) return fail('route');
    bridge.send(JSON.stringify({type:desc.type,sdp:desc.sdp}));
  }
  window.callStart = (outgoing, withVideo, allowStun, relay, requireRelay = false) => {
    if (closed || ready) return;
    ready = true; caller = outgoing; video = withVideo; useStun = allowStun === true;
    relayOnly = requireRelay === true;
    mediaRelay = useStun || relayOnly ? relay : undefined;
    if (relayOnly && !mediaRelay) return fail('route');
    local.hidden = remote.hidden = !video;
    if (!caller) {
      stage = 'awaitOffer';
      bridge.send(JSON.stringify({type:'accept'}));
    } else stage = 'awaitAccept';
  };
  window.callReceive = event => queue(async () => {
    if (stage === 'awaitAccept' && event.type === 'accept') {
      stage = 'awaitAnswer';
      await makePeer();
      await sendDescription(await pc.createOffer());
      return;
    }
    const offer = stage === 'awaitOffer' && event.type === 'offer';
    const answer = stage === 'awaitAnswer' && event.type === 'answer';
    if ((!offer && !answer) || typeof event.sdp !== 'string' || event.sdp.length > 65000 ||
        !event.sdp.includes('a=fingerprint:sha-256 ')) throw Error();
    stage = 'negotiated';
    if (offer) await makePeer();
    if (closed) return;
    await pc.setRemoteDescription({type:event.type,sdp:event.sdp});
    if (offer) await sendDescription(await pc.createAnswer());
  });
  window.callMute = value => {
    if (stream) stream.getAudioTracks().forEach(track => { track.enabled = !value; });
  };
  window.callSwitchCamera = () => {
    if (!videoSender || !stream || closed || !stream.getVideoTracks().length) return;
    window.callCamera(false);
    rear = !rear;
    window.callCamera(true);
  };
  window.callCamera = value => {
    if (!videoSender || !stream || closed) return;
    const change = ++cameraChange;
    if (!value) {
      // Stop capture at the device, including while the PIN or lock screen is shown.
      for (const track of stream.getVideoTracks()) {
        track.onended = null;
        track.enabled = false;
        track.stop();
        stream.removeTrack(track);
      }
      videoSender.replaceTrack(null).catch(() => {});
      return;
    }
    // Keep the negotiated video sender; replacing its track does not require a new offer.
    (async () => {
      let track;
      try {
        const constraints = rear ? {...videoConstraints, facingMode:{exact:'environment'}} : videoConstraints;
        const acquired = await navigator.mediaDevices.getUserMedia({audio:false, video:constraints});
        track = acquired.getVideoTracks()[0];
        if (closed || change !== cameraChange) { track.stop(); return; }
        // Attach before awaiting replaceTrack so an intervening lock releases this track immediately.
        stream.addTrack(track);
        await videoSender.replaceTrack(track);
        if (!closed && change === cameraChange) {
          if (local.style) local.style.transform = rear ? 'none' : 'scaleX(-1)';
          watchCamera(track);
        }
      } catch (_) {
        if (track) { track.stop(); stream.removeTrack(track); }
        if (!closed && change === cameraChange) { rear = false; bridge.cameraUnavailable(); }
      }
    })();
  };
  window.callStop = stop;
  window.addEventListener('pagehide', stop);
  bridge.ready();
})();
