import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import vm from 'node:vm';

// Synthetic transports exercise consent and routing. The frame worker has
// separate coverage with real encoded audio/video and its pinned bundle.
const fixtureMedia = () => ({attach(){}, close(){}});

const script = await readFile(new URL('../apps/messenger/android/app/src/main/assets/messenger-call/client.js',import.meta.url),'utf8');
const controls = await readFile(new URL('../apps/messenger/android/app/src/main/assets/messenger-call/controls.js',import.meta.url),'utf8');

function endpoint() {
  const captures = [], networks = [], sent = [];
  const tracks = [{enabled:true, stop(){this.stopped = true;}}];
  const stream = {getTracks:()=>tracks,getAudioTracks:()=>tracks,getVideoTracks:()=>[]};
  class Peer {
    constructor(config) { networks.push(JSON.parse(JSON.stringify(config.iceServers))); }
    addTrack() {}
    close() {}
    async createOffer() { return {type:'offer',sdp:'a=fingerprint:sha-256 synthetic\r\na=candidate:1\r\n'}; }
    async setLocalDescription(value) { this.localDescription = value; this.iceGatheringState='complete'; }
  }
  const window = {VellivexMedia:fixtureMedia,MessengerCall:{ready(){},send(value){sent.push(JSON.parse(value));},status(){},failure(reason){assert.fail(reason);}},
    addEventListener(){},RTCPeerConnection:Peer};
  const navigator = {mediaDevices:{async getUserMedia(args){captures.push(args); return stream;}}};
  vm.runInNewContext(script,{window,document:{getElementById(){return {};}},
    navigator,RTCPeerConnection:Peer,setTimeout,clearTimeout});
  return {window,captures,networks,sent,tracks};
}

test('caller does not capture or create an ICE transport before explicit answer',async()=>{
  const {window,captures,networks}=endpoint();
  window.callStart(true,true,true);
  window.callStop();
  window.callReceive({type:'accept'});
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(captures.length,0); assert.deepEqual(networks,[]);
});
for (const stun of [undefined,false,true]) {
  test('initiator uses only the local STUN consent value '+stun,async()=>{
    const {window,captures,networks,sent,tracks}=endpoint();
    window.callStart(true,false,stun);
    window.callReceive({type:'accept',allowStun:!stun});
    await new Promise(resolve=>setImmediate(resolve));
    assert.equal(captures.length,1);
    assert.deepEqual(networks,[stun?[{urls:'stun:stun.cloudflare.com:3478'}]:[]]);
    assert.equal(sent[0].type,'offer');
    window.callStop();
    assert.equal(tracks[0].stopped,true);
  });
}
test('TURN is local opt-in and temporary credentials never enter signaling',async()=>{
  const relay={urls:['turn:turn.vellivex.com'],username:'temporary-local-user',credential:'synthetic-private-credential'};
  for(const help of [false,true]){
    const {window,networks,sent}=endpoint();
    window.callStart(true,false,help,relay);
    window.callReceive({type:'accept',mediaRelay:{urls:'turn:unexpected.test'},allowStun:true});
    await new Promise(resolve=>setImmediate(resolve));
    assert.deepEqual(networks,[help?[{urls:'stun:stun.cloudflare.com:3478'},relay]:[]]);
    assert.deepEqual(Object.keys(sent[0]).sort(),['sdp','type']);
    assert.equal(JSON.stringify(sent).includes(relay.credential),false);
    window.callStop();
  }
});

test('callee only acknowledges after explicitly starting and waits for caller offer before capture',()=>{
  const {window,captures,networks,sent}=endpoint();
  assert.deepEqual(sent,[]);
  window.callStart(false,true,true);
  assert.deepEqual(sent,[{type:'accept'}]);
  assert.equal(captures.length,0); assert.deepEqual(networks,[]);
  window.callStop();
});

test('backgrounding releases the camera, including a pending restart, while audio stays enabled', async () => {
  const track = kind => ({kind, enabled:true, readyState:'live', stop() { this.readyState = 'ended'; }});
  const audio = track('audio'), original = track('video');
  const tracks = [audio, original];
  const stream = {
    getTracks:() => [...tracks],
    getAudioTracks:() => tracks.filter(t => t.kind === 'audio'),
    getVideoTracks:() => tracks.filter(t => t.kind === 'video'),
    addTrack:t => tracks.push(t),
    removeTrack:t => { const i = tracks.indexOf(t); if (i >= 0) tracks.splice(i, 1); },
  };
  let cameraSender, nextCapture, failure;
  class Peer {
    addTrack(track) {
      const sender = {track, async replaceTrack(next) { this.track = next; }};
      if (track.kind === 'video') cameraSender = sender;
      return sender;
    }
    async createOffer() { return {type:'offer', sdp:'a=fingerprint:sha-256 synthetic\r\na=candidate:1\r\n'}; }
    async setLocalDescription(value) { this.localDescription = value; this.iceGatheringState = 'complete'; }
    close() {}
  }
  const window = {VellivexMedia:fixtureMedia,RTCPeerConnection:Peer, addEventListener() {},
    MessengerCall:{ready() {}, send() {}, status() {}, cameraUnavailable() {}, failure(reason) { failure = reason; }}};
  const navigator = {mediaDevices:{getUserMedia(args) {
    return args.audio ? Promise.resolve(stream) : new Promise(resolve => { nextCapture = resolve; });
  }}};
  vm.runInNewContext(script, {window, navigator, RTCPeerConnection:Peer, document:{getElementById:() => ({})},
    setTimeout, clearTimeout});
  const tick = () => new Promise(resolve => setImmediate(resolve));
  window.callStart(true, true, false);
  window.callReceive({type:'accept'});
  await tick();
  try {
    window.callCamera(false);
    assert.equal(original.readyState, 'ended');
    assert.equal(cameraSender.track, null);
    window.callCamera(true);
    window.callCamera(false);
    const interrupted = track('video');
    nextCapture({getVideoTracks:() => [interrupted]});
    await tick();
    assert.equal(interrupted.readyState, 'ended');
    assert.equal(cameraSender.track, null);
    assert.equal(tracks.length, 1);

    window.callCamera(true);
    const resumed = track('video');
    nextCapture({getVideoTracks:() => [resumed]});
    await tick();
    assert.equal(cameraSender.track, resumed);
    assert.equal(audio.readyState, 'live');
    assert.equal(audio.enabled, true);
    assert.equal(failure, undefined);
  } finally { window.callStop(); }
});

// Simulate the Android grant separately from WebView command delivery. The
// renderer can receive the foreground transition after capture has resolved.
// Check the first attached tracks, including a broken or incomplete processor.
// A camera failure may preserve protected audio, never the input camera.
for (const fault of ['none','original-mic','original-camera','extra-mic','bad-mask','failed-camera','delayed-voice']) {
  test('pre-call selection filters before publication: '+fault, async()=>{
    const track=kind=>({kind,readyState:'live',enabled:true,stop(){this.readyState='ended';}});
    const mic=track('audio'), camera=track('video'), safeMic=track('audio'), safeCamera=track('video');
    const tracks=[mic,camera];
    if(fault==='extra-mic')tracks.push(track('audio'));
    const stream={
      getTracks:()=>tracks.slice(),
      getAudioTracks:()=>tracks.filter(t=>t.kind==='audio'),
      getVideoTracks:()=>tracks.filter(t=>t.kind==='video'),
      addTrack:t=>tracks.push(t),removeTrack:t=>{const i=tracks.indexOf(t);if(i>=0)tracks.splice(i,1);}
    };
    const submissions=[],failed=[];
    let captures=0,release;
    class Peer {
      addTrack(t){submissions.push(t); return {track:t, async replaceTrack(next){if(next)submissions.push(next);this.track=next;}};}
      addTransceiver(){return {sender:{replaceTrack:async next=>{if(next)submissions.push(next);}}};}
      async createOffer(){return {type:'offer',sdp:'a=fingerprint:sha-256 synthetic\\r\\na=candidate:1\\r\\n'};}
      async setLocalDescription(value){this.localDescription=value;this.iceGatheringState='complete';}
      close(){}
    }
    const window={VellivexMedia:fixtureMedia,RTCPeerConnection:Peer,addEventListener(){},
      MessengerCall:{ready(){},send(){},status(){},cameraUnavailable(){},failure(reason){failed.push(reason);}},
      async VellivexVoiceChain(input,voice){
        assert.equal(voice,'Deep');assert.equal(input,mic);assert.equal(input.enabled,false);
        if(fault==='delayed-voice')await new Promise(resolve=>{release=resolve;});
        return {track:fault==='original-mic'?mic:safeMic,mute(value){safeMic.enabled=!value;},close(){safeMic.stop();}};
      },
      VellivexCameraMask(input,rear,onError){
        assert.equal(input,camera);
        if(fault==='failed-camera')onError();
        return {track:fault==='original-camera'?camera:safeCamera,close(){camera.stop();safeCamera.stop();}};
      }
    };
    const navigator={mediaDevices:{async getUserMedia(){captures++; return stream;}}};
    vm.runInNewContext(script,{window,navigator,RTCPeerConnection:Peer,document:{getElementById:()=>({})},setTimeout,clearTimeout});
    const tick=()=>new Promise(resolve=>setImmediate(resolve));
    try {
      window.callStart(true,true,false,null,false,true,false,false,false,null,'Deep',fault==='bad-mask'?'true':true);
      await tick();
      assert.equal(captures,0);
      window.callReceive({type:'accept'});
      await tick();
      if(fault==='delayed-voice'){
        assert.deepEqual(submissions,[]);
        window.callStop();
        release();
        await tick();
        assert.equal(safeMic.readyState,'ended');
      }
      assert.ok(submissions.every(t=>t===safeMic||t===safeCamera));
      if(fault==='none'){
        assert.equal(submissions.length,2);
        assert.ok(submissions.includes(safeMic)&&submissions.includes(safeCamera));
        assert.equal(mic.enabled,false);
        assert.deepEqual(failed,[]);
      }else if(['original-camera','failed-camera'].includes(fault)){
        assert.deepEqual(submissions,[safeMic]);
        assert.equal(camera.readyState,'ended');
      }else {
        assert.deepEqual(submissions,[]);
        if(fault!=='delayed-voice')assert.equal(failed.length,1);
      }
    }finally{window.callStop();}
  });
}

