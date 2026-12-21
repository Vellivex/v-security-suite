'use strict';
(() => {
  const remote = document.getElementById('remote');
  const local = document.getElementById('local');
  const bridge = window.MessengerCall;
  let pc, stream, ready = false, closed = false, video = false, caller = false, useStun = false, stage = 'new';
  let watchdog, deadline, videoSender, mediaRelay, retryTimer, stopGathering;
  let restartAllowed = false, restarted = false, connected = false, localNamesOnly = false;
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
    clearTimeout(retryTimer);
    stopGathering?.();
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
    chain = chain.then(async () => { if (!closed) await fn(); }).catch(() => fail(pc ? 'negotiation' : 'media'));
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
    deadline = setTimeout(() => fail(stage !== 'negotiated' ? 'negotiation' : routeFailure()), 35000);
    buildTransport();
  }
  function buildTransport() {
    const iceServers = useStun && !relayOnly ? [{urls:'stun:stun.cloudflare.com:3478'}] : [];
    if ((useStun || relayOnly) && mediaRelay) iceServers.push(mediaRelay);
    pc = new RTCPeerConnection({iceServers, iceTransportPolicy:relayOnly?'relay':'all', iceCandidatePoolSize:0, bundlePolicy:'max-bundle'});
    if (relayOnly && pc.getConfiguration?.().iceTransportPolicy !== 'relay') return fail('route');
    window.VellivexCallControls?.attach(pc,caller,0,(seat,token)=>bridge.callActivity(seat,token));
    const transport = pc;
    pc.ontrack = event => {
      if (closed || transport !== pc || (event.track.kind === 'video' && !video)) return;
      // A camera negotiated without a live track may arrive without a stream
      // association. Never replace the microphone's player when video resumes.
      if (!remote.srcObject) {
        remote.srcObject = new MediaStream([event.track]);
        remote.play().catch(() => { if (transport === pc) fail('media'); });
      } else remote.srcObject.addTrack(event.track);
      if (event.track.kind === 'audio') {
        event.track.onunmute = checkConnection;
        checkConnection();
      }
    };
    function checkConnection() {
      if (closed || transport !== pc) return;
      const state = pc.iceConnectionState;
      if (state === 'connected' || state === 'completed') {
        // A working ICE pair alone is insufficient. Wait for the secure
        // transport and an incoming microphone track before showing Connected.
        if ((pc.connectionState && pc.connectionState !== 'connected') ||
            !remote.srcObject?.getAudioTracks().some(t => !t.muted && t.readyState === 'live')) return;
        connected = true;
        clearTimeout(watchdog);
        clearTimeout(deadline);
        clearTimeout(retryTimer);
        bridge.status('connected');
      } else if (state === 'failed') {
        if (connected || (restarted && stage === 'negotiated')) return fail(routeFailure());
        if (caller && stage === 'negotiated') {
          if (!restartAllowed) return fail(routeFailure());
          restart();
        } else bridge.status('reconnecting');
      } else if (connected && state === 'disconnected') {
        clearTimeout(watchdog);
        watchdog = setTimeout(() => fail('route'), 10000);
        bridge.status('reconnecting');
      }
    }
    pc.oniceconnectionstatechange = checkConnection;
    pc.onconnectionstatechange = checkConnection;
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
  }
  function onlyLocalNames(sdp) {
    const candidates = sdp.split(/\r?\n/).filter(line => line.startsWith('a=candidate:'));
    return candidates.length > 0 && candidates.every(line => /\.local\.?\s/i.test(line));
  }
  function routeFailure() {
    return !relayOnly && localNamesOnly ? 'network' : 'route';
  }
  function restart() {
    queue(async () => {
      // Only the caller can restart. One attempt fits the encrypted service's
      // two offers and three replies (including accept). Older peers never opt in.
      if (connected || restarted || !caller || !restartAllowed || stage !== 'negotiated') return;
      restarted = true;
      stage = 'awaitAnswer';
      bridge.status('reconnecting');
      await sendDescription(await pc.createOffer({iceRestart:true}));
    });
  }
  async function gather(description) {
    await pc.setLocalDescription(description);
    if (closed) return;
    // Some WebViews publish "complete" before localDescription contains
    // candidates, particularly during an ICE restart. Watch both events and
    // read back the browser's SDP, never manufacture or de-obfuscate routes.
    if (pc.iceGatheringState !== 'complete' || !pc.localDescription?.sdp.includes('a=candidate:')) {
      await new Promise(resolve => {
        const timer = setTimeout(done, 5000);
        function done() {
          clearTimeout(timer);
          pc.removeEventListener?.('icegatheringstatechange', changed);
          pc.removeEventListener?.('icecandidate', changed);
          stopGathering = undefined;
          resolve();
        }
        function changed() {
          if (pc.iceGatheringState === 'complete' && pc.localDescription?.sdp.includes('a=candidate:')) done();
        }
        stopGathering = done;
        pc.addEventListener?.('icegatheringstatechange', changed);
        pc.addEventListener?.('icecandidate', changed);
        changed();
      });
    }
  }
  async function sendDescription(description, remoteOffer) {
    await gather(description);
    if (closed) return;
    // A direct answerer can already have a peer-reflexive path before
    // WebView lists local candidates. Keep that proven ICE transport and its
    // certificate. A relay-only call always needs validated relay candidates.
    const pairedAnswer = !caller && !relayOnly &&
      (pc.iceConnectionState === 'connected' || pc.iceConnectionState === 'completed');
    if (!pairedAnswer && !restarted && !pc.localDescription?.sdp.includes('a=candidate:')) {
      // No address was published. Regather once on the same local capture,
      // preserving the user's original relay policy, mute and camera choices.
      bridge.status('reconnecting');
      if (caller) {
        await gather(await pc.createOffer({iceRestart:true}));
      } else {
        // An answerer cannot initiate an ICE restart. Replace only its
        // unannounced transport and apply the same authenticated offer.
        const previous = pc;
        pc = null;
        previous.close();
        remote.srcObject = null;
        videoSender = null;
        buildTransport();
        if (closed) return;
        await applyRemote(remoteOffer);
        if (closed) return;
        await gather(await pc.createAnswer());
      }
    }
    if (closed) return;
    const desc = pc.localDescription;
    if (!desc?.sdp || desc.sdp.length > 65000 || !desc.sdp.includes('a=fingerprint:sha-256 '))
      return fail('negotiation');
    if (!pairedAnswer && !desc.sdp.includes('a=candidate:')) return fail(relayOnly ? 'route' : 'network');
    if (relayOnly && (pc.getConfiguration?.().iceTransportPolicy !== 'relay' ||
        !window.VellivexCallControls?.relayDescription(desc.sdp))) return fail('route');
    localNamesOnly ||= onlyLocalNames(desc.sdp);
    const message = {type:desc.type,sdp:desc.sdp};
    if (restarted) message.restart = true;
    else if (!caller) message.allowRestart = true;
    bridge.send(JSON.stringify(message));
  }
  async function applyRemote(event) {
    await pc.setRemoteDescription({type:event.type,sdp:event.sdp});
    if (closed) return;
    localNamesOnly ||= onlyLocalNames(event.sdp);
    if (event.type === 'offer' && video && !videoSender) {
      // Use the caller's video section, not a second unmatched transceiver.
      const slot = pc.getTransceivers().find(t => t.receiver.track.kind === 'video' && t.mid !== null);
      if (!slot) throw Error();
      slot.direction = 'sendrecv';
      videoSender = slot.sender;
      videoSender.setStreams?.(stream);
    }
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
    const retry = event.restart === true;
    const offer = !caller && event.type === 'offer' &&
      ((!retry && stage === 'awaitOffer') || (retry && !restarted && stage === 'negotiated'));
    const answer = caller && stage === 'awaitAnswer' && event.type === 'answer' && retry === restarted;
    if ((!offer && !answer) || typeof event.sdp !== 'string' || event.sdp.length > 65000 ||
        !event.sdp.includes('a=fingerprint:sha-256 ')) return fail('negotiation');
    stage = 'negotiating';
    if (offer && !retry) await makePeer();
    if (closed) return;
    if (retry) restarted = true;
    await applyRemote(event);
    if (closed) return;
    if (offer) await sendDescription(await pc.createAnswer(), event);
    if (closed) return;
    stage = 'negotiated';
    if (answer && !retry && event.allowRestart === true && !connected) {
      restartAllowed = true;
      retryTimer = setTimeout(restart, 6500);
    }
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
