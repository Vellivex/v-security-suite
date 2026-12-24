// Experimental browser/WebView engine. A single capture supplies two independent peer connections.
const CAPTURE_LIMIT_MS=12_000, ICE_LIMIT_MS=5_000, START_LIMIT_MS=35_000;

function fail(message) { throw new Error(message); }
function timeout(task,limit) {
  let timer;
  return Promise.race([task,new Promise((_,reject)=>{ timer=setTimeout(()=>reject(new Error('Call timed out')),limit); })])
    .finally(()=>clearTimeout(timer));
}
function safeSdp(sdp) {
  if (typeof sdp !== 'string' || sdp.length>65_000 || !sdp.includes('a=fingerprint:sha-256 ') || !sdp.includes('a=candidate:'))
    fail('No direct connection');
}
async function fullDescription(pc,description,relayOnly) {
  await pc.setLocalDescription(description);
  if (pc.iceGatheringState!=='complete') {
    await new Promise(resolve=>{
      function finish() { clearTimeout(timer); pc.removeEventListener('icegatheringstatechange',change); resolve(); }
      function change(){ if (pc.iceGatheringState==='complete') finish(); }
      const timer=setTimeout(finish,ICE_LIMIT_MS);
      pc.addEventListener('icegatheringstatechange',change); change();
    });
  }
  const d=pc.localDescription; safeSdp(d?.sdp);
  if (relayOnly && !window.VellivexCallControls?.relayDescription(d.sdp)) fail('Relay unavailable');
  return {type:d.type,sdp:d.sdp};
}

// Read only incoming RTP volume. Do not sample the microphone, retain audio or send
// activity reports. Missing source levels simply leave both tiles neutral.
export function incomingVolume(pc,now) {
  if(!['connected','completed'].includes(pc.iceConnectionState)) return 0;
  try {
    const receiver=pc.getReceivers().find(r=>r.track?.kind==='audio' && r.track.readyState==='live');
    if(!receiver || receiver.track.muted) return 0;
    let level=0;
    for(const source of receiver.getSynchronizationSources()) {
      // WebViews report either an epoch timestamp or one relative to this page.
      const age=source.timestamp>=1e12 ? performance.timeOrigin+now-source.timestamp : now-source.timestamp;
      if(age>=-20 && age<=500 && Number.isFinite(source.audioLevel) && source.audioLevel<=1) {
        level=Math.max(level,source.audioLevel);
      }
    }
    return level;
  } catch { return 0; }
}