function sleepingEndpoint() {
  const captures=[], sent=[], failures=[], published=[], listeners={};
  let allowed=true, pending, created=0;
  const createTrack=kind=>({kind,enabled:true,readyState:'live',stop(){this.readyState='ended';}});
  const audio=createTrack('audio'), camera=createTrack('video');
  const makeStream=tracks=>({
    getTracks:()=>[...tracks],getVideoTracks:()=>tracks.filter(t=>t.kind==='video'),
    getAudioTracks:()=>tracks.filter(t=>t.kind==='audio'),addTrack:t=>tracks.push(t),
    removeTrack:t=>{const i=tracks.indexOf(t);if(i>=0)tracks.splice(i,1);},
  });
  const sdp='a=fingerprint:sha-256 synthetic\r\na=candidate:1\r\n';
  const slot={mid:'1',direction:'recvonly',receiver:{track:{kind:'video'}},
    sender:{track:null,async replaceTrack(t){this.track=t;}}};
  class Peer {
    constructor(){created++;}
    addTrack(t){published.push(t.kind);return t.kind==='video'?slot.sender:{};}
    addTransceiver(kind, options){
      assert.equal(kind,'video');assert.equal(options.direction,'sendrecv');
      slot.direction=options.direction;
      return slot;
    }
    getTransceivers(){return [slot];}
    async createOffer(){return {type:'offer',sdp};}
    async createAnswer(){return {type:'answer',sdp};}
    async setRemoteDescription(){}
    async setLocalDescription(d){this.localDescription=d;this.iceGatheringState='complete';}
    close(){}
  }
  const document={hidden:false,addEventListener:(name,callback)=>{listeners[name]=callback;},getElementById:()=>({})};
  const window={VellivexMedia:fixtureMedia,RTCPeerConnection:Peer,addEventListener(){},MessengerCall:{
    ready(){},status(){},send:value=>sent.push(JSON.parse(value)),failure:reason=>failures.push(reason),
    canCaptureCamera:()=>allowed,cameraUnavailable(){},
  }};
  const navigator={mediaDevices:{getUserMedia(request){
    captures.push([Boolean(request.audio),Boolean(request.video)]);
    if(!request.audio)return Promise.resolve(makeStream([createTrack('video')]));
    if(!request.video)return Promise.resolve(makeStream([audio]));
    return new Promise((resolve,reject)=>{pending=ok=>ok?resolve(makeStream([audio,camera])):reject(Error('denied'));});
  }}};
  vm.runInNewContext(script,{window,document,navigator,RTCPeerConnection:Peer,setTimeout,clearTimeout});
  return {window,captures,sent,failures,published,audio,camera,slot,created:()=>created,
    allow:value=>{allowed=value;},finish:value=>pending(value),hide:value=>{document.hidden=value;listeners.visibilitychange();},
    receive:caller=>window.callReceive(caller?{type:'accept'}:{type:'offer',sdp})};
}
const settle=()=>new Promise(resolve=>setImmediate(resolve));

for(const caller of [true,false]) for(const pause of ['before setup','while ringing','hidden before permission']) {
  test((caller?'caller':'callee')+' keeps voice and reserves a paused camera '+pause,async()=>{
    const p=sleepingEndpoint();
    try {
      if(pause==='before setup')p.window.callCamera(false);
      p.window.callStart(caller,true,false);
      if(pause==='while ringing')p.window.callCamera(false);
      if(pause==='hidden before permission')p.hide(true);
      assert.equal(p.created(),0);assert.deepEqual(p.captures,[]);
      p.receive(caller);await settle();
      assert.deepEqual(p.failures,[]);
      assert.equal(p.sent.at(-1)?.type,caller?'offer':'answer');
      assert.deepEqual(p.captures,[[true,false]]);
      assert.deepEqual(p.published,['audio']);
      assert.equal(p.slot.direction,'sendrecv');
      assert.equal(p.slot.sender.track,null);
      p.hide(false);await settle();
      assert.equal(p.captures.length,1);
      p.window.callMute(true);
      p.window.callCamera(true);await settle();
      assert.equal(p.slot.sender.track?.kind,'video');
      assert.equal(p.audio.enabled,false);
      const resumed=p.slot.sender.track;
      p.hide(true);
      assert.equal(resumed.readyState,'ended');
      assert.equal(p.slot.sender.track,null);
      p.window.callCamera(true);await settle();
      assert.equal(p.captures.length,2);
      assert.equal(p.audio.readyState,'live');
    } finally {p.window.callStop();}
  });
}

for(const transition of ['native grant lost','pause delivered','combined permission revoked','ended','ordinary denial']) {
  test('initial video acquisition race: '+transition,async()=>{
    const p=sleepingEndpoint();
    try {
      p.window.callStart(true,true,false);
      p.receive(true);await settle();
      assert.deepEqual(p.captures,[[true,true]]);
      if(transition==='native grant lost')p.allow(false);
      if(transition==='pause delivered'||transition==='combined permission revoked')p.window.callCamera(false);
      if(transition==='ended')p.window.callStop();
      p.finish(!['ordinary denial','combined permission revoked'].includes(transition));await settle();
      if(transition==='ended'){
        assert.equal(p.audio.readyState,'ended');assert.equal(p.camera.readyState,'ended');
        assert.deepEqual(p.sent,[]);assert.equal(p.created(),0);
      } else if(transition==='ordinary denial') {
        assert.deepEqual(p.failures,['media']);assert.equal(p.captures.length,1);assert.equal(p.created(),0);
      } else {
        assert.deepEqual(p.failures,[]);assert.deepEqual(p.published,['audio']);
        assert.equal(p.audio.readyState,'live');assert.equal(p.slot.sender.track,null);
        if(transition==='combined permission revoked')assert.deepEqual(p.captures,[[true,true],[true,false]]);
        else assert.equal(p.camera.readyState,'ended');
        p.allow(true);await settle();
        assert.equal(p.slot.sender.track,null);
        assert.equal(p.sent[0].type,'offer');
      }
    } finally {p.window.callStop();}
  });
}

// A deterministic clock simulates unavailable and late Wi-Fi routes without
// contacting a resolver, a discovery provider or the authenticated service.
function routeEndpoint({empty=0, relay=false, validRelay=false, channel, voiceAnswer=false, generation}={}) {
  if (relay && !channel) channel={label:'vellivex-call-events-v1',readyState:'connecting'};
  const peers=[], sent=[], failures=[], captures=[], statuses=[], listeners={}, configurations=[];
  const activities=[],routes=[],playback=[],heard=[];
  const players = Object.fromEntries(['local','remote','picture'].map(name=>[name,{
    paused:true,starts:0,async play(){this.starts++;this.paused=false;},
  }]));
  let now=0;
  const timers=new Map();
  const incoming={kind:'audio',readyState:'live',muted:false};
  class MediaStream {
    constructor(tracks){this.tracks=tracks;}
    getAudioTracks(){return this.tracks.filter(track=>track.kind==='audio');}
  }
  const sdp='a=fingerprint:sha-256 synthetic\r\n'+(generation?'a=ice-ufrag:'+generation+'\r\n':'');
  const host=validRelay?'a=candidate:1 1 udp 1 192.0.2.1 42000 typ relay raddr 0.0.0.0 rport 0\r\n':
    'a=candidate:1 1 udp 1 local-test.local 42000 typ host\r\n';
  const audio={kind:'audio',enabled:true,stop(){this.enabled=false;}};
  const stream={getTracks:()=>[audio], getAudioTracks:()=>[audio], getVideoTracks:()=>[]};
  class Peer {
    constructor(config){this.setConfiguration(config);this.events=new Map();this.offers=[];peers.push(this);}
    setConfiguration(config){this.config=config;configurations.push(config);}
    createDataChannel(label){assert.equal(label,channel.label);return channel;}
    addEventListener(name,fn){this.events.set(name,fn);}
    removeEventListener(name){this.events.delete(name);}
    getConfiguration(){return this.config;}
    async setRemoteDescription(d){this.remoteDescription=d;}
    getTransceivers(){return [{receiver:{track:{kind:'video'}},mid:'1'}];}
    packets=0;
    async getStats(){return new Map([['audio',{type:'inbound-rtp',kind:'audio',packetsReceived:this.packets}]]);}
    receive(count=1){
      this.packets=count;
      this.iceConnectionState='connected';
      this.connectionState='connected';
      this.ontrack({track:incoming});
      this.onconnectionstatechange();
    }
    async createOffer(options){this.offers.push(options);return {type:'offer',sdp};}
    async createAnswer(){return {type:'answer',sdp};}
    async setLocalDescription(d){
      this.iceGatheringState='complete';
      this.localDescription={type:d.type,sdp:sdp+(empty-->0?'':host)};
    }
    addTrack(){}
    close(){this.closed=true;}
    lateCandidate(){this.localDescription.sdp+=host;this.events.get('icecandidate')?.();}
    fail(){this.iceConnectionState='failed';this.oniceconnectionstatechange();}
  }
  const window={VellivexMedia:fixtureMedia,RTCPeerConnection:Peer,addEventListener(key,fn){listeners[key]=fn;},MessengerCall:{
    ready(){},status:v=>statuses.push(v),failure:r=>failures.push(r),send:s=>sent.push(JSON.parse(s)),
    callActivity:(seat,value)=>activities.push([seat,value]),
    routeHint:value=>routes.push(value),relayAudio:tcp=>heard.push(tcp),
    playbackPaused:value=>playback.push(value),
  }};
  const navigator={mediaDevices:{async getUserMedia(options){captures.push(options);return stream;}}};
  const setTimer=(fn,ms)=>{timers.set(fn,ms);return fn;};
  const context=vm.createContext({window,navigator,MediaStream,document:{getElementById:id=>players[id]},
    RTCPeerConnection:Peer,setTimeout:setTimer,clearTimeout:id=>timers.delete(id),performance:{now:()=>now}});
  if(channel) vm.runInContext(controls,context);
  vm.runInContext(script,context);
  async function start(caller,preferTcp=false){
    const server=typeof relay==='object'?relay:relay?{urls:'turn:example.test'}:null;
    window.callStart(caller,voiceAnswer,false,server,Boolean(relay),!voiceAnswer,voiceAnswer,preferTcp);
    window.callReceive(caller?{type:'accept'}:{type:'offer',sdp:sdp+host});
    await settle();
  }
  async function tick(ms){
    const callback=[...timers.keys()].find(fn=>timers.get(fn)===ms);
    assert.ok(callback,'expected active timer for '+ms+' ms');
    timers.delete(callback);callback();await settle();
  }
  return {window,start,tick,sent,captures,peers,configurations,failures,statuses,timers,audio,routes,sdp:sdp+host,
    incoming,navigator,listeners,activities,playback,players,heard,elapse:ms=>{now+=ms;}};
}

test('a late Wi-Fi candidate survives an early gathering-complete event and stop cancels gathering',async()=>{
  const p=routeEndpoint({empty:1});
  await p.start(true);
  assert.deepEqual(p.sent,[]);
  p.peers[0].lateCandidate();await settle();
  assert.equal(p.sent.length,1);
  assert.equal(p.sent[0].sdp,p.sdp);
  assert.equal(p.peers[0].events.size,0);
  p.window.callStop();
  assert.equal(p.timers.size,0);
  const cancelled=routeEndpoint({empty:1});
  await cancelled.start(true);
  cancelled.window.callStop();await settle();
  assert.equal(cancelled.peers[0].events.size,0);
  assert.equal(cancelled.timers.size,0);
  assert.equal(cancelled.sent.length,0);
  assert.equal(cancelled.captures.length,1);
});

for(const caller of [true,false]) test((caller?'caller':'recipient')+' regathers an empty LAN route without new consent or capture',async()=>{
  const p=routeEndpoint({empty:1});
  await p.start(caller);
  p.window.callMute(true);
  await p.tick(5000);
  assert.equal(p.captures.length,1);
  assert.equal(p.audio.enabled,false);
  assert.equal(p.peers.length,caller?1:2);
  assert.equal(p.peers.every(peer=>peer.config.iceServers.length===0),true);
  if (caller) assert.equal(p.peers[0].offers[1].iceRestart,true);
  else assert.equal(p.peers[0].closed,true);
  assert.deepEqual(p.sent.map(event=>event.type),caller?['offer']:['accept','answer']);
  assert.equal(p.sent.at(-1).sdp,p.sdp);
  assert.deepEqual(p.failures,[]);
  p.window.callStop();
});

