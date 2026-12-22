'use strict';
(() => {
  const remote = document.getElementById('remote');
  const picture = document.getElementById('picture');
  const local = document.getElementById('local');
  const bridge = window.MessengerCall;
  let pc, stream, ready = false, closed = false, video = false, caller = false, useStun = false, stage = 'new';
  let watchdog, deadline, videoSender, mediaRelay, backupRelay, retryTimer, stopGathering;
  let restartAllowed = false, restarted = false, established = false, localNamesOnly = false, lastRoute;
  let interrupted = false, audioOnly = false, handoffTimer, probe;
  let requestRecovery, stall, controlReady = false, audioSample, output;
  let cameraChange = 0, cameraWanted = true, rear = false, relayOnly = false;
  let relayBusy = false;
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
    mediaRelay = backupRelay = undefined;
    detachOutput();
    local.srcObject = null;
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
  // The call can outlive the screen. Keep sound on its own audio element so
  // suspending a hidden video, replacing a camera or receiving video first
  // cannot pause or duplicate the remote microphone.
  function detachOutput() {
    clearTimeout(output?.retry);
    if (output?.paused && !closed) bridge.playbackPaused?.(false);
    output = undefined;
    remote.onplaying = remote.onpause = null;
    remote.srcObject = picture.srcObject = null;
  }
  function bindAudio(transport, track, receiver) {
    if (output?.track === track && output.transport === transport) return;
    clearTimeout(output?.retry);
    const player = {transport, track, receiver, paused:output?.paused || false, pending:false};
    output = player;
    const current = () => !closed && transport === pc && player === output;
    function state(paused) {
      if (!current() || player.paused === paused) return;
      player.paused = paused;
      bridge.playbackPaused?.(paused);
    }
    remote.onpause = () => { if (remote.paused) state(true); };
    const playing = () => {
      if (!current() || remote.paused) return;
      clearTimeout(player.retry);
      player.started = true;
      state(false);
    };
    remote.onplaying = playing;
    player.play = async first => {
      if (!current() || player.pending || track.readyState !== 'live') return;
      player.pending = true;
      try {
        await remote.play();
        if (!current()) return;
        if (remote.paused) state(true);
        else playing();
      } catch (error) {
        if (!current()) return;
        // A start interrupted by attachment or sleep gets one local retry.
        // Do not fight a deliberate pause or loop on an Android policy denial.
        if (first && !player.started && !player.paused && error?.name === 'AbortError') {
          player.retry = setTimeout(() => player.play(false), 300);
        } else state(true);
      } finally { player.pending = false; }
    };
    remote.srcObject = new MediaStream([track]);
    track.onunmute = () => {
      if (current() && (!established || interrupted)) {
        reportRoute();
        verifyAudio();
      }
    };
    track.onmute = () => { if (current() && established) networkChanged(); };
    player.play(true);
  }
  function findIncomingAudio() {
    if (closed || output || !pc?.getTransceivers || stage !== 'negotiated') return;
    // Some WebViews resume with an active receiver before dispatching ontrack.
    // A reserved slot or send-only microphone is never a remote media source.
    let slots;
    try { slots = pc.getTransceivers(); } catch { return; }
    const slot = slots.find(t => t.mid != null &&
      (t.currentDirection === 'sendrecv' || t.currentDirection === 'recvonly') &&
      t.receiver?.track?.kind === 'audio' && t.receiver.track.readyState === 'live');
    if (slot) bindAudio(pc, slot.receiver.track, slot.receiver);
  }
  window.callResumeAudio = () => {
    if (!closed && established && !interrupted && output?.paused) output.play(false);
  };
  function showPicture() {
    if (!closed && picture.srcObject && picture.paused && !document.hidden) {
      // A video renderer that is asleep must never tear down working audio.
      picture.play().catch(() => {});
    }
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
  function attachControls(transport) {
    controlReady = false;
    requestRecovery = window.VellivexCallControls?.attach(transport, caller, 0, (seat,token) => {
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
  }
  function buildTransport() {
    const iceServers = useStun && !relayOnly ? [{urls:'stun:stun.cloudflare.com:3478'}] : [];
    if ((useStun || relayOnly) && mediaRelay) iceServers.push(mediaRelay);
    pc = new RTCPeerConnection({iceServers, iceTransportPolicy:relayOnly?'relay':'all', iceCandidatePoolSize:0, bundlePolicy:'max-bundle'});
    if (relayOnly && pc.getConfiguration?.().iceTransportPolicy !== 'relay') return fail('route');
    const transport = pc;
    if (relayOnly) pc.onicecandidateerror = event => {
      // A code on one interface is not a call failure. Report a busy
      // relay only if the final generation also has no usable candidate.
      if (!closed && transport === pc && event.errorCode === 486) relayBusy = true;
    };
    attachControls(transport);
    pc.ontrack = event => {
      if (closed || transport !== pc || (event.track.kind === 'video' && !video)) return;
      if (event.track.kind === 'video') {
        picture.muted = true;
        picture.srcObject = new MediaStream([event.track]);
        event.track.onunmute = () => { if (transport === pc) showPicture(); };
        showPicture();
      } else if (event.track.kind === 'audio') {
        bindAudio(transport, event.track, event.receiver);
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
    if (!restarted) bridge.status('connecting');
  }
  function transportReady() {
    return (pc.iceConnectionState === 'connected' || pc.iceConnectionState === 'completed') &&
      (!pc.connectionState || pc.connectionState === 'connected');
  }
  function reportRoute(unreadable = false) {
    if (closed || established || stage !== 'negotiated') return;
    // Fixed labels only. No addresses, route names or session descriptions
    // enter the UI, and no hint can mark a call connected.
    const route = transportReady() ? (unreadable ? 'stats' : 'audio') :
      relayOnly ? 'relay' : localNamesOnly ? 'local' : 'pairing';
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
    forgetStall();
    probe = null;
    audioSample = null;
  }
  function audioPackets(stats) {
    let packets = 0, found = false;
    stats.forEach(row => {
      if (row.type !== 'inbound-rtp' || (row.kind || row.mediaType) !== 'audio') return;
      found = true;
      if (!Number.isSafeInteger(row.packetsReceived) || row.packetsReceived < 0) packets = NaN;
      else packets += row.packetsReceived;
    });
    // Distinguish "no inbound stream in this report" from invalid evidence.
    if (!found) return undefined;
    return Number.isSafeInteger(packets) ? packets : null;
  }
  async function inboundAudio(transport) {
    const player = output;
    let missing = null;
    try {
      const stats = await transport.getStats();
      const packets = audioPackets(stats);
      if (closed || transport !== pc || player !== output) return null;
      if (packets != null) return packets;
      // No inbound stream yet is common on the first sample. An invalid
      // counter is different and cannot prove a stall or a successful call.
      if (stats.size && packets === undefined) missing = 0;
    } catch { /* A WebView can expose only the selected receiver's counters. */ }
    if (closed || !player || output !== player || player.transport !== transport ||
        player.receiver?.track !== player.track || typeof player.receiver.getStats !== 'function') return missing;
    try {
      const packets = audioPackets(await player.receiver.getStats());
      if (closed || player !== output || transport !== pc) return null;
      return packets === undefined ? missing : packets;
    } catch { return !closed && player === output && transport === pc ? missing : null; }
  }
  function forgetStall() {
    clearTimeout(stall?.timer);
    stall = null;
  }
  async function reportStall() {
    if (closed || caller || !requestRecovery || restarted || stage !== 'negotiated' ||
        navigator.onLine === false) return;
    const transport = pc, check = {}, starting = !established;
    if (starting && (!controlReady || stall)) return;
    stall = check;
    const current = () => {
      if (stall !== check) return false;
      if (navigator.onLine === false) {
        forgetStall();
        return false;
      }
      return !closed && pc === transport && !restarted &&
        (starting ? controlReady && !established : interrupted) && stage === 'negotiated';
    };
    const initial = await inboundAudio(transport);
    // An empty first read during startup is inconclusive. Let the next
    // native check obtain a baseline without inventing a zero or a stall.
    if (starting && initial === null && stall === check) stall = null;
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
      const canRead = typeof transport.getStats === 'function' || typeof output?.receiver?.getStats === 'function';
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
        reportRoute(packets === null);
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
  function resumeRecipientCheck() {
    // A network outage can invalidate a sample while the control channel
    // survives. Require a fresh baseline on return. Keep the original
    // watchdog, consent, request budget and caller-led restart.
    if (!caller && controlReady && !stall && (!established || interrupted)) reportStall();
  }
  window.callNetworkChanged = () => {
    networkChanged();
    resumeRecipientCheck();
  };
  window.addEventListener('offline', forgetStall);
  window.addEventListener('online', window.callNetworkChanged);
  // Android and ICE can both keep reporting a working transport when only
  // one direction of audio has stopped. Sample on the existing native poll
  // loop. A missing counter or a single old sample is never a reason to
  // restart. The normal handoff probe must also confirm the interruption.
  window.callCheckAudio = async () => {
    if (closed || !pc || stage !== 'negotiated' || audioSample?.pending) return;
    // A first unmute may precede readable stats. The pending playback probe
    // must not prevent a fresh baseline for a confirmed one-way setup stall.
    resumeRecipientCheck();
    if (probe) return;
    if (!established || interrupted) {
      // Do not depend on a delayed track, unmute or connection event after
      // screen-off. The existing packet checks and deadlines still apply.
      findIncomingAudio();
      reportRoute();
      verifyAudio();
      return;
    }
    if (!playable()) return networkChanged();
    if (remote.paused === true) remote.onpause?.();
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
  function replaceTransport() {
    // Retire the old connection before creating another. WebView can keep
    // choosing a working UDP control path with no audio after setConfiguration.
    // Preserve the actual capture tracks, their mute state and the setup timer.
    const previous = pc;
    pc = null;
    previous.close();
    detachOutput();
    videoSender = null;
    buildTransport();
  }
  function tryBackupRelay(replacingPeer = false) {
    // Each side decides independently using only its own verified media.
    // A working leg keeps its transport, even if its peer reports a stall.
    // The alternative is the same validated endpoint, never a new address.
    if (!relayOnly || !backupRelay || established) return true;
    mediaRelay = backupRelay;
    backupRelay = undefined;
    if (replacingPeer) return true;
    try {
      if (restarted) {
        replaceTransport();
        return !closed;
      }
      pc.setConfiguration({...pc.getConfiguration(),iceServers:[mediaRelay],iceTransportPolicy:'relay'});
      if (pc.getConfiguration().iceTransportPolicy === 'relay') return true;
    } catch { /* Never fall back to a direct route. */ }
    fail('route');
    return false;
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
      // UDP can allocate a relay yet never deliver the first audio packet.
      // Reuse the sole negotiated ICE restart to try TCP in that case.
      if (!tryBackupRelay()) return;
      await sendDescription(await pc.createOffer({iceRestart:true}));
    });
  }
  async function gather(description) {
    relayBusy = false;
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
      if (!tryBackupRelay(!caller)) return;
      if (caller) {
        await gather(await pc.createOffer({iceRestart:true}));
      } else {
        // An answerer cannot initiate an ICE restart. Replace only its
        // unannounced transport and apply the same authenticated offer.
        replaceTransport();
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
    if (!pairedAnswer() && !desc.sdp.includes('a=candidate:')) {
      if (relayOnly && relayBusy && !established) bridge.routeHint?.('busy');
      return fail(relayOnly ? 'route' : 'network');
    }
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
    // Gathering UDP and TCP simultaneously can exhaust the per-user TURN
    // allocations before the sole restart. Split only an exact, approved
    // pair on the same server. Do not add endpoints or change TLS choices.
    if (relayOnly && Array.isArray(relay?.urls) && relay.urls.length === 2) {
      const udp = relay.urls.find(url => typeof url === 'string' &&
        url.startsWith('turn:') && url.endsWith('?transport=udp'));
      const tcp = relay.urls.find(url => udp && url === udp.slice(0,-3)+'tcp');
      if (tcp) {
        mediaRelay = {...relay,urls:[udp]};
        backupRelay = {...relay,urls:[tcp]};
      }
    }
    if (relayOnly && !mediaRelay) return fail('route');
    // Answering a video call without a camera is a permanent local choice
    // for this call. A later offer, foreground event or camera command cannot
    // turn a receive-only track into a local capture.
    audioOnly = !caller && video && answerWithoutCamera === true;
    cameraWanted = cameraWanted && video && enableCamera === true && !audioOnly;
    local.hidden = !cameraWanted;
    picture.hidden = !video;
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
      if (!tryBackupRelay()) return;
    }
    // The other side can replace an unproven transport while this side has
    // already received audio. Rebind the optional channel for its new peer.
    // Use only the authenticated descriptions, unchanged, and let WebRTC
    // validate both fingerprints and handle the media association.
    const fingerprint = sdp => sdp?.match(/^a=fingerprint:sha-256 [^\r\n]+/m)?.[0];
    const previous = retry && established && fingerprint(pc.remoteDescription?.sdp);
    const changedPeer = previous && previous !== fingerprint(event.sdp);
    if (changedPeer && !caller) attachControls(pc);
    await applyRemote(event);
    if (closed) return;
    if (changedPeer && caller) attachControls(pc);
    if (offer) await sendDescription(await pc.createAnswer(), event);
    if (closed) return;
    stage = 'negotiated';
    findIncomingAudio();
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
    else if (!document.hidden && ready && video) showPicture();
  });
  window.addEventListener('pagehide', stop);
  bridge.ready();
})();
