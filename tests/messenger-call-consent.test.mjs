import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import vm from 'node:vm';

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
  const window = {MessengerCall:{ready(){},send(value){sent.push(JSON.parse(value));},status(){},failure(reason){assert.fail(reason);}},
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
  const window = {RTCPeerConnection:Peer, addEventListener() {},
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
  const window={RTCPeerConnection:Peer,addEventListener(){},MessengerCall:{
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
function routeEndpoint({empty=0, relay=false, channel}={}) {
  const peers=[], sent=[], failures=[], captures=[], statuses=[], listeners={};
  const activities=[],routes=[];
  let now=0;
  const timers=new Map();
  const incoming={kind:'audio',readyState:'live',muted:false};
  class MediaStream {
    constructor(tracks){this.tracks=tracks;}
    getAudioTracks(){return this.tracks.filter(track=>track.kind==='audio');}
  }
  const sdp='a=fingerprint:sha-256 synthetic\r\n';
  const host='a=candidate:1 1 udp 1 local-test.local 42000 typ host\r\n';
  const audio={kind:'audio',enabled:true,stop(){this.enabled=false;}};
  const stream={getTracks:()=>[audio], getAudioTracks:()=>[audio], getVideoTracks:()=>[]};
  class Peer {
    constructor(config){this.config=config;this.events=new Map();this.offers=[];peers.push(this);}
    createDataChannel(label){assert.equal(label,channel.label);return channel;}
    addEventListener(name,fn){this.events.set(name,fn);}
    removeEventListener(name){this.events.delete(name);}
    getConfiguration(){return this.config;}
    async setRemoteDescription(d){this.remoteDescription=d;}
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
  const window={RTCPeerConnection:Peer,addEventListener(key,fn){listeners[key]=fn;},MessengerCall:{
    ready(){},status:v=>statuses.push(v),failure:r=>failures.push(r),send:s=>sent.push(JSON.parse(s)),
    callActivity:(seat,value)=>activities.push([seat,value]),
    routeHint:value=>routes.push(value),
  }};
  const navigator={mediaDevices:{async getUserMedia(options){captures.push(options);return stream;}}};
  const setTimer=(fn,ms)=>{timers.set(fn,ms);return fn;};
  const context=vm.createContext({window,navigator,MediaStream,document:{getElementById:()=>({play:async()=>{}})},
    RTCPeerConnection:Peer,setTimeout:setTimer,clearTimeout:id=>timers.delete(id),performance:{now:()=>now}});
  if(channel) vm.runInContext(controls,context);
  vm.runInContext(script,context);
  async function start(caller){
    window.callStart(caller,false,false,relay?{urls:'turn:example.test'}:null,relay);
    window.callReceive(caller?{type:'accept'}:{type:'offer',sdp:sdp+host});
    await settle();
  }
  async function tick(ms){
    const callback=[...timers.keys()].find(fn=>timers.get(fn)===ms);
    assert.ok(callback,'expected active timer for '+ms+' ms');
    timers.delete(callback);callback();await settle();
  }
  return {window,start,tick,sent,captures,peers,failures,statuses,timers,audio,routes,sdp:sdp+host,
    incoming,navigator,listeners,activities,elapse:ms=>{now+=ms;}};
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

async function establishedRoute(caller=true, allowRestart=true, channel) {
  const p=routeEndpoint({channel});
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
async function linkedRoute(caller, {ready=true,allowRestart=true,awaitingAudio=false}={}) {
  const wire=[];
  const channel={label:'vellivex-call-events-v1',readyState:'connecting',bufferedAmount:0,
    send:value=>wire.push(value),close(){this.readyState='closed';this.onclose();}};
  const p=awaitingAudio ? routeEndpoint({channel}) : await establishedRoute(caller,allowRestart,channel);
  if(awaitingAudio){
    await p.start(false);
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