test('a failed second route stays within the authenticated budget, never reenables the microphone',async()=>{
  const p=routeEndpoint();
  await p.start(true);
  p.window.callMute(true);
  p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});
  await settle();
  p.peers[0].fail();p.peers[0].fail();await settle();
  assert.equal(p.sent.length,2);
  assert.equal(p.sent[1].restart,true);
  assert.equal(p.peers[0].offers[1].iceRestart,true);
  assert.equal(p.audio.enabled,false);
  assert.equal(p.captures.length,1);
  p.window.callReceive({type:'answer',sdp:p.sdp,restart:true});
  await settle();
  p.peers[0].fail();await settle();
  assert.deepEqual(p.failures,['network']);
  assert.equal(p.sent.length,2);
  assert.equal(p.timers.size,0);
});

test('a silent older peer and a replayed restart never renegotiate a second time',async()=>{
  const old=routeEndpoint();
  await old.start(true);
  old.window.callReceive({type:'answer',sdp:old.sdp});
  await settle();old.peers[0].fail();await settle();
  assert.deepEqual(old.failures,['network']);
  assert.equal(old.sent.length,1);
  const p=routeEndpoint();
  await p.start(false);
  assert.equal(p.sent[1].allowRestart,true);
  const event={type:'offer',sdp:p.sdp,restart:true};
  p.window.callReceive(event);await settle();
  assert.equal(p.sent[2].restart,true);
  p.window.callReceive(event);await settle();
  assert.equal(p.sent.length,3);
  assert.deepEqual(p.failures,['negotiation']);
  assert.equal(p.captures.length,1);
});

test('missing routes have a bounded failure and relay-only never sends a direct candidate on retry',async()=>{
  for (const relay of [true,false]) {
    const p=routeEndpoint({empty:2,relay});
    await p.start(true);await p.tick(5000);await p.tick(5000);
    assert.deepEqual(p.sent,[]);
    assert.deepEqual(p.failures,[relay?'route':'network']);
    assert.equal(p.timers.size,0);
    assert.equal(p.captures.length,1);
  }
  const p=routeEndpoint({empty:1,relay:true});
  await p.start(false);
  await p.tick(5000);
  assert.deepEqual(p.sent,[{type:'accept'}]);
  assert.ok(p.peers.every(peer=>peer.config.iceTransportPolicy==='relay'));
  assert.deepEqual(p.failures,['route']);
});

test('a proven direct ICE pair survives a late WebView address list, while a relay still needs validated candidates',async()=>{
  for(const relay of [false,true]) {
    const p=routeEndpoint({empty:2,relay});
    await p.start(false);
    p.peers[0].iceConnectionState='connected';
    p.peers[0].oniceconnectionstatechange();
    assert.ok(!p.statuses.includes('connected'),'ICE alone is not two-way media');
    await p.tick(5000);
    if (relay) {
      await p.tick(5000);
      assert.deepEqual(p.failures,['route']);
      assert.deepEqual(p.sent,[{type:'accept'}]);
    } else {
      assert.equal(p.peers.length,1);
      assert.equal(p.sent[1].type,'answer');
      assert.equal(p.sent[1].allowRestart,true);
      assert.deepEqual(p.failures,[]);
    }
    p.window.callStop();
    assert.equal(p.timers.size,0);
  }
});

async function establishedRoute(caller=true, allowRestart=true, channel, relay=false) {
  const p=routeEndpoint({channel,relay,validRelay:Boolean(relay)});
  await p.start(caller);
  if(caller) p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart});
  await settle();
  const peer=p.peers[0];
  peer.receive(0);
  await settle();
  assert.equal(p.statuses.includes('connected'),false,'Do not count an empty RTP receiver as answered media');
  peer.packets=12;
  await p.tick(300);
  assert.equal(p.statuses.at(-1),'connected');
  assert.equal(p.timers.size,0);
  return {...p,peer};
}

test('the new answering transport can establish a pair before its own candidate appears',async()=>{
  for(const relay of [false,true]){
    const p=routeEndpoint({empty:2,relay});
    await p.start(false);
    await p.tick(5000);
    assert.equal(p.peers.length,2);
    assert.equal(p.peers[0].closed,true);
    p.peers[1].iceConnectionState='connected';
    p.peers[1].oniceconnectionstatechange();
    await p.tick(5000);
    assert.equal(p.captures.length,1);
    assert.deepEqual(p.sent.map(s=>s.type),relay?['accept']:['accept','answer']);
    assert.deepEqual(p.failures,relay?['route']:[]);
    assert.ok(!p.statuses.includes('connected'));
    p.window.callStop();
    assert.equal(p.timers.size,0);
  }
});

test('a completed old ICE generation cannot supply the replacement offer',async()=>{
  for(const late of [true,false]){
    const p=routeEndpoint();
    await p.start(true);
    p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});
    await settle();
    const peer=p.peers[0];
    const fresh={type:'offer',sdp:p.sdp+'a=ice-ufrag:fresh\r\n'};
    peer.createOffer=async()=>fresh;
    peer.setLocalDescription=async()=>{
      peer.localDescription={type:'offer',sdp:p.sdp+'a=ice-ufrag:previous\r\n'};
    };
    await p.tick(6500);
    assert.equal(p.sent.length,1);
    if(late){
      peer.localDescription=fresh;
      peer.events.get('icegatheringstatechange')();await settle();
      assert.equal(p.sent.length,2);
      assert.equal(p.sent[1].sdp,fresh.sdp);
      assert.equal(p.sent[1].restart,true);
      assert.deepEqual(p.failures,[]);
    }else{
      await p.tick(5000);
      assert.equal(p.sent.length,1);
      assert.deepEqual(p.failures,['negotiation']);
    }
    p.window.callStop();
    assert.equal(p.timers.size,0);
  }
});

test('local-only setup and an audio wait are distinct, private and never claim media success',async()=>{
  for(const caller of [true,false]){
    const p=routeEndpoint();
    await p.start(caller);
    if(caller){
      assert.deepEqual(p.routes,[]);
      p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});
      await settle();
    }
    assert.deepEqual(p.routes,['local']);
    const peer=p.peers[0];
    peer.connectionState='connecting';
    peer.iceConnectionState='completed';
    peer.oniceconnectionstatechange();
    assert.deepEqual(p.routes,['local']);
    peer.receive(0);await settle();
    assert.deepEqual(p.routes,['local','audio']);
    assert.ok(!p.statuses.includes('connected'));
    peer.packets++;
    await p.tick(300);
    assert.equal(p.statuses.at(-1),'connected');
    p.window.callStop();
    assert.equal(p.timers.size,0);
  }
});

test('relay-only startup recovers delayed WebView events with one negotiated live receiver on either phone',async()=>{
  for(const caller of [true,false]){
    const p=routeEndpoint({relay:true,validRelay:true});
    await p.start(caller);
    if(caller) p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});
    await settle();
    const peer=p.peers[0];
    assert.equal(peer.config.iceTransportPolicy,'relay');
    assert.equal(peer.config.iceServers.length,1);
    assert.equal(peer.config.iceServers[0].urls,'turn:example.test');
    assert.deepEqual(p.routes,['relay']);
    const deadline=[...p.timers].find(([,ms])=>ms===35000)[0];
    peer.connectionState='connected';
    peer.iceConnectionState='completed';
    peer.packets=1;
    const slot={mid:'0',receiver:{track:p.incoming},currentDirection:'sendonly'};
    peer.getTransceivers=()=>[slot];
    await p.window.callCheckAudio();
    assert.deepEqual(p.routes,['relay','audio']);
    assert.equal(p.players.remote.starts,0);
    slot.currentDirection='recvonly';
    p.incoming.muted=true;
    await p.window.callCheckAudio();
    assert.equal(p.players.remote.starts,1);
    assert.ok(!p.statuses.includes('connected'));
    assert.equal(p.timers.get(deadline),35000);
    p.incoming.muted=false;
    peer.packets=0;
    await p.window.callCheckAudio();
    await settle();
    assert.ok(!p.statuses.includes('connected'));
    peer.packets=2;
    await p.tick(300);
    assert.equal(p.statuses.at(-1),'connected');
    peer.ontrack({track:p.incoming,receiver:slot.receiver});
    assert.equal(p.players.remote.starts,1,'late track delivery must not restart playback');
    assert.equal(p.timers.size,0);
    assert.equal(p.captures.length,1);
    assert.deepEqual(p.sent.map(e=>e.type),caller?['offer']:['accept','answer']);
    assert.deepEqual(p.failures,[]);
    p.window.callStop();
    await p.window.callCheckAudio();
    assert.equal(p.players.remote.srcObject,null);
  }
});

const udp='turn:example.test:3478?transport=udp';
const tcp='turn:example.test:3478?transport=tcp';
const mixedRelay=Object.freeze({urls:Object.freeze([udp,tcp]),username:'temporary-fixture',credential:'synthetic-only'});

function assertRelayAttempts(p, expected) {
  assert.deepEqual(p.configurations.map(cfg=>{
    assert.equal(cfg.iceTransportPolicy,'relay');
    assert.equal(cfg.iceServers.length,1);
    const paths = Array.from(cfg.iceServers[0].urls);
    assert.ok(paths.length===1 || paths.length===2);
    assert.equal(cfg.iceServers[0].username,mixedRelay.username);
    assert.equal(cfg.iceServers[0].credential,mixedRelay.credential);
    return paths.length===1 ? paths[0] : paths;
  }),expected);
  assert.equal(p.captures.length,1);
  assert.ok(p.sent.every(event=>!event.sdp || event.sdp.includes(' typ relay ')));
  assert.ok(!JSON.stringify(p.sent).includes('synthetic-only'));
}

async function relayPair(preferTcp=false) {
  const pair=[true,false].map(()=>routeEndpoint({relay:mixedRelay,validRelay:true}));
  const [a,b]=pair;
  await a.start(true,preferTcp);
  b.window.callStart(false,false,false,mixedRelay,true,true,false,preferTcp);
  b.window.callReceive(a.sent[0]);await settle();
  a.window.callReceive(b.sent[1]);await settle();
  for(const p of pair){
    assertRelayAttempts(p,[preferTcp===true?tcp:udp]);
    p.peer=p.peers[0];
    p.deadline=[...p.timers].find(([,ms])=>ms===35000)[0];
    p.window.callMute(true);
  }
  return pair;
}

test('only actual incoming packets can remember a paired relay, not a connection or zero counters',async()=>{
  for(const hint of [false,true,'true']){
    const pair=await relayPair(hint);
    for(const p of pair){
      p.peer.receive(0);await settle();
      assert.deepEqual(p.heard,[]);
      p.peer.packets=4;await p.tick(300);
      assert.deepEqual(p.heard,[hint===true]);
      assert.equal(p.statuses.at(-1),'connected');
      assertRelayAttempts(p,[hint===true?tcp:udp]);
      p.window.callStop();
    }
  }
});

test('a remembered TCP route can recover once over the same relay using UDP',async()=>{
  const [a,b]=await relayPair(true);
  for (const p of [a,b]) p.peer.receive(0);
  await settle();
  await a.tick(6500);
  b.window.callReceive(a.sent[1]);await settle();
  a.window.callReceive(b.sent[2]);await settle();
  for(const p of [a,b]){
    assertRelayAttempts(p,[tcp,udp]);
    assert.equal(p.timers.get(p.deadline),35000);
    assert.deepEqual(p.heard,[]);
    p.peers[1].receive(7);await settle();
    assert.equal(p.statuses.at(-1),'connected');
    assert.deepEqual(p.heard,[false]);
    assert.equal(p.captures.length,1);
    assert.equal(p.audio.enabled,false);
    p.window.callStop();
  }
});

