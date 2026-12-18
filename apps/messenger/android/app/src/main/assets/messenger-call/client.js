'use strict';
(() => {
  const remote = document.getElementById('remote');
  const local = document.getElementById('local');
  const bridge = window.MessengerCall;
  let pc, stream, ready = false, closed = false, video = false, caller = false, useStun = false, stage = 'new';
  let watchdog, deadline, videoSender, mediaRelay;
  let cameraChange = 0, cameraWanted = true, rear = false, relayOnly = false;
  const videoConstraints = {facingMode:'user',width:{ideal:640,max:960},height:{ideal:480,max:720},frameRate:{ideal:15,max:24}};
  let chain = Promise.resolve();

  function stop() {
    if (closed) return;
    closed = true;
    cameraWanted = false;
    cameraChange++;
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
  function foregroundCamera() {
    if (closed || !video || document.hidden || document.visibilityState === 'hidden') return false;
    try { return !bridge.canCaptureCamera || bridge.canCaptureCamera() === true; }
    catch { return false; }
  }
  function releaseVideo(source) {
    for (const track of source.getVideoTracks()) {
      track.onended = null;
      track.enabled = false;
      track.stop();
      source.removeTrack(track);
    }
    local.hidden = true;
  }
  function pauseVideo() {
    const notify = cameraWanted && video && !closed;
    window.callCamera(false);
    if (notify) bridge.cameraUnavailable?.();
  }
  async function makePeer() {
    if (pc || closed) throw Error();
    if (relayOnly && !mediaRelay) return fail('route');
    if (!navigator.mediaDevices || !window.RTCPeerConnection) throw Error();
    // A screen-off transition can precede callStart, acceptance, the native
    // permission callback or resolution of the capture promise.
    if (cameraWanted && !foregroundCamera()) pauseVideo();
    const generation = cameraChange;
    const withCamera = video && cameraWanted;
    const capture = enabled => navigator.mediaDevices.getUserMedia({
      audio: {echoCancellation:true, noiseSuppression:true}, video: enabled ? videoConstraints : false
    });
    let acquired;
    try { acquired = await capture(withCamera); }
    catch (error) {
      // A revoked camera can cause WebView to deny the combined request.
      // Retry only the already-consented microphone, and only on a privacy transition.
      if (closed || !withCamera || (cameraWanted && generation === cameraChange && foregroundCamera())) throw error;
      pauseVideo();
      acquired = await capture(false);
    }
    if (closed) { acquired.getTracks().forEach(track => track.stop()); throw Error(); }
    stream = acquired;
    if (!withCamera || !cameraWanted || generation !== cameraChange || !foregroundCamera()) {
      releaseVideo(stream);
      if (cameraWanted) pauseVideo();
    }
    local.srcObject = acquired;
    const iceServers = useStun && !relayOnly ? [{urls:'stun:stun.cloudflare.com:3478'}] : [];
    if ((useStun || relayOnly) && mediaRelay) iceServers.push(mediaRelay);
    pc = new RTCPeerConnection({iceServers, iceTransportPolicy:relayOnly?'relay':'all', iceCandidatePoolSize:0, bundlePolicy:'max-bundle'});
    if (relayOnly && pc.getConfiguration?.().iceTransportPolicy !== 'relay') return fail('route');
    window.VellivexCallControls?.attach(pc,caller,0,(seat,token)=>bridge.callActivity(seat,token));
    pc.ontrack = event => {
      if (closed || (event.track.kind === 'video' && !video)) return;
      // A camera negotiated without a live track may arrive without a stream
      // association. Never replace the microphone's player when video resumes.
      if (!remote.srcObject) {
        remote.srcObject = new MediaStream([event.track]);
        remote.play().catch(() => fail('media'));
      } else remote.srcObject.addTrack(event.track);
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
    if (video && caller && !videoSender) {
      // Reserve a send slot without opening the camera. A subsequent explicit
      // Camera on can then replace the null track without a second offer.
      videoSender = pc.addTransceiver('video', {direction:'sendrecv', streams:[stream]}).sender;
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
  window.callStart = (outgoing, withVideo, allowStun, relay, requireRelay = false, enableCamera = true) => {
    if (closed || ready) return;
    ready = true; caller = outgoing; video = withVideo; useStun = allowStun === true;
    relayOnly = requireRelay === true;
    mediaRelay = useStun || relayOnly ? relay : undefined;
    if (relayOnly && !mediaRelay) return fail('route');
    cameraWanted = cameraWanted && video && enableCamera === true;
    local.hidden = !cameraWanted;
    remote.hidden = !video;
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
    if (closed) return;
    if (offer && video && !videoSender) {
      // Use the caller's video section, not a second unmatched transceiver.
      const slot = pc.getTransceivers().find(t => t.receiver.track.kind === 'video' && t.mid !== null);
      if (!slot) throw Error();
      slot.direction = 'sendrecv';
      videoSender = slot.sender;
      videoSender.setStreams?.(stream);
    }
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
    if (closed) return;
    if (!value) {
      cameraWanted = false;
      cameraChange++;
      if (stream) releaseVideo(stream);
      if (videoSender) videoSender.replaceTrack(null).catch(() => {});
      return;
    }
    if (!video || !videoSender || !stream || cameraWanted) return;
    if (!foregroundCamera()) { bridge.cameraUnavailable?.(); return; }
    cameraWanted = true;
    const change = ++cameraChange;
    // Keep the negotiated video sender; replacing its track does not require a new offer.
    (async () => {
      let track;
      try {
        const constraints = rear ? {...videoConstraints, facingMode:{exact:'environment'}} : videoConstraints;
        const acquired = await navigator.mediaDevices.getUserMedia({audio:false, video:constraints});
        track = acquired.getVideoTracks()[0];
        if (closed || change !== cameraChange || !foregroundCamera()) {
          track.stop();
          if (!closed && change === cameraChange) pauseVideo();
          return;
        }
        // Attach before awaiting replaceTrack so an intervening lock releases this track immediately.
        stream.addTrack(track);
        await videoSender.replaceTrack(track);
        if (!closed && change === cameraChange) {
          if (!foregroundCamera()) { pauseVideo(); return; }
          local.hidden = false;
          if (local.style) local.style.transform = rear ? 'none' : 'scaleX(-1)';
          watchCamera(track);
        }
      } catch (_) {
        if (track) { track.stop(); stream.removeTrack(track); }
        if (!closed && change === cameraChange) { rear = false; pauseVideo(); }
      }
    })();
  };
  window.callStop = stop;
  document.addEventListener?.('visibilitychange', () => {
    if (document.hidden && ready && video) pauseVideo();
  });
  window.addEventListener('pagehide', stop);
  bridge.ready();
})();
