'use strict';
(() => {
  const remote = document.getElementById('remote');
  const local = document.getElementById('local');
  const bridge = window.MessengerCall;
  let pc, stream, ready = false, closed = false, video = false, caller = false, useStun = false, stage = 'new';
  let watchdog, deadline, videoSender, mediaRelay, retryTimer, stopGathering;
  let restartAllowed = false, restarted = false, established = false, localNamesOnly = false, lastRoute;
  let interrupted = false, audioOnly = false, handoffTimer, probe;
  let requestRecovery, stall, controlReady = false, audioSample;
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
    cancelProbe();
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
    if (closed || !video || audioOnly || interrupted || document.hidden || document.visibilityState === 'hidden') return false;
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
    const transport = pc;
    controlReady = false;
    requestRecovery = window.VellivexCallControls?.attach(pc, caller, 0, (seat,token) => {
        if (closed || transport !== pc) return;
        bridge.callActivity(seat,token);
        // A slow signal delivery can put the greeting well after the answer.
        if (token === 'ready') {
          controlReady = true;
          if (!caller && !established) reportStall();
        } else if (token === 'left') controlReady = false;
      }, {
        canRetry: () => !closed && transport === pc && caller && established && !interrupted &&
          restartAllowed && !restarted && stage === 'negotiated' && navigator.onLine !== false && playable(),
        retry() {
          // A working return path can mask loss in the other direction.
          // Use the same recovery deadline, consent and sole caller-led restart.
          interrupt();
          restart();
        }
      });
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
        event.track.onmute = () => {
          if (transport === pc && established) networkChanged();
        };
        checkConnection();
      }
    };
    function checkConnection() {
      if (closed || transport !== pc) return;
      reportRoute();
      if (playable()) {
        if (!established || interrupted) verifyAudio();
        return;
      }
      const failed = pc.iceConnectionState === 'failed' || pc.connectionState === 'failed';
      const disconnected = pc.iceConnectionState === 'disconnected' || pc.connectionState === 'disconnected';
      if (established && (failed || disconnected)) return interrupt();
      if (!established && failed) {
        if (restarted && stage === 'negotiated') return fail(routeFailure());
        if (caller && stage === 'negotiated') {
          if (!restartAllowed) return fail(routeFailure());
          restart();
        } else bridge.status('reconnecting');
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
  function transportReady() {
    return (pc.iceConnectionState === 'connected' || pc.iceConnectionState === 'completed') &&
      (!pc.connectionState || pc.connectionState === 'connected');
  }
  function reportRoute() {
    if (closed || established || stage !== 'negotiated') return;
    // Fixed labels only. No addresses, route names or session descriptions
    // enter the UI, and no hint can mark a call connected.
    const route = transportReady() ? 'audio' : !relayOnly && localNamesOnly ? 'local' : 'pairing';
    if (route !== lastRoute) {
      lastRoute = route;
      bridge.routeHint?.(route);
    }
  }
  function audioPath(requireUnmuted) {
    return transportReady() &&
      remote.srcObject?.getAudioTracks().some(t => t.readyState === 'live' && (!requireUnmuted || !t.muted));
  }
  function playable() {
    return audioPath(true);
  }
  function cancelProbe() {
    clearTimeout(handoffTimer);
    clearTimeout(probe?.timer);
    clearTimeout(stall?.timer);
    probe = null;
    stall = null;
    audioSample = null;
  }
  async function inboundAudio(transport) {
    try {
      const stats = await transport.getStats();
      if (stats.size === 0) return null;
      let packets = 0;
      stats.forEach(row => {
        if (row.type !== 'inbound-rtp' || (row.kind || row.mediaType) !== 'audio') return;
        if (!Number.isFinite(row.packetsReceived) || row.packetsReceived < 0) packets = NaN;
        else packets += row.packetsReceived;
      });
      return Number.isFinite(packets) ? packets : null;
    } catch { return null; }
  }
  async function reportStall() {
    if (caller || !requestRecovery || restarted || stage !== 'negotiated') return;
    const transport = pc, check = {}, starting = !established;
    if (starting && (!controlReady || stall)) return;
    stall = check;
    const current = () => !closed && stall === check && pc === transport && !restarted &&
      (starting ? controlReady && !established : interrupted) && stage === 'negotiated' && navigator.onLine !== false;
    const initial = await inboundAudio(transport);
    if (!current() || (starting ? initial !== 0 : !(initial > 0))) return;
    // Recheck even if the track is now muted. Only the other endpoint may
    // restart ICE. No packet counts or network details leave this renderer.
    const stillStalled = async () => {
      const packets = await inboundAudio(transport);
      return current() && packets === initial && (!starting || audioPath(false));
    };
    check.timer = setTimeout(async () => {
      if (await stillStalled()) requestRecovery(stillStalled);
    }, starting ? 6500 : 1800);
  }
  function verifyAudio(confirmRestart = false) {
    if (closed || probe || stage !== 'negotiated' || !playable()) return;
    // ICE can still look healthy after a default network switch. During
    // setup or recovery compare only a transient inbound audio counter. No
    // addresses, track IDs, timing history or media leave this WebView.
    const transport = pc;
    const check = {previous:null};
    probe = check;
    async function sample() {
      if (closed || probe !== check || transport !== pc) return;
      const canRead = typeof transport.getStats === 'function';
      const packets = canRead ? await inboundAudio(transport) : null;
      if (closed || probe !== check || transport !== pc) return;
      if (stage !== 'negotiated' || !playable()) {
        probe = null;
        return;
      }
      const received = packets !== null && (established
        ? check.previous !== null && packets > check.previous : packets > 0);
      // WebViews without getStats still require a secure transport and
      // a live, unmuted remote track. A stale sample is never sufficient.
      if (canRead && !received) {
        if (packets !== null) check.previous = packets;
        check.timer = setTimeout(sample, 300);
        return;
      }
      const notify = !established || interrupted || confirmRestart;
      cancelProbe();
      clearTimeout(watchdog);
      clearTimeout(deadline);
      clearTimeout(retryTimer);
      retryTimer = undefined;
      established = true;
      interrupted = false;
      if (notify) bridge.status('connected');
    }
    sample();
  }
  function scheduleRecovery() {
    if (!caller || restarted || !restartAllowed || retryTimer !== undefined || navigator.onLine === false) return;
    // Keep the remaining restart for a persistent break. During a brief
    // radio handover the existing ICE pair can recover on its own.
    retryTimer = setTimeout(() => {
      retryTimer = undefined;
      if (interrupted && navigator.onLine !== false) restart();
    }, 1800);
  }
  function interrupt() {
    if (closed || !established) return;
    if (!interrupted) {
      interrupted = true;
      cancelProbe();
      bridge.status('reconnecting');
      // Keep in step with MessengerCallContinuity even if a WebView sleeps.
      // Duplicate network and ICE notifications cannot move this deadline.
      watchdog = setTimeout(() => fail('route'), 25000);
      reportStall();
    }
    scheduleRecovery();
    verifyAudio();
  }
  function networkChanged(confirmRestart = false) {
    if (closed || !established || !pc) return;
    if (interrupted || !playable()) return interrupt();
    if (probe || stage !== 'negotiated') return;
    // The native hint carries no network details. Check for continuing
    // traffic before interrupting a call that is still working.
    handoffTimer = setTimeout(interrupt, 1500);
    verifyAudio(confirmRestart);
  }
  window.callNetworkChanged = () => networkChanged();
  window.addEventListener('online', window.callNetworkChanged);
  // Android and ICE can both keep reporting a working transport when only
  // one direction of audio has stopped. Sample on the existing native poll
  // loop. A missing counter or a single old sample is never a reason to
  // restart. The normal handoff probe must also confirm the interruption.
  window.callCheckAudio = async () => {
    if (closed || !established || interrupted || !pc || stage !== 'negotiated' ||
        probe || audioSample?.pending) return;
    if (!playable()) return networkChanged();
    const transport = pc, previous = audioSample, sample = {pending:true};
    audioSample = sample;
    const packets = await inboundAudio(transport);
    if (closed || audioSample !== sample || transport !== pc) return;
    if (interrupted || probe || stage !== 'negotiated' || !(packets > 0)) {
      audioSample = null;
      return;
    }
    const now = performance.now();
    audioSample = {packets, at:now};
    if (previous?.packets === packets && now - previous.at >= 3500) networkChanged();
  };
  function onlyLocalNames(sdp) {
    const candidates = sdp.split(/\r?\n/).filter(line => line.startsWith('a=candidate:'));
    return candidates.length > 0 && candidates.every(line => {
      const fields = line.split(' ',8);
      return fields[6] === 'typ' && fields[7] === 'host' && /\.local\.?$/i.test(fields[4]);
    });
  }
  function routeFailure() {
    return !relayOnly && localNamesOnly ? 'network' : 'route';
  }
  function restart() {
    queue(async () => {
      // Only the caller can restart. One attempt fits the encrypted service's
      // two offers and three replies (including accept). Older peers never opt in.
      if ((established && !interrupted) || restarted || !caller || !restartAllowed || stage !== 'negotiated') return;
      restarted = true;
      stage = 'awaitAnswer';
      lastRoute = undefined;
      localNamesOnly = false;
      cancelProbe();
      if (!interrupted) bridge.status('reconnecting');
      await sendDescription(await pc.createOffer({iceRestart:true}));
    });
  }
  async function gather(description) {
    await pc.setLocalDescription(description);
    if (closed) return;
    // The previous offer can already have candidates and a completed
    // gathering state. Wait for this bundled negotiation's ICE generation
    // before publishing anything. Never splice routes into another SDP.
    const generation = sdp => sdp?.match(/^a=ice-ufrag:([^\s]+)$/m)?.[1];
    const expected = generation(description.sdp);
    const current = () => !expected || generation(pc.localDescription?.sdp) === expected;
    const gathered = () => pc.iceGatheringState === 'complete' && current() &&
      pc.localDescription?.sdp.includes('a=candidate:');
    // Some WebViews publish "complete" before localDescription contains
    // candidates, particularly during an ICE restart. Watch both events and
    // read back the browser's SDP, never manufacture or de-obfuscate routes.
    if (!gathered()) {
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
          if (gathered()) done();
        }
        stopGathering = done;
        pc.addEventListener?.('icegatheringstatechange', changed);
        pc.addEventListener?.('icecandidate', changed);
        changed();
      });
    }
    if (!closed && !current()) throw Error();
  }
  async function sendDescription(description, remoteOffer) {
    await gather(description);
    if (closed) return;
    // A direct answerer can already have a peer-reflexive path before
    // WebView lists local candidates. Keep that proven ICE transport and its
    // certificate. A relay-only call always needs validated relay candidates.
    const pairedAnswer = () => !caller && !relayOnly &&
      (pc.iceConnectionState === 'connected' || pc.iceConnectionState === 'completed');
    if (!pairedAnswer() && !restarted && !pc.localDescription?.sdp.includes('a=candidate:')) {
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
    // Regathering on the answerer replaces the transport. Its new ICE pair
    // can be viable even when the original transport never found a route.
    if (!pairedAnswer() && !desc.sdp.includes('a=candidate:')) return fail(relayOnly ? 'route' : 'network');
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
      slot.direction = audioOnly ? 'recvonly' : 'sendrecv';
      if (audioOnly) return;
      videoSender = slot.sender;
      videoSender.setStreams?.(stream);
    }
  }
  window.callStart = (outgoing, withVideo, allowStun, relay, requireRelay = false, enableCamera = true, answerWithoutCamera = false) => {
    if (closed || ready) return;
    ready = true; caller = outgoing; video = withVideo; useStun = allowStun === true;
    relayOnly = requireRelay === true;
    mediaRelay = useStun || relayOnly ? relay : undefined;
    if (relayOnly && !mediaRelay) return fail('route');
    // Answering a video call without a camera is a permanent local choice
    // for this call. A later offer, foreground event or camera command cannot
    // turn a receive-only track into a local capture.
    audioOnly = !caller && video && answerWithoutCamera === true;
    cameraWanted = cameraWanted && video && enableCamera === true && !audioOnly;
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
    cancelProbe();
    if (offer && !retry) await makePeer();
    if (closed) return;
    if (retry) restarted = true;
    if (offer && retry) {
      lastRoute = undefined;
      localNamesOnly = false;
    }
    await applyRemote(event);
    if (closed) return;
    if (offer) await sendDescription(await pc.createAnswer(), event);
    if (closed) return;
    stage = 'negotiated';
    reportRoute();
    if (answer && !retry && event.allowRestart === true) {
      restartAllowed = true;
      if (!established) retryTimer = setTimeout(restart, 6500);
    }
    // If only the caller hears audio it cancels its setup timer. A live
    // receiver with no first packet can use the same confirmed stall report
    // over the existing channel. The original setup deadline still applies.
    if (offer && !retry) reportStall();
    if (!established || interrupted) verifyAudio();
    // The answering phone may have kept receiving audio throughout the
    // restart. Confirm new packets to release its temporary setup lease
    // without pretending the healthy side disconnected.
    else if (offer && retry) networkChanged(true);
  });
  window.callMute = value => {
    if (stream) stream.getAudioTracks().forEach(track => { track.enabled = !value; });
  };
  window.callSwitchCamera = () => {
    if (audioOnly || interrupted || !videoSender || !stream || closed || !stream.getVideoTracks().length) return;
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
    if (audioOnly || !video || !videoSender || !stream || cameraWanted || interrupted) return;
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