test('unpaired UDP retries both relay paths while paired silent UDP retries only TCP',async()=>{
  for (const fault of ['failed pair','zero packets','late route']){
    const [a,b]=await relayPair();
    if(fault==='failed pair'){a.peer.fail();await settle();}
    else{
      if(fault==='zero packets')for(const p of [a,b])p.peer.receive(0);
      await settle();
      await a.tick(6500);
    }
    assert.equal(a.sent[1].restart,true);
    b.window.callReceive(a.sent[1]);await settle();
    assert.equal(b.sent[2].restart,true);
    a.window.callReceive(b.sent[2]);await settle();
    for(const p of [a,b]){
      assertRelayAttempts(p,[udp,fault==='zero packets'?tcp:[tcp,udp]]);
      assert.equal(p.peers.length,2);
      assert.equal(p.peer.closed,true);
      p.peer=p.peers[1];
      assert.equal(p.timers.get(p.deadline),35000);
      assert.equal(p.audio.enabled,false);
      assert.ok(!p.statuses.includes('connected'));
      p.peer.receive(5);await settle();
      assert.equal(p.statuses.at(-1),'connected');
      assert.deepEqual(p.heard,fault==='zero packets'?[true]:[]);
      assert.equal(p.players.remote.starts,fault==='zero packets'?2:1);
      assert.equal(p.players.remote.srcObject.getAudioTracks().length,1);
      assert.equal(p.timers.size,0);
      p.peer.fail();await settle();
      assertRelayAttempts(p,[udp,fault==='zero packets'?tcp:[tcp,udp]]);
      assert.deepEqual([...p.timers.values()],[25000]);
      p.window.callStop();
    }
    assert.deepEqual(a.sent.map(e=>e.type),['offer','offer']);
    assert.deepEqual(b.sent.map(e=>e.type),['accept','answer','answer']);
  }
});

test('a failed initial UDP pair cannot restart with a refused or downgraded TCP configuration',async()=>{
  for(const side of [0,1])for(const change of ['throws','downgrade']){
    const pair=await relayPair(),[a,b]=pair,failed=pair[side];
    Object.getPrototypeOf(failed.peer).setConfiguration=function(config){
      if(change==='throws')throw Error('unsupported');
      this.config={...config,iceTransportPolicy:'all'};
    };
    a.peer.fail();await settle();
    if(side===1){b.window.callReceive(a.sent[1]);await settle();}
    assert.deepEqual(failed.failures,['route']);
    assert.equal(failed.sent.filter(x=>x.restart).length,0);
    assert.equal(failed.captures.length,1);
    assert.equal(failed.timers.size,0);
    a.window.callStop();b.window.callStop();
  }
});

test('a TCP fallback already used for allocation cannot rotate back to UDP on retry',async()=>{
  for(const caller of [true,false]){
    const p=routeEndpoint({relay:mixedRelay,validRelay:true,empty:1});
    await p.start(caller);await p.tick(5000);
    if(caller){
      p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});await settle();
      await p.tick(6500);
    }else{p.window.callReceive({type:'offer',sdp:p.sdp,restart:true});await settle();}
    assertRelayAttempts(p,[udp,tcp]);
    assert.equal(p.sent.filter(x=>x.restart).length,1);
    p.window.callStop();
    assert.equal(p.timers.size,0);
  }
});

test('a single relay allocation path is kept on success and a blocked UDP path gets one TCP attempt',async()=>{
  for(const caller of [false,true])for(const empty of [0,1,2]){
    const p=routeEndpoint({relay:mixedRelay,validRelay:true,empty});
    await p.start(caller);
    assert.equal(p.configurations.length,1);
    assert.equal(p.configurations[0].iceServers[0].urls[0],udp);
    p.window.callMute(true);
    for(let i=0;i<empty;i++)await p.tick(5000);
    assert.equal(p.configurations.length,empty===0?1:2);
    for(const [i,cfg] of p.configurations.entries()){
      assert.equal(cfg.iceTransportPolicy,'relay');
      assert.equal(cfg.iceServers.length,1);
      assert.equal(cfg.iceServers[0].urls.length,1);
      assert.equal(cfg.iceServers[0].urls[0],i===0?udp:tcp);
      assert.equal(cfg.iceServers[0].username,mixedRelay.username);
      assert.equal(cfg.iceServers[0].credential,mixedRelay.credential);
    }
    assert.deepEqual(p.failures,empty===2?['route']:[]);
    assert.equal(p.captures.length,1);
    assert.equal(p.audio.enabled,false);
    assert.equal(p.sent.filter(event=>event.sdp).length,empty===2?0:1);
    assert.ok(!JSON.stringify(p.sent).includes('synthetic-only'));
    if(empty!==2){
      if(caller)p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});
      await settle();
      p.peers.at(-1).receive(1);await settle();
      assert.equal(p.statuses.at(-1),'connected');
      assert.equal(p.players.remote.starts,1);
    }
    p.window.callStop();
    assert.equal(p.timers.size,0);
  }
});

test('only a final empty relay gather with a quota error yields a private busy hint',async()=>{
  for(const caller of [true,false])for(const state of ['initial only','different failure','last','success']){
    const p=routeEndpoint({relay:mixedRelay,validRelay:true,empty:state==='success'?1:2});
    await p.start(caller);
    const error={errorCode:486,url:'turn:synthetic.invalid',address:'192.0.2.5'};
    p.peers[0].onicecandidateerror(error);
    assert.deepEqual(p.routes,[]);
    await p.tick(5000);
    if(state==='success'){
      assert.ok(!p.routes.includes('busy'));
      assert.deepEqual(p.failures,[]);
    }else{
      if(state==='last')p.peers.at(-1).onicecandidateerror(error);
      if(state==='different failure')p.peers.at(-1).onicecandidateerror({...error,errorCode:701});
      if(!caller && state==='initial only')p.peers[0].onicecandidateerror(error);
      await p.tick(5000);
      assert.deepEqual(p.routes,state==='last'?['busy']:[]);
      assert.deepEqual(p.failures,['route']);
      assert.equal(p.sent.filter(e=>e.sdp).length,0);
    }
    p.window.callStop();
  }
});

test('a failed TCP switch cannot publish non-relay routes or initiate a third attempt',async()=>{
  for(const change of ['throws','downgrade']){
    const p=routeEndpoint({relay:mixedRelay,validRelay:true,empty:1});
    await p.start(true);
    const peer=p.peers[0];
    peer.setConfiguration=()=>{
      if(change==='throws')throw Error('unsupported');
      peer.config.iceTransportPolicy='all';
    };
    await p.tick(5000);
    assert.deepEqual(p.failures,['route']);
    assert.deepEqual(p.sent,[]);
    assert.equal(p.timers.size,0);
    assert.equal(p.captures.length,1);
  }
});

test('relay staging preserves different hosts, TLS and single-transport options as supplied',async()=>{
  for(const urls of [[tcp],[udp,tcp.replace('example.test','other.test')],
    [udp,tcp.replace('turn:','turns:')],[udp,tcp,'turns:example.test:5349?transport=tcp']]){
    const relay={...mixedRelay,urls};
    const p=routeEndpoint({relay,validRelay:true});
    await p.start(true);
    p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});await settle();
    await p.tick(6500);
    assert.equal(p.sent[1].restart,true);
    assert.equal(p.configurations.length,1);
    assert.equal(p.configurations[0].iceServers[0],relay);
    assert.equal(p.configurations[0].iceTransportPolicy,'relay');
    p.window.callStop();
  }
});

test('direct consent never opts in to relay-only staging',async()=>{
  const p=routeEndpoint();
  p.window.callStart(true,false,true,mixedRelay,false);
  p.window.callReceive({type:'accept'});
  await settle();
  assert.equal(p.configurations.length,1);
  const cfg=p.configurations[0];
  assert.equal(cfg.iceTransportPolicy,'all');
  assert.equal(cfg.iceServers.length,2);
  assert.equal(cfg.iceServers[1],mixedRelay);
  assert.equal(p.peers[0].onicecandidateerror,undefined);
  p.window.callStop();
});

test('relay regather discards delayed callbacks from the unpublished answering transport',async()=>{
  const p=routeEndpoint({relay:true,validRelay:true,empty:1});
  await p.start(false);
  const old=p.peers[0], sound=p.players.remote, play=sound.play;
  let reject;
  sound.play=()=>new Promise((_,fail)=>{reject=fail;});
  old.receive(1);
  assert.ok(sound.srcObject);
  sound.play=play;
  await p.tick(5000);
  assert.equal(old.closed,true);
  assert.equal(sound.srcObject,null);
  assert.equal(p.peers.length,2);
  assert.ok(p.peers.every(peer=>peer.config.iceTransportPolicy==='relay'));
  p.peers[1].receive(1);await settle();
  const actual=sound.srcObject;
  old.receive(4);
  reject({name:'NotAllowedError'});await settle();
  assert.equal(sound.srcObject,actual);
  assert.equal(sound.starts,1);
  assert.deepEqual(p.playback,[]);
  assert.equal(p.statuses.at(-1),'connected');
  assert.equal(p.captures.length,1);
  assert.deepEqual(p.sent.map(e=>e.type),['accept','answer']);
  assert.match(p.sent[1].sdp,/ typ relay /);
  assert.equal(p.timers.size,0);
  p.window.callStop();
});

test('the sole relay restart ignores delayed pre-restart stats and requires current incoming media',async()=>{
  const p=routeEndpoint({relay:true,validRelay:true});
  await p.start(true);
  p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});await settle();
  const peer=p.peers[0], stats=peer.getStats;
  let resolve;
  peer.getStats=()=>new Promise(done=>{resolve=done;});
  peer.receive(0);await settle();
  await p.tick(6500);
  assert.equal(p.sent[1].restart,true);
  assert.match(p.sent[1].sdp,/ typ relay /);
  assert.equal(peer.config.iceTransportPolicy,'relay');
  peer.getStats=stats;
  p.window.callReceive({type:'answer',sdp:p.sdp,restart:true});await settle();
  resolve(new Map([['late',{type:'inbound-rtp',kind:'audio',packetsReceived:10}]]));
  await settle();
  assert.ok(!p.statuses.includes('connected'));
  assert.equal(p.players.remote.starts,1);
  peer.packets=2;
  await p.tick(300);
  assert.equal(p.statuses.at(-1),'connected');
  assert.deepEqual(p.sent.map(e=>e.type),['offer','offer']);
  assert.equal(p.timers.size,0);
  p.window.callStop();
});

test('relay-only distinguishes unavailable counters from a missing route without lowering the audio gate',async()=>{
  const p=routeEndpoint({relay:true,validRelay:true});
  await p.start(false);
  const peer=p.peers[0];
  peer.getStats=async()=>new Map();
  peer.receive(4);
  await settle();
  assert.deepEqual(p.routes,['relay','audio','stats']);
  assert.ok(!p.statuses.includes('connected'));
  peer.getStats=async()=>new Map([['a',{type:'inbound-rtp',kind:'audio',packetsReceived:0}]]);
  await p.tick(300);
  assert.equal(p.routes.at(-1),'audio');
  assert.ok(!p.statuses.includes('connected'));
  await p.tick(35000);
  assert.deepEqual(p.failures,['route']);
  assert.equal(p.timers.size,0);
});