// Hysteresis prevents tiny changes between two equally loud voices from flipping the layout.
export class GroupSpeaker {
  #active=-1; #heard=0;
  update(levels,now) {
    const current=this.#active;
    const candidate=levels[1]>levels[0]?1:0;
    if(levels[candidate]>=0.014) {
      if(current<0 || levels[current]<0.009 || levels[candidate]>1.6*levels[current]) this.#active=candidate;
      this.#heard=now;
    } else if(now-this.#heard>=900) this.#active=-1;
    return this.#active;
  }
}

export class GroupCallMesh {
  #seat; #authority; #send; #remote; #localView; #state; #scope; #links=new Map(); #local;
  #lease; #startTimer; #started=false; #renewing=false; #unsubscribe;
  #mediaRelay; #relayOnly; #onActivity; #rear = false; #changing = false; #camera = true; #muted = false;
  #speakerTimer; #onSpeaker;
  #reduceVideo; #frameProtection; #frames=new Map();
  #voice; #voiceEffect; #voiceFailure;
  #sourceCamera; #mask; #maskOnStart; #maskFailure;
  constructor(seat,{authority,send,onRemote,onClose,onLocal=()=>{},onState=()=>{},mediaRelay,relayOnly=false,reduceVideo=false,onActivity=()=>{},onSpeaker,frameProtection,
    voiceEffect='Original',onVoiceFailure=()=>{},maskOnStart=false,onMaskFailure=()=>{}}) {
    if (!seat.ready) fail('All three verified seats must consent first');
    this.#seat=seat; this.#authority=authority; this.#send=send; this.#remote=onRemote; this.#localView=onLocal; this.#state=onState;
    this.#scope=seat.signal;
    this.#frameProtection=frameProtection;
    this.#voiceEffect=voiceEffect;
    this.#maskOnStart=maskOnStart;
    this.#maskFailure=()=>{
      if(this.#scope.aborted)return;
      try {onMaskFailure();} finally {this.stop();}
    };
    this.#voiceFailure=()=>{
      if(this.#scope.aborted)return;
      try {onVoiceFailure();} finally {this.stop();}
    };
    this.#muted=seat.mediaConsent.muted;
    this.#camera=seat.mediaConsent.video;
    this.#reduceVideo=seat.mediaConsent.video && reduceVideo===true;
    this.#onSpeaker=onSpeaker;
    this.#mediaRelay=mediaRelay;
    this.#relayOnly=relayOnly===true; this.#onActivity=onActivity;
    if(this.#relayOnly && !mediaRelay)fail('Relay unavailable');
    this.#scope.addEventListener('abort',()=>{
      clearInterval(this.#speakerTimer);clearInterval(this.#lease);clearTimeout(this.#startTimer);this.#unsubscribe?.();
      this.#voice?.close();
      this.#mask?.close();
      this.#sourceCamera?.stop();
      this.#local?.getTracks().forEach(track=>track.stop());
      for (const {pc,timer} of this.#links.values()) { clearTimeout(timer); pc.close(); }
      for (const frames of this.#frames.values()) frames.close();
      this.#frames.clear();
      this.#links.clear(); onClose();
      this.#mediaRelay=undefined;
    },{once:true});
  }
  async #fresh() {
    if (this.#scope.aborted) fail('Call closed');
    const snapshot=await timeout(this.#authority.read(),2_500);
    this.#seat.revalidate(snapshot);
    return snapshot;
  }
  setMuted(muted) {
    this.#muted=muted;
    if(this.#voice){
      try {this.#voice.mute(muted);} catch {this.#voiceFailure();}
      return;
    }
    for(const track of this.#local?.getAudioTracks()??[]) track.enabled=!muted;
  }
  // One local microphone pipeline supplies both encrypted links. Remove the
  // capture track before preview or negotiation, including on late failure.
  async #prepareVoice() {
    const audio=this.#local.getAudioTracks();
    if(audio.length!==1)fail('Unexpected microphone count');
    if(this.#voiceEffect==='Original')return;
    const original=audio[0];
    original.enabled=false;
    try {
      this.#local.removeTrack(original);
      const ready=window.VellivexVoiceChain(original,this.#voiceEffect,this.#muted,this.#voiceFailure);
      original.stop();
      await timeout(ready.then(chain=>{
        if(this.#scope.aborted){chain.close();fail('Call ended');}
        this.#voice=chain;
        if(!chain.track || chain.track===original || chain.track.kind!=='audio' || chain.track.readyState!=='live')
          fail('Voice processing unavailable');
        this.#local.addTrack(chain.track);
        if(this.#local.getAudioTracks().length!==1 || this.#local.getAudioTracks()[0]!==chain.track)
          fail('Could not protect microphone');
      }),CAPTURE_LIMIT_MS);
    } catch(error) {
      original.stop();
      this.#voiceFailure();
      throw error;
    }
  }
  #prepareCamera() {
    if(!this.#maskOnStart)return;
    try {
      const cameras=this.#local.getVideoTracks();
      if(!this.#seat.mediaConsent.video || cameras.length!==1)fail('Camera unavailable');
      const original=this.#sourceCamera=cameras[0];
      this.#local.removeTrack(original);
      const mask=this.#mask=window.VellivexCameraMask(original,false,this.#maskFailure);
      if(this.#scope.aborted){mask.close();fail('Call ended');}
      if(!mask.track || mask.track===original || mask.track.kind!=='video' || mask.track.readyState!=='live')
        fail('Camera masking unavailable');
      this.#local.addTrack(mask.track);
      if(this.#local.getVideoTracks().length!==1 || this.#local.getVideoTracks()[0]!==mask.track)
        fail('Could not mask camera');
    } catch(error) {
      this.#maskFailure();
      throw error;
    }
  }
  editMask() {
    if(this.#camera && !this.#scope.aborted && this.#mask) {
      try {this.#mask.edit();} catch {this.#maskFailure();}
    }
  }
  setCamera(enabled) {
    this.#camera=enabled===true && this.#seat.mediaConsent.video;
    if(this.#sourceCamera)this.#sourceCamera.enabled=this.#camera;
    for(const track of this.#local?.getVideoTracks()??[]) track.enabled=this.#camera;
  }
  async switchCamera() {
    // The editor uses front-camera coordinates. Do not change the source
    // beneath an existing mask or switch either peer to unprocessed video.
    if(this.#maskOnStart)return this.#rear;
    if(this.#changing || !this.#camera || this.#scope.aborted || !this.#seat.mediaConsent.video) return this.#rear;
    const current = this.#local?.getVideoTracks()[0];
    if(!current) return this.#rear;
    this.#changing=true;
    // Request a different lens on the same capture track so both links switch atomically.
    // Unsupported devices retain the existing lens and return a visible error.
    try {
      const facingMode = this.#rear ? 'user' : 'environment';
      await current.applyConstraints({...current.getConstraints(),facingMode:{exact:facingMode}});
      if(current.getSettings().facingMode!==facingMode) fail('Lens unavailable');
      this.#rear=!this.#rear;
      return this.#rear;
    } finally { this.#changing=false; }
  }
  stop() { this.#seat.close(); }

  async start() {
    if (this.#started || this.#scope.aborted) fail('Call already started or closed');
    this.#started=true;
    try {
      if (document.visibilityState !== 'visible') fail('Call must remain visible');
      document.addEventListener('visibilitychange',()=>{
        if(document.visibilityState!=='visible') this.stop();
      },{signal:this.#scope});
      window.addEventListener('pagehide',()=>this.stop(),{signal:this.#scope,once:true});
      // subscribe must synchronously install the invalidation handler before the first roster read.
      this.#unsubscribe=this.#authority.subscribe(()=>this.stop());
      await this.#fresh();
      this.#lease=setInterval(async()=>{
        if (this.#renewing || this.#scope.aborted) return;
        this.#renewing=true;
        try { await this.#fresh(); } catch { this.stop(); } finally { this.#renewing=false; }
      },2_000);
      for (const peer of this.#seat.peers) {
        const frames=await this.#frameProtection(peer);
        if (this.#scope.aborted) { frames.close(); fail('Call ended'); }
        this.#frames.set(peer,frames);
      }
      await this.#fresh();
      const consent=this.#seat.mediaConsent;
      const capture=navigator.mediaDevices.getUserMedia({
        audio:{echoCancellation:true,noiseSuppression:true},video:!consent.video?false:this.#reduceVideo?{
          facingMode:'user',width:{ideal:320,max:384},height:{ideal:240,max:288},frameRate:{ideal:10,max:12},
        }:{
          facingMode:'user',width:{ideal:480,max:640},height:{ideal:360,max:480},frameRate:{ideal:12,max:18},
        },
      }).then(stream=>{
        if(this.#scope.aborted){stream.getTracks().forEach(t=>t.stop());fail('Call ended');}
        return stream;
      });
      this.#local=await timeout(capture,CAPTURE_LIMIT_MS);
      if(this.#scope.aborted) {this.#local.getTracks().forEach(track=>track.stop());fail('Call ended');}
      if(!consent.video && this.#local.getVideoTracks().length) fail('Unexpected camera track');
      // Set privacy choices before previewing, negotiating or attaching tracks to either peer.
      await this.#prepareVoice();
      if(this.#scope.aborted)fail('Call ended');
      this.#prepareCamera();
      if(this.#scope.aborted)fail('Call ended');
      this.setMuted(this.#muted);
      if(this.#scope.aborted)fail('Call ended');
      this.setCamera(this.#camera);
      this.#localView(this.#local);
      for(const track of this.#local.getTracks()) if(track!==this.#voice?.track && track!==this.#mask?.track)
        track.onended=()=>this.stop();
      await this.#fresh();
      for(const peer of this.#seat.peers) {
        const iceServers=consent.stun&&!this.#relayOnly?[{urls:'stun:stun.cloudflare.com:3478'}]:[];
        if((consent.stun || this.#relayOnly) && this.#mediaRelay)iceServers.push(this.#mediaRelay);
        const pc=new RTCPeerConnection({iceServers, iceTransportPolicy:this.#relayOnly?'relay':'all',
          encodedInsertableStreams:true,bundlePolicy:'max-bundle',iceCandidatePoolSize:0});
        const link={pc,stage:this.#seat.self<peer?'offer':'awaitOffer',timer:null,queue:Promise.resolve()};
        this.#links.set(peer,link);
        if(this.#relayOnly && pc.getConfiguration?.().iceTransportPolicy!=='relay')fail('Relay unavailable');
        window.VellivexCallControls?.attach(pc,link.stage==='offer',this.#seat.peers.indexOf(peer),this.#onActivity);
        pc.ontrack=event=>{ if (!this.#scope.aborted && event.streams[0]) this.#remote(peer,event.streams[0]); };
        pc.oniceconnectionstatechange=()=>{
          if (this.#scope.aborted) return;
          const state=pc.iceConnectionState;
          this.#state(this.#links.size===2 && [...this.#links.values()].every(v=>['connected','completed'].includes(v.pc.iceConnectionState)) ? 'connected' : 'connecting');
          if(state==='failed'||state==='closed') this.stop();
          else if(state==='disconnected'){
            clearTimeout(link.timer); link.timer=setTimeout(()=>this.stop(),6000);
          }else if(state==='connected'||state==='completed') clearTimeout(link.timer);
        };
        for(const track of this.#local.getTracks()) pc.addTrack(track,this.#local);
        if(this.#reduceVideo) window.VellivexReduceVideo?.(pc, 140000);
        // The offering side must request a video section even when it publishes no camera.
        // An answer automatically receives the existing offer's video section.
        if(consent.receiveOnly && link.stage==='offer') pc.addTransceiver('video',{direction:'recvonly'});
        this.#frames.get(peer).attach(pc);
      }
      if(this.#onSpeaker) {
        const speaker=new GroupSpeaker();
        let previous=-1;
        this.#speakerTimer=setInterval(()=>{
          if(this.#scope.aborted) return;
          const now=performance.now();
          const current=speaker.update(this.#seat.peers.map(peer=>incomingVolume(this.#links.get(peer).pc,now)),now);
          if(current!==previous) {
            previous=current;
            this.#onSpeaker(current);
          }
        },250);
      }
      this.#startTimer=setTimeout(()=>{
        if ([...this.#links.values()].some(({pc})=>!['connected','completed'].includes(pc.iceConnectionState))) this.stop();
      },START_LIMIT_MS);
      for(const [peer,link] of this.#links) if(link.stage==='offer') {
        link.stage='awaitAnswer';
        const description=await fullDescription(link.pc,await link.pc.createOffer(),this.#relayOnly);
        await this.#send(await this.#seat.seal(peer,description,await this.#fresh()));
      }
    } catch(error) { this.stop();throw error; }
  }

  // The transport retains early opaque envelopes until start has created both links. Never buffer raw SDP in storage.
  async receive(box) {
    if (this.#scope.aborted) fail('Call closed');
    const link=this.#links.get(box?.from);
    if (!link) fail('Links not ready');
    link.queue=link.queue.then(async()=>{
      const description=await this.#seat.open(box,await this.#fresh());
      safeSdp(description?.sdp);
      if ((link.stage==='awaitOffer' && description.type==='offer')||(link.stage==='awaitAnswer' && description.type==='answer')) {
        link.stage='negotiated';
        await link.pc.setRemoteDescription({type:description.type,sdp:description.sdp});
        this.#frames.get(box.from).attach(link.pc);
        if(description.type==='offer') {
          const answer=await fullDescription(link.pc,await link.pc.createAnswer(),this.#relayOnly);
          await this.#send(await this.#seat.seal(box.from,answer,await this.#fresh()));
        }
      } else fail('Invalid group call negotiation');
    }).catch(error=>{this.stop();throw error;});
    return link.queue;
  }
}