test('remote video first, camera replacement and paused pictures preserve exactly one audio output',async()=>{
  const p=routeEndpoint({voiceAnswer:true});
  await p.start(false);
  const peer=p.peers[0],{remote,picture}=p.players;
  const frame=()=>peer.ontrack({track:{kind:'video',readyState:'live'}});
  frame();
  assert.equal(picture.muted,true);
  assert.equal(picture.srcObject.getAudioTracks().length,0);
  assert.equal(remote.starts,0);
  peer.receive(1);await settle();
  const original=remote.srcObject;
  assert.equal(original.getAudioTracks()[0],p.incoming);
  assert.equal(p.statuses.at(-1),'connected');
  picture.paused=true;
  picture.play=async()=>{throw new Error('video output suspended');};
  frame();
  peer.ontrack({track:p.incoming});
  await settle();
  assert.equal(remote.starts,1);
  assert.equal(remote.srcObject,original);
  assert.equal(remote.srcObject.tracks.length,1);
  assert.equal(remote.paused,false);
  assert.deepEqual(p.playback,[]);
  assert.deepEqual(p.failures,[]);
  p.window.callStop();
  assert.equal(remote.srcObject,null);
  assert.equal(picture.srcObject,null);
});

test('either phone repairs a detached player or ended receiver only from its current negotiated audio slot',async()=>{
  for(const caller of [true,false])for(const fault of ['detached','ended','replaced']){
    const p=routeEndpoint({relay:mixedRelay,validRelay:true});
    await p.start(caller);
    if(caller)p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});
    await settle();
    p.window.callMute(true);
    const peer=p.peers[0],sound=p.players.remote;
    const old=fault==='detached'?p.incoming:{...p.incoming};
    const receiver={track:old};
    const slot={mid:'0',currentDirection:'sendrecv',receiver};
    peer.getTransceivers=()=>[slot];
    peer.ontrack({track:old,receiver});await settle();
    const before=sound.starts;
    if(fault==='detached')sound.srcObject=null;
    if(fault==='ended')old.readyState='ended';
    receiver.track=p.incoming;
    peer.iceConnectionState=peer.connectionState='connected';
    peer.packets=10;
    peer.onconnectionstatechange();await settle();
    assert.ok(!p.statuses.includes('connected'),fault);
    peer.packets++;
    await p.window.callCheckAudio();await settle();
    assert.equal(p.statuses.at(-1),'connected',fault);
    assert.equal(sound.srcObject.getAudioTracks().length,1);
    assert.equal(sound.srcObject.getAudioTracks()[0],p.incoming);
    assert.equal(sound.starts,before+1);
    peer.ontrack({track:p.incoming,receiver});await settle();
    assert.equal(sound.starts,before+1);
    assert.equal(p.audio.enabled,false);
    assert.equal(p.sent.some(e=>e.restart),false);
    assertRelayAttempts(p,[udp]);
    assert.equal(p.timers.size,0);
    p.window.callStop();
  }
});

test('repair rejects ambiguous or inactive slots and a deliberate pause survives reattachment',async()=>{
  const p=routeEndpoint({relay:mixedRelay,validRelay:true});
  await p.start(false);
  const peer=p.peers[0],sound=p.players.remote;
  const receiver={track:p.incoming};
  peer.ontrack({track:p.incoming,receiver});await settle();
  p.window.callMute(true);
  sound.paused=true;
  sound.onpause();
  sound.srcObject=null;
  peer.iceConnectionState=peer.connectionState='connected';
  peer.packets=3;
  const slot={mid:'0',currentDirection:'recvonly',receiver};
  for(const slots of [[{...slot,currentDirection:'sendonly'}],[{...slot,mid:null}],
    [slot,{...slot,mid:'1',receiver:{track:{...p.incoming}}}]]){
    peer.getTransceivers=()=>slots;
    await p.window.callCheckAudio();await settle();
    assert.equal(sound.srcObject,null);
    assert.ok(!p.statuses.includes('connected'));
  }
  peer.getTransceivers=()=>[slot];
  peer.packets=0;
  await p.window.callCheckAudio();await settle();
  assert.equal(sound.srcObject.getAudioTracks().length,1);
  assert.equal(sound.srcObject.getAudioTracks()[0],p.incoming);
  assert.equal(sound.autoplay,false);
  assert.equal(sound.starts,1);
  assert.ok(!p.statuses.includes('connected'));
  peer.packets++;
  await p.tick(300);
  assert.equal(p.statuses.at(-1),'connected');
  assert.deepEqual(p.playback,[true]);
  p.window.callResumeAudio();await settle();
  assert.equal(sound.starts,2);
  assert.deepEqual(p.playback,[true,false]);
  assert.equal(p.audio.enabled,false);
  assertRelayAttempts(p,[udp]);
  p.window.callStop();
});

test('a local audio resume after playback denial cannot unmute, recapture, publish signals or change routes',async()=>{
  const p=routeEndpoint();
  await p.start(false);
  p.window.callMute(true);
  const sound=p.players.remote, play=sound.play;
  let tries=0;
  sound.play=async()=>{tries++;throw {name:'NotAllowedError'};};
  p.peers[0].receive(1);await settle();
  assert.deepEqual(p.playback,[true]);
  assert.equal(tries,1);
  assert.equal(p.timers.size,0);
  const original=sound.srcObject;
  sound.play=play;
  p.window.callResumeAudio();
  await settle();
  p.window.callResumeAudio();
  await settle();
  assert.deepEqual(p.playback,[true,false]);
  assert.equal(sound.starts,1);
  assert.equal(sound.srcObject,original);
  assert.equal(p.audio.enabled,false);
  assert.equal(p.captures.length,1);
  assert.equal(p.peers.length,1);
  assert.equal(p.peers[0].config.iceServers.length,0);
  assert.deepEqual(p.sent.map(e=>e.type),['accept','answer']);
  assert.deepEqual(p.failures,[]);
  p.window.callStop();
});

test('a suspended initial play is retried locally once, never after closure',async()=>{
  for(const close of [false,true]){
    const p=routeEndpoint();
    await p.start(false);
    let tries=0;
    p.players.remote.play=async()=>{tries++;throw {name:'AbortError'};};
    p.peers[0].receive();await settle();
    assert.equal(tries,1);
    assert.deepEqual(p.playback,[]);
    if(!close){
      await p.tick(300);
      assert.equal(tries,2);
      assert.deepEqual(p.playback,[true]);
    }
    p.window.callStop();p.window.callResumeAudio();await settle();
    assert.equal(tries,close?1:2);
    assert.equal(p.timers.size,0);
    assert.deepEqual(p.failures,[]);
  }
});

test('an intentional pause is retained during a handoff and after hanging up',async()=>{
  const p=await establishedRoute();
  const sound=p.players.remote;
  sound.paused=true;
  sound.onpause();
  p.window.callNetworkChanged();await settle();
  await p.tick(1500);
  p.window.callResumeAudio();await settle();
  assert.equal(sound.starts,1);
  assert.deepEqual(p.playback,[true]);
  p.window.callStop();
  p.window.callResumeAudio();
  assert.equal(sound.starts,1);
  assert.equal(sound.onplaying,null);
  assert.equal(sound.onpause,null);
});

test('receiver-only Android stats must belong to the same track and prove inbound audio',async()=>{
  for(const state of ['valid','empty','video','wrong track','stale','zero','invalid','unavailable','no aggregate API']){
    const p=routeEndpoint();
    await p.start(false);
    const peer=p.peers[0];
    peer.iceConnectionState=peer.connectionState='connected';
    peer.getStats=state==='no aggregate API'?undefined:async()=>{throw Error('unavailable aggregate');};
    let release;
    const receiver={
      track:state==='wrong track'?{...p.incoming}:p.incoming,
      getStats:async()=>{
        if(state==='empty'||state==='no aggregate API')return new Map();
        if(state==='unavailable')throw Error('unavailable receiver');
        if(state==='stale')await new Promise(resolve=>{release=resolve;});
        return new Map([['in',{type:'inbound-rtp',kind:state==='video'?'video':'audio',
          packetsReceived:state==='zero'?0:state==='invalid'?Infinity:5}]]);
      }
    };
    peer.ontrack({track:p.incoming,receiver});await settle();
    if(state==='stale'){
      p.window.callStop();release();await settle();
    }
    assert.equal(p.statuses.includes('connected'),state==='valid',state);
    p.window.callStop();
    assert.equal(p.timers.size,0);
  }
});

test('real call setup reports only fixed local direction hints and keeps the audio gate closed',async()=>{
  for(const [state,expected] of [['outgoing','sent'],['no send','nosend'],['mic blocked','mic'],
    ['receiver muted','arrived'],['video only','audio'],['invalid','audio'],['user muted','audio']]){
    const p=routeEndpoint({relay:mixedRelay,validRelay:true});
    await p.start(false);
    const peer=p.peers[0];
    const outgoing={type:'outbound-rtp',kind:state==='video only'?'video':'audio',
      packetsSent:state==='outgoing'?42:state==='invalid'?NaN:0,trackIdentifier:'must-stay-local'};
    const incoming={type:'inbound-rtp',mediaType:'audio',packetsReceived:state==='receiver muted'?5:0};
    peer.getStats=async()=>new Map([['mic',outgoing],['in',incoming]]);
    p.audio.muted=state==='mic blocked'||state==='user muted';
    if(state==='user muted')p.window.callMute(true);
    p.incoming.muted=state!=='outgoing';
    peer.receive(0);
    await settle();
    await p.window.callCheckAudio();await settle();
    assert.equal(p.routes.at(-1),expected,state);
    assert.ok(!p.statuses.includes('connected'));
    assert.ok(!JSON.stringify([p.routes,p.sent,p.activities,p.statuses]).includes('must-stay-local'));
    assert.equal(p.audio.enabled,state!=='user muted');
    assertRelayAttempts(p,[udp]);
    assert.equal(p.sent.length,2);
    p.window.callStop();
    assert.equal(p.timers.size,0);
  }
});

test('a delayed setup timer can spend only the original caller retry after checking for new audio',async()=>{
  for(const state of ['missing pair','muted','zero','arrived']){
    const [a,b]=await relayPair();
    if(state!=='missing pair'){
      a.incoming.muted=state==='muted';
      a.peer.receive(0);
      await settle();
    }
    a.elapse(7000);
    if(state==='arrived')a.peer.packets=3;
    await a.window.callCheckAudio();await settle();
    await a.window.callCheckAudio();await settle();
    if(state==='arrived'){
      assert.equal(a.statuses.at(-1),'connected');
      assertRelayAttempts(a,[udp]);
      assert.equal(a.sent.length,1);
    }else{
      assert.equal(a.sent.length,2,state);
      assert.equal(a.sent[1].restart,true);
      assert.equal(a.timers.get(a.deadline),35000);
      assertRelayAttempts(a,[udp,state==='missing pair'?[tcp,udp]:tcp]);
    }
    assert.equal(a.audio.enabled,false);
    a.window.callStop();b.window.callStop();
    assert.equal(a.timers.size,0);
    assert.equal(b.timers.size,0);
  }
});

test('a sleeping WebView can miss a setup timer and still verify fresh audio on the next native check',async()=>{
  for(const caller of [true,false]){
    const p=routeEndpoint({relay:mixedRelay,validRelay:true});
    await p.start(caller);
    if(caller)p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});
    await settle();
    const peer=p.peers[0];
    p.window.callMute(true);
    peer.receive(0);await settle();
    const pending=[...p.timers].find(([,delay])=>delay===300)[0];
    assert.ok(!p.statuses.includes('connected'));
    peer.packets=3;
    p.elapse(4000);
    await p.window.callCheckAudio();await settle();
    assert.equal(p.statuses.at(-1),'connected');
    assert.equal(p.timers.has(pending),false);
    assert.equal(p.timers.size,0);
    assertRelayAttempts(p,[udp]);
    assert.equal(p.players.remote.starts,1);
    assert.equal(p.audio.enabled,false);
    assert.equal(p.sent.some(e=>e.restart),false);
    p.window.callStop();
  }
});

test('a hung aggregate read can use only the current audio receiver and never a late result',async()=>{
  for(const state of ['current','wrong track','zero','closed']){
    const p=routeEndpoint({relay:mixedRelay,validRelay:true});
    await p.start(true);
    p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});await settle();
    const peer=p.peers[0];
    peer.iceConnectionState=peer.connectionState='connected';
    let release,reads=0;
    const report=count=>new Map([['in',{type:'inbound-rtp',kind:'audio',packetsReceived:count}]]);
    peer.getStats=()=>new Promise(resolve=>{release=resolve;});
    const receiver={track:state==='wrong track'?{...p.incoming}:p.incoming,
      getStats:async()=>{reads++;return report(state==='zero'?0:3);}};
    peer.ontrack({track:p.incoming,receiver});await settle();
    const deadline=[...p.timers].find(([,delay])=>delay===35000)[0];
    if(state==='closed')p.window.callStop();
    else if(state==='wrong track')assert.equal(release,undefined,'reject mismatched receiver before reading');
    else await p.tick(1000);
    assert.equal(reads,['current','zero'].includes(state)?1:0);
    if(state!=='closed'&&state!=='current')assert.equal(p.timers.get(deadline),35000);
    release?.(report(99));await settle();
    assert.equal(p.statuses.includes('connected'),state==='current');
    assert.equal(p.sent.length,1);
    assertRelayAttempts(p,[udp]);
    p.window.callStop();
    assert.equal(p.timers.size,0);
  }
});

test('the matching receiver can prove first audio before the connection-wide report updates',async()=>{
  for(const state of ['current','other track','ended','video','no packets']){
    const p=routeEndpoint({relay:mixedRelay,validRelay:true});
    await p.start(true);
    p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});await settle();
    const peer=p.peers[0];
    peer.iceConnectionState=peer.connectionState='connected';
    if(state==='ended')p.incoming.readyState='ended';
    const receiver={track:state==='other track'?{...p.incoming}:p.incoming,
      getStats:async()=>new Map([['in',{type:'inbound-rtp',kind:state==='video'?'video':'audio',
        packetsReceived:state==='no packets'?0:5}]])};
    peer.ontrack({track:p.incoming,receiver});await settle();
    assert.equal(p.statuses.includes('connected'),state==='current',state);
    assertRelayAttempts(p,[udp]);
    assert.equal(p.sent.length,1);
    p.window.callStop();
  }
});

test('a frozen background sample cannot disable later native checks or confirm stale audio',async()=>{
  const p=await establishedRoute();
  const stats=p.peer.getStats;
  let release,reads=0;
  p.peer.getStats=()=>new Promise(resolve=>{reads++;release=resolve;});
  const first=p.window.callCheckAudio();
  await p.window.callCheckAudio();
  assert.equal(reads,1);
  p.elapse(4000);
  p.peer.getStats=stats;
  await p.window.callCheckAudio();await settle();
  release(new Map([['old',{type:'inbound-rtp',kind:'audio',packetsReceived:99}]]));
  await first;
  p.elapse(4000);
  await p.window.callCheckAudio();await settle();
  assert.ok([...p.timers.values()].includes(1500),'a fresh baseline and unchanged audio must reach the handoff probe');
  p.peer.packets++;
  await p.tick(300);
  assert.deepEqual(p.statuses,['connecting','connected']);
  assert.equal(p.timers.size,0);
  p.window.callStop();
});

test('a network callback with flowing audio preserves the restart and the current call',async()=>{
  const p=await establishedRoute();
  p.window.callNetworkChanged();
  p.listeners.online();
  await settle();
  p.peer.packets++;
  await p.tick(300);
  assert.deepEqual(p.statuses,['connecting','connected']);
  assert.equal(p.sent.length,1);
  assert.equal(p.timers.size,0);
  p.window.callStop();
});

test('a brief interruption recovers on the same pair only after fresh audio arrives',async()=>{
  const p=await establishedRoute();
  p.peer.iceConnectionState='disconnected';
  p.peer.oniceconnectionstatechange();
  const watchdog=[...p.timers].find(([,delay])=>delay===25000)[0];
  p.peer.oniceconnectionstatechange();
  p.window.callNetworkChanged();
  assert.deepEqual(p.statuses,['connecting','connected','reconnecting']);
  assert.equal(p.timers.get(watchdog),25000);
  p.peer.iceConnectionState='connected';
  p.peer.oniceconnectionstatechange();
  await settle();
  await p.tick(300);
  assert.equal(p.statuses.at(-1),'reconnecting','Old packet totals alone cannot confirm a new path');
  p.peer.packets++;
  await p.tick(300);
  assert.equal(p.statuses.at(-1),'connected');
  assert.equal(p.timers.size,0);
  assert.equal(p.sent.length,1);
  assert.equal(p.captures.length,1);
  p.window.callStop();
});

test('network handover with stale audio renegotiates exactly once and preserves mute',async()=>{
  const p=await establishedRoute();
  p.window.callMute(true);
  p.window.callNetworkChanged();
  await settle();
  await p.tick(1500);
  await p.tick(1800);
  assert.equal(p.statuses.at(-1),'reconnecting');
  assert.equal(p.sent.length,2);
  assert.equal(p.sent[1].restart,true);
  assert.equal(p.peer.offers[1].iceRestart,true);
  assert.equal(p.peer.config.iceServers.length,0);
  p.window.callReceive({type:'answer',sdp:p.sdp,restart:true});
  await settle();
  p.peer.packets++;
  await p.tick(300);
  assert.equal(p.statuses.at(-1),'connected');
  assert.equal(p.audio.enabled,false);
  assert.equal(p.captures.length,1);
  assert.equal(p.timers.size,0);
  p.peer.fail();
  p.peer.fail();
  assert.deepEqual([...p.timers.values()],[25000]);
  await p.tick(25000);
  assert.deepEqual(p.failures,['route']);
  assert.equal(p.sent.length,2);
  assert.equal(p.timers.size,0);
});

test('an offline caller defers the restart and a closed call ignores later network callbacks',async()=>{
  const p=await establishedRoute();
  p.navigator.onLine=false;
  p.peer.fail();
  assert.deepEqual([...p.timers.values()],[25000]);
  p.navigator.onLine=true;
  p.listeners.online();
  await p.tick(1800);
  assert.equal(p.sent.length,2);
  p.window.callStop();
  p.listeners.online();
  p.window.callNetworkChanged();
  await settle();
  assert.equal(p.timers.size,0);
  assert.equal(p.sent.length,2);
  assert.deepEqual(p.failures,[]);
});

test('the recipient and an older peer never originate an unsupported offer after connection',async()=>{
  for (const caller of [false,true]) {
    const p=await establishedRoute(caller,false);
    p.peer.fail();
    p.window.callNetworkChanged();
    assert.deepEqual([...p.timers.values()],[25000]);
    assert.equal(p.sent.length,caller?1:2);
    p.window.callStop();
  }
});

test('an audio-only answer stays receive-only across restarts, camera commands and unlock',async()=>{
  const p=sleepingEndpoint();
  p.window.callStart(false,true,false,null,false,true,true);
  p.receive(false);
  await settle();
  assert.deepEqual(p.captures,[[true,false]]);
  assert.equal(p.slot.direction,'recvonly');
  p.window.callCamera(true);
  p.window.callSwitchCamera();
  p.hide(true);
  p.hide(false);
  p.window.callReceive({type:'offer',restart:true,sdp:p.sent[1].sdp});
  await settle();
  p.window.callCamera(true);
  await settle();
  assert.deepEqual(p.captures,[[true,false]]);
  assert.deepEqual(p.published,['audio']);
  assert.equal(p.sent[2].restart,true);
  assert.equal(p.slot.direction,'recvonly');
  assert.equal(p.slot.sender.track,null);
  assert.deepEqual(p.failures,[]);
  p.window.callStop();
});

test('a retry used at setup cannot be spent again after a later interruption',async()=>{
  const p=routeEndpoint();
  await p.start(true);
  p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart:true});
  await settle();
  await p.tick(6500);
  assert.equal(p.sent[1].restart,true);
  p.window.callReceive({type:'answer',sdp:p.sdp,restart:true});
  await settle();
  const peer=p.peers[0];
  peer.receive(8);
  await settle();
  assert.equal(p.statuses.at(-1),'connected');
  peer.fail();
  p.listeners.online();
  assert.deepEqual([...p.timers.values()],[25000]);
  await p.tick(25000);
  assert.equal(p.sent.length,2);
  assert.equal(p.captures.length,1);
  assert.equal(p.timers.size,0);
});

test('a healthy recipient acknowledges new media after a restart without a false interruption',async()=>{
  const p=await establishedRoute(false);
  p.window.callReceive({type:'offer',sdp:p.sdp,restart:true});
  await settle();
  assert.deepEqual(p.statuses,['connecting','connected']);
  assert.equal(p.sent[2].restart,true);
  p.peer.packets++;
  await p.tick(300);
  assert.deepEqual(p.statuses,['connecting','connected','connected']);
  assert.equal(p.timers.size,0);
  p.window.callStop();
});

test('a failed or delayed audio sample cannot revive a closed call',async()=>{
  const p=await establishedRoute();
  p.peer.getStats=async()=>{throw Error('unavailable sample');};
  p.window.callNetworkChanged();
  await settle();
  await p.tick(1500);
  assert.equal(p.statuses.at(-1),'reconnecting');
  let pending;
  p.peer.getStats=()=>new Promise(resolve=>{pending=resolve;});
  await p.tick(300);
  p.window.callStop();
  pending(new Map([['audio',{type:'inbound-rtp',kind:'audio',packetsReceived:99}]]));
  await settle();
  assert.deepEqual(p.statuses,['connecting','connected','reconnecting']);
  assert.equal(p.timers.size,0);
  assert.equal(p.sent.length,1);
  assert.deepEqual(p.failures,[]);
});

// Two direct endpoints, with the actual v1 control protocol and a manually
// delivered wire so that we can inject delays, old messages and concurrency.
async function linkedRoute(caller, {ready=true,allowRestart=true,awaitingAudio=false,relay=false}={}) {
  const wire=[];
  const channel={label:'vellivex-call-events-v1',readyState:'connecting',bufferedAmount:0,
    send:value=>wire.push(value),close(){this.readyState='closed';this.onclose();}};
  const p=awaitingAudio ? routeEndpoint({channel,relay,validRelay:Boolean(relay)}) :
    await establishedRoute(caller,allowRestart,channel,relay);
  if(awaitingAudio){
    await p.start(caller);
    if(caller){p.window.callReceive({type:'answer',sdp:p.sdp,allowRestart});await settle();}
    p.peer=p.peers[0];
    p.incoming.muted=true;
    p.peer.receive(0);
    await settle();
  }
  if(!caller) p.peer.ondatachannel({channel});
  const receive=data=>channel.onmessage({data});
  if(ready){
    channel.readyState='open';
    receive('hello');
    assert.deepEqual(wire.splice(0),['hello']);
    assert.deepEqual(p.activities,[[0,'ready']]);
    if(awaitingAudio)await settle();
    if(!awaitingAudio)assert.equal(p.timers.size,0);
  }
  return {...p,wire,channel,receive};
}

test('one-way first audio loss changes only the unverified relay endpoint, in either direction',async()=>{
  for(const callerHears of [true,false]){
    const a=await linkedRoute(true,{awaitingAudio:!callerHears,relay:mixedRelay});
    const b=await linkedRoute(false,{awaitingAudio:callerHears,relay:mixedRelay});
    const silent=callerHears?b:a, working=callerHears?a:b;
    const oldOutput=working.players.remote.srcObject;
    silent.window.callMute(true);
    await silent.tick(6500);
    if(callerHears){
      assert.deepEqual(b.wire,['stall']);
      a.receive(b.wire[0]);
      b.receive(a.wire[0]);await settle();
      assert.deepEqual(b.wire,['stall','still']);
      a.receive(b.wire[1]);await settle();
    }
    const from=(p,message)=>p===working?message:
      {...message,sdp:message.sdp.replace('synthetic','replacement')};
    assert.equal(a.sent[1].restart,true);
    b.window.callReceive(from(a,a.sent[1]));await settle();
    assert.equal(b.sent[2].restart,true);
    a.window.callReceive(from(b,b.sent[2]));await settle();
    assertRelayAttempts(working,[udp]);
    assertRelayAttempts(silent,[udp,tcp]);
    assert.equal(working.peers.length,1);
    assert.equal(working.players.remote.srcObject,oldOutput);
    assert.equal(working.activities.at(-1)[1],'left','retire stale gestures on a changed peer');
    assert.equal(silent.peer.closed,true);
    assert.equal(silent.peers.length,2);
    assert.equal(silent.players.remote.srcObject,null);
    silent.peer.receive(99);await settle();
    assert.ok(!silent.statuses.includes('connected'),'stale transport cannot verify the retry');
    silent.incoming.muted=false;
    silent.peers[1].receive(5);await settle();
    working.peer.packets++;
    await working.tick(300);
    assert.equal(silent.audio.enabled,false);
    for(const p of [a,b]){
      assert.equal(p.statuses.at(-1),'connected');
      assert.deepEqual(p.failures,[]);
      assert.equal(p.timers.size,0);
      assert.equal(p.sent.filter(e=>e.restart).length,1);
      p.window.callStop();
    }
  }
});

test('an unmute before the first stats result cannot suppress the confirmed startup stall check',async()=>{
  const b=await linkedRoute(false,{awaitingAudio:true,ready:false,relay:mixedRelay});
  const stats=b.peer.getStats;
  b.peer.getStats=async()=>new Map();
  b.incoming.muted=false;
  b.incoming.onunmute();
  b.channel.readyState='open';b.receive('hello');await settle();
  assert.ok([...b.timers.values()].includes(300),'media verification is pending');
  assert.deepEqual(b.wire,['hello']);
  b.peer.getStats=stats;
  await b.window.callCheckAudio();await settle();
  await b.tick(6500);
  assert.deepEqual(b.wire,['hello','stall']);
  b.receive('check');await settle();
  assert.deepEqual(b.wire,['hello','stall','still']);
  assert.ok(!b.statuses.includes('connected'));
  b.window.callStop();
});

test('both established relay peers keep their existing transport during a later handoff',async()=>{
  const a=await linkedRoute(true,{relay:mixedRelay}),b=await linkedRoute(false,{relay:mixedRelay});
  a.peer.fail();await a.tick(1800);
  b.window.callReceive(a.sent[1]);await settle();
  a.window.callReceive(b.sent[2]);await settle();
  for(const p of [a,b]){
    assert.equal(p.peers.length,1);
    assertRelayAttempts(p,[udp]);
    assert.equal(p.sent.filter(e=>e.restart).length,1);
    assert.deepEqual(p.activities,[[0,'ready']]);
    p.window.callStop();
  }
});

test('a recipient with working controls but no first audio packet can request the shared setup restart',async()=>{
  const a=await linkedRoute(true),b=await linkedRoute(false,{awaitingAudio:true});
  b.window.callMute(true);
  const deadline=[...b.timers].find(([,ms])=>ms===35000)[0];
  await b.tick(6500);
  assert.deepEqual(b.wire,['stall']);
  assert.deepEqual(b.statuses,['connecting']);
  a.receive(b.wire[0]);
  assert.deepEqual(a.wire,['check']);
  b.receive(a.wire[0]);await settle();
  assert.deepEqual(b.wire,['stall','still']);
  a.receive(b.wire[1]);await settle();
  assert.equal(a.sent[1].restart,true);
  b.window.callReceive(a.sent[1]);await settle();
  assert.equal(b.sent[2].restart,true);
  assert.equal(b.timers.get(deadline),35000,'the original setup deadline stays in force');
  assert.ok(!b.statuses.includes('connected'));
  a.window.callReceive(b.sent[2]);await settle();
  b.peer.packets=1;
  b.incoming.muted=false;
  b.incoming.onunmute();await settle();
  a.peer.packets++;
  await a.tick(300);
  for(const p of [a,b]){
    assert.equal(p.statuses.at(-1),'connected');
    assert.equal(p.timers.size,0);
    assert.equal(p.captures.length,1);
    assert.equal(p.audio.enabled,p===a);
    assert.equal(p.peer.config.iceServers.length,0);
    p.peer.fail();
    assert.deepEqual([...p.timers.values()],[25000]);
    p.window.callStop();
  }
  assert.deepEqual(a.sent.map(x=>x.type),['offer','offer']);
  assert.deepEqual(b.sent.map(x=>x.type),['accept','answer','answer']);
});

test('a late control greeting starts the first-audio check without renewing the setup deadline',async()=>{
  const b=await linkedRoute(false,{awaitingAudio:true,ready:false});
  const deadline=[...b.timers].find(([,ms])=>ms===35000)[0];
  assert.deepEqual([...b.timers.values()],[35000]);
  b.elapse(8000);
  b.channel.readyState='open';
  b.receive('hello');b.receive('hello');await settle();
  await b.tick(6500);
  assert.deepEqual(b.wire,['hello','stall']);
  assert.equal(b.timers.get(deadline),35000);
  await b.tick(35000);
  b.receive('check');await settle();
  assert.deepEqual(b.wire,['hello','stall']);
  assert.equal(b.timers.size,0);
  assert.equal(b.sent.length,2);
  assert.deepEqual(b.failures,['network']);
});

test('an unavailable first startup sample can be retried only with a fresh confirmed zero baseline',async()=>{
  const b=await linkedRoute(false,{awaitingAudio:true,ready:false});
  const stats=b.peer.getStats;
  b.peer.getStats=async()=>new Map();
  b.channel.readyState='open';
  b.receive('hello');await settle();
  await b.window.callCheckAudio();await settle();
  assert.deepEqual([...b.timers.values()],[35000]);
  b.peer.getStats=stats;
  await b.window.callCheckAudio();await settle();
  assert.deepEqual(b.wire,['hello']);
  await b.tick(6500);
  assert.deepEqual(b.wire,['hello','stall']);
  b.peer.packets=1;
  b.receive('check');await settle();
  assert.deepEqual(b.wire,['hello','stall']);
  b.window.callStop();
});

test('a sleeping recipient can recheck its original first-audio timer without bypassing confirmation',async()=>{
  for(const arrived of [true,false]){
    const b=await linkedRoute(false,{awaitingAudio:true,relay:mixedRelay});
    b.elapse(6000);
    await b.window.callCheckAudio();await settle();
    assert.deepEqual(b.wire,[]);
    b.elapse(1000);
    if(arrived)b.peer.packets=2;
    await b.window.callCheckAudio();await settle();
    assert.deepEqual(b.wire,arrived?[]:['stall']);
    b.peer.packets=2;
    b.receive('check');await settle();
    assert.deepEqual(b.wire,arrived?[]:['stall']);
    assert.ok(!b.statuses.includes('connected'),'a muted receiver still needs unmute');
    assertRelayAttempts(b,[udp]);
    b.window.callStop();
    assert.equal(b.timers.size,0);
  }
});

test('a missing confirmation can be retried from a fresh baseline within the same setup budget',async()=>{
  const b=await linkedRoute(false,{awaitingAudio:true,relay:mixedRelay});
  const deadline=[...b.timers].find(([,delay])=>delay===35000)[0];
  const stats=b.peer.getStats;
  b.peer.getStats=async()=>new Map();
  await b.tick(6500);
  assert.deepEqual(b.wire,[]);
  b.peer.getStats=stats;
  await b.window.callCheckAudio();await settle();
  assert.deepEqual(b.wire,[]);
  await b.tick(6500);
  assert.deepEqual(b.wire,['stall']);
  b.receive('check');await settle();
  assert.deepEqual(b.wire,['stall','still']);
  assert.equal(b.timers.get(deadline),35000);
  assertRelayAttempts(b,[udp]);
  b.window.callStop();
});

test('late first audio, unavailable evidence or a closed call cannot confirm a startup stall',async()=>{
  for(const state of ['arrived','late','offline','no stats','empty stats','invalid stats','closed','ended track']){
    const b=await linkedRoute(false,{awaitingAudio:true});
    if(state==='arrived')b.peer.packets++;
    if(state==='offline')b.navigator.onLine=false;
    if(state==='no stats')b.peer.getStats=async()=>{throw Error('unsupported');};
    if(state==='empty stats')b.peer.getStats=async()=>new Map();
    if(state==='invalid stats')b.peer.packets=undefined;
    if(state==='ended track')b.incoming.readyState='ended';
    await b.tick(6500);
    if(state==='closed')b.window.callStop();
    if(state==='late')b.peer.packets++;
    b.receive('check');await settle();
    assert.deepEqual(b.wire,['late','closed'].includes(state)?['stall']:[],state);
    assert.equal(b.sent.length,2);
    assert.ok(!b.statuses.includes('connected'));
    b.window.callStop();
    assert.equal(b.timers.size,0);
  }
});
test('after an outage the answering phone can request recovery with a new baseline and the same watchdog',async()=>{
  const b=await linkedRoute(false);
  b.navigator.onLine=false;
  b.listeners.offline();
  b.window.callNetworkChanged();
  await settle();
  await b.tick(1500);
  const alarm=[...b.timers].find(([,ms])=>ms===25000)[0];
  assert.ok(![...b.timers.values()].includes(1800));
  assert.deepEqual(b.wire,[]);
  b.navigator.onLine=true;
  b.listeners.online();b.listeners.online();b.window.callNetworkChanged();await settle();
  assert.equal([...b.timers.values()].filter(ms=>ms===1800).length,1);
  assert.equal(b.timers.get(alarm),25000);
  await b.tick(1800);
  assert.deepEqual(b.wire,['stall']);
  b.receive('check');await settle();
  assert.deepEqual(b.wire,['stall','still']);
  b.listeners.offline();b.listeners.online();await settle();
  await b.tick(1800);
  assert.deepEqual(b.wire,['stall','still']);
  assert.equal(b.timers.get(alarm),25000);
  b.window.callStop();
  b.listeners.online();await settle();
  assert.equal(b.timers.size,0);
});

test('a network loss before first audio retires the old check and permits only fresh proof on return',async()=>{
  for(const live of [true,false]){
    const b=await linkedRoute(false,{awaitingAudio:true});
    const alarm=[...b.timers].find(([,ms])=>ms===35000)[0];
    b.navigator.onLine=false;
    b.listeners.offline();
    await b.window.callCheckAudio();await settle();
    assert.ok(![...b.timers.values()].includes(6500));
    b.navigator.onLine=true;
    b.listeners.online();b.window.callNetworkChanged();await settle();
    assert.equal([...b.timers.values()].filter(ms=>ms===6500).length,1);
    if(live)b.peer.packets++;
    await b.tick(6500);
    b.receive('check');await settle();
    assert.deepEqual(b.wire,live?[]:['stall','still']);
    assert.equal(b.timers.get(alarm),35000);
    b.window.callStop();
    assert.equal(b.timers.size,0);
  }
});

async function recipientStalls(p){
  p.window.callNetworkChanged();
  await settle();
  await p.tick(1500);
  assert.equal(p.statuses.at(-1),'reconnecting');
  assert.deepEqual(p.wire,[]);
  await p.tick(1800);
}

test('a silent one-way break without any Android or ICE callback still reaches the confirmed restart',async()=>{
  const a=await linkedRoute(true),b=await linkedRoute(false);
  await b.window.callCheckAudio();
  assert.equal(b.timers.size,0);
  b.elapse(5000);
  await b.window.callCheckAudio();
  assert.equal(b.statuses.at(-1),'connected');
  await b.tick(1500);
  await b.tick(1800);
  assert.deepEqual(b.wire,['stall']);
  a.receive(b.wire[0]);
  b.receive(a.wire[0]);await settle();
  a.receive(b.wire[1]);await settle();
  assert.equal(a.sent.length,2);
  assert.equal(a.sent[1].restart,true);
  b.window.callReceive(a.sent[1]);await settle();
  a.window.callReceive(b.sent[2]);await settle();
  for(const endpoint of [a,b]){
    endpoint.peer.packets++;
    await endpoint.tick(300);
    assert.equal(endpoint.statuses.at(-1),'connected');
    assert.equal(endpoint.captures.length,1);
    assert.equal(endpoint.timers.size,0);
    assert.equal(endpoint.peer.config.iceServers.length,0);
    endpoint.window.callStop();
  }
});

test('repeated samples require a stable positive counter and the handoff check before recovery',async()=>{
  const p=await establishedRoute();
  const check=p.window.callCheckAudio;
  await check();
  await check();
  p.elapse(5000);
  p.peer.packets++;
  await check();
  const getStats=p.peer.getStats;
  for(const unavailable of [undefined,async()=>new Map(),async()=>{throw Error('unavailable');}]){
    p.peer.getStats=unavailable;
    p.elapse(5000);
    await check();
    p.peer.getStats=getStats;
    p.elapse(5000);
    await check();
    assert.equal(p.timers.size,0);
  }
  p.elapse(5000);await check();await settle();
  p.peer.packets++;
  await p.tick(300);
  assert.deepEqual(p.statuses,['connecting','connected']);
  assert.equal(p.timers.size,0);
  assert.equal(p.sent.length,1);
  p.window.callStop();
});

test('a delayed sample cannot override a new route or reopen a closed call',async()=>{
  for(const closing of [false,true]){
    const p=await establishedRoute();
    await p.window.callCheckAudio();p.elapse(5000);
    let resolve,count=0;
    const getStats=p.peer.getStats;
    p.peer.getStats=()=>new Promise(done=>{resolve=done;count++;});
    const pending=p.window.callCheckAudio();
    await p.window.callCheckAudio();
    assert.equal(count,1);
    p.peer.getStats=getStats;
    if(closing)p.window.callStop();
    else{
      p.window.callNetworkChanged();await settle();
      p.peer.packets++;
      await p.tick(300);
    }
    resolve(new Map([['audio',{type:'inbound-rtp',kind:'audio',packetsReceived:12}]]));
    await pending;
    assert.deepEqual(p.statuses,['connecting','connected']);
    assert.equal(p.timers.size,0);
    assert.equal(p.sent.length,1);
    p.window.callStop();
  }
});

test('only the recipient sees one-way loss, confirms it and the caller uses the shared restart once',async()=>{
  const a=await linkedRoute(true),b=await linkedRoute(false);
  a.window.callMute(true);
  await recipientStalls(b);
  assert.deepEqual(b.wire,['stall']);
  a.receive(b.wire[0]);a.receive('stall');
  assert.deepEqual(a.wire,['check']);
  assert.equal(a.sent.length,1);
  b.receive(a.wire[0]);b.receive('check');await settle();
  assert.deepEqual(b.wire,['stall','still']);
  a.receive(b.wire[1]);a.receive('still');
  a.window.callNetworkChanged();a.listeners.online();await settle();
  assert.equal(a.statuses.at(-1),'reconnecting');
  assert.equal(a.sent[1].restart,true);
  assert.equal(a.peer.offers[1].iceRestart,true);
  b.window.callReceive(a.sent[1]);await settle();
  a.window.callReceive(b.sent[2]);await settle();
  for(const p of [a,b]){
    p.peer.packets++;await p.tick(300);
    assert.equal(p.statuses.at(-1),'connected');
    assert.equal(p.audio.enabled,p===b);
    assert.equal(p.captures.length,1);
    assert.deepEqual(p.activities,[[0,'ready']]);
    p.receive('stall');p.receive('check');p.receive('still');
    p.peer.fail();await settle();
    assert.deepEqual([...p.timers.values()],[25000]);
    p.window.callStop();
    assert.equal(p.timers.size,0);
  }
  assert.deepEqual(a.wire,['check']);
  assert.deepEqual(b.wire,['stall','still']);
  assert.deepEqual(a.sent.map(x=>x.type),['offer','offer']);
  assert.deepEqual(b.sent.map(x=>x.type),['accept','answer','answer']);
});

test('late or misleading reports, unconfirmed requests and control messages sent as gestures do not restart',async()=>{
  const a=await linkedRoute(true),b=await linkedRoute(false);
  for(const value of ['still','check','stall!','stalled',{},new Uint8Array(4)]) a.receive(value);
  for(const value of ['stall','check','still']){
    b.receive(value);
    a.window.VellivexCallControls.share(value);
    b.window.VellivexCallControls.share(value);
  }
  assert.deepEqual(a.wire,[]);assert.deepEqual(b.wire,[]);
  await recipientStalls(b);
  a.receive(b.wire[0]);
  b.peer.packets++; // Resumed before the caller checked, but before next local poll.
  b.receive(a.wire[0]);await settle();
  assert.deepEqual(b.wire,['stall']);
  await b.tick(300);assert.equal(b.statuses.at(-1),'connected');
  a.elapse(3001);
  for(let i=0;i<8;i++){a.receive('still');a.receive('stall');}
  await settle();
  assert.deepEqual(a.wire,['check']);
  assert.deepEqual(a.statuses,['connecting','connected']);
  assert.equal(a.sent.length,1);
  assert.equal(a.timers.size,0);
  a.window.callStop();b.window.callStop();
});

test('missing, congested and closed control channels leave the recipient timeout and signal budget intact',async()=>{
  for(const state of ['missing','busy','closed','failed']){
    const b=await linkedRoute(false,{ready:state!=='missing'});
    if(state==='busy')b.channel.bufferedAmount=513;
    if(state==='closed')b.channel.close();
    if(state==='failed')b.channel.send=()=>{throw Error('unavailable');};
    await recipientStalls(b);
    b.receive('check');await settle();
    assert.deepEqual(b.wire,[]);
    await b.tick(25000);
    assert.deepEqual(b.failures,['route']);
    assert.equal(b.sent.length,2);
    assert.equal(b.timers.size,0);
  }
});

test('a live packet, an unavailable counter or a closed WebView cannot confirm a one-way stall',async()=>{
  for(const state of ['flowing','missing','closed']){
    const b=await linkedRoute(false);
    b.incoming.muted=true;
    b.incoming.onmute();await settle();
    if(state==='flowing')b.peer.packets++;
    if(state==='missing')b.peer.getStats=async()=>{throw Error('lost');};
    if(state==='closed')b.window.callStop();else await b.tick(1800);
    assert.deepEqual(b.wire,[]);
    b.window.callStop();
    assert.equal(b.timers.size,0);
  }
});

test('concurrent local failure, old peer or closure cannot spend a second or unsupported restart',async()=>{
  for(const state of ['concurrent','old','closed','offline']){
    const a=await linkedRoute(true,{allowRestart:state!=='old'});
    a.receive('stall');
    if(state==='concurrent')a.peer.fail();
    if(state==='closed')a.channel.close();
    if(state==='offline')a.navigator.onLine=false;
    a.receive('still');await settle();
    assert.equal(a.sent.length,1);
    if(state==='concurrent'){
      await a.tick(1800);
      a.receive('stall');a.receive('still');a.peer.fail();await settle();
      assert.equal(a.sent.length,2);
      assert.equal(a.sent[1].restart,true);
    }
    assert.deepEqual(a.wire,state==='old'?[]:['check']);
    a.window.callStop();
    assert.equal(a.timers.size,0);
  }
});

for(const caller of [true,false]) test((caller?'caller':'recipient')+' sends a validated single relay route without waiting on the gathering timer',async()=>{
  const p=routeEndpoint({relay:mixedRelay,validRelay:true,empty:1,generation:'first'});
  await p.start(caller);
  const peer=p.peers[0];
  peer.iceGatheringState='gathering';
  peer.localDescription.sdp=peer.localDescription.sdp.replace('ufrag:first','ufrag:stale');
  peer.lateCandidate();await settle();
  assert.equal(p.sent.filter(v=>v.sdp).length,0);
  peer.localDescription.sdp=p.sdp;
  peer.events.get('icecandidate')();await settle();
  assert.equal(p.sent.filter(v=>v.sdp).length,1);
  assert.equal(p.sent.at(-1).sdp,p.sdp);
  assert.equal(p.sent.at(-1).type,caller?'offer':'answer');
  assert.equal(peer.events.size,0);
  assert.ok(![...p.timers.values()].includes(5000));
  assert.deepEqual(p.failures,[]);
  p.window.callStop();assert.equal(p.timers.size,0);
});

test('early relay gathering never publishes other addresses or cuts direct discovery short',async()=>{
  for(const relay of [false,mixedRelay]){
    const p=routeEndpoint({relay,validRelay:false,empty:1,generation:'direct'});
    await p.start(true);
    const peer=p.peers[0];
    peer.iceGatheringState='gathering';
    peer.lateCandidate();await settle();
    assert.equal(p.sent.length,0);
    assert.ok([...p.timers.values()].includes(5000));
    await p.tick(5000);
    if(relay){
      assert.deepEqual(p.failures,['route']);
      assert.equal(p.sent.length,0);
    }else assert.equal(p.sent[0].sdp,p.sdp);
    p.window.callStop();
  }
});

test('a secure transport still pending on a paired relay never counts as a call',async()=>{
  const [a,b]=await relayPair();
  for(const p of [a,b]){
    p.peer.iceConnectionState='completed';
    p.peer.connectionState='connecting';
    p.peer.oniceconnectionstatechange();
    assert.equal(p.routes.at(-1),'secure');
    assert.ok(!p.statuses.includes('connected'));
    assert.deepEqual(p.heard,[]);
  }
  await a.tick(6500);
  b.window.callReceive(a.sent[1]);await settle();
  a.window.callReceive(b.sent[2]);await settle();
  for(const p of [a,b]){
    assertRelayAttempts(p,[udp,tcp]);
    p.window.callStop();
  }
});

test('an unpaired first TCP route uses a single mixed relay retry and never guesses which protocol succeeded',async()=>{
  const [a,b]=await relayPair(true);
  await a.tick(6500);
  b.window.callReceive(a.sent[1]);await settle();
  a.window.callReceive(b.sent[2]);await settle();
  for(const p of [a,b]){
    assertRelayAttempts(p,[tcp,[udp,tcp]]);
    assert.equal(p.routes.at(-1),'mixed');
    assert.equal(p.timers.get(p.deadline),35000);
    p.peers[1].receive(3);await settle();
    assert.equal(p.statuses.at(-1),'connected');
    assert.deepEqual(p.heard,[]);
    p.window.callStop();
  }
});
