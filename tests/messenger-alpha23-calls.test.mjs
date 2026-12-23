import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import vm from 'node:vm';
import {GroupCallMesh} from '../apps/messenger/android/app/src/main/assets/messenger-group-call/mesh.mjs';
import {fixture} from './fixtures/group-call/fixture.mjs';

// Synthetic transports exercise consent and routing. The frame worker has
// separate coverage with real encoded audio/video and its pinned bundle.
const fixtureMedia = () => ({attach(){}, close(){}});

const assets = new URL('../apps/messenger/android/app/src/main/assets/messenger-call/',import.meta.url);
const controls = await readFile(new URL('controls.js', assets),'utf8');
const client = await readFile(new URL('client.js', assets),'utf8');
const relay = {urls:['turn:turn.vellivex.com'],username:'fixture',credential:'private-temporary'};
const sdp = 'o=- 1 1 IN IP4 127.0.0.1\r\nc=IN IP4 192.0.2.2\r\na=fingerprint:sha-256 fake\r\n' +
  'a=candidate:1 1 udp 100 192.0.2.2 3000 typ relay raddr 0.0.0.0 rport 0\r\n';
const next = () => new Promise(resolve=>setImmediate(resolve));

function phone(description=sdp, ignoreRelay=false) {
  const sent=[], failures=[], configs=[], captures=[], activities=[];
  const track = kind => ({kind, stop(){this.stopped=true;}});
  const audio=track('audio'), front=track('video'), tracks=[audio,front];
  const stream = {getTracks:()=>[...tracks],getVideoTracks:()=>tracks.filter(x=>x.kind==='video'),
    getAudioTracks:()=>[audio],addTrack:t=>tracks.push(t),removeTrack:t=>tracks.splice(tracks.indexOf(t),1)};
  let cameraSender, pending;
  const devices = {async getUserMedia(options) {
    captures.push(options);
    if (options.audio) return stream;
    return new Promise(resolve=>{ pending=resolve; });
  }};
  class Peer {
    constructor(config) { this.config=config; configs.push(config); }
    getConfiguration() { return ignoreRelay?{iceTransportPolicy:'all'}:this.config; }
    addTrack(value) {
      const sender={track:value,async replaceTrack(nextTrack){this.track=nextTrack;}};
      if(value.kind==='video')cameraSender=sender;
      return sender;
    }
    async createOffer(){return {type:'offer',sdp:description};}
    async setLocalDescription(value){this.localDescription=value;this.iceGatheringState='complete';}
    close(){}
  }
  const window={VellivexMedia:fixtureMedia,RTCPeerConnection:Peer,addEventListener(){},
    MessengerCall:{ready(){},status(){},send(raw){sent.push(JSON.parse(raw));},failure(reason){failures.push(reason);},
      cameraUnavailable(){failures.push('camera');},callActivity(seat,value){activities.push([seat,value]);}}};
  const context=vm.createContext({window,document:{getElementById(){return {style:{}};}},
    navigator:{mediaDevices:devices},RTCPeerConnection:Peer,setTimeout,clearTimeout,performance});
  vm.runInContext(controls,context);
  vm.runInContext(client,context);
  return {window,sent,failures,configs,captures,audio,front,tracks,activities,
    releaseCamera(){ const t=track('video');pending({getVideoTracks:()=>[t]});return t; },
    videoSender(){ return cameraSender; }};
}

test('relay-only never accepts missing credentials, publishes a direct route or enables discovery',async()=>{
  const missing=phone();
  missing.window.callStart(true,false,true,null,true);
  missing.window.callReceive({type:'accept',mediaRelay:relay});
  await next();
  assert.deepEqual(missing.failures,['route']);
  assert.equal(missing.captures.length,0);
  assert.equal(missing.sent.length,0);
  const ok=phone();
  ok.window.callStart(true,true,false,relay,true);
  ok.window.callReceive({type:'accept'});
  await next();
  try {
    assert.equal(ok.configs[0].iceTransportPolicy,'relay');
    assert.deepEqual(JSON.parse(JSON.stringify(ok.configs[0].iceServers)),[relay]);
    assert.deepEqual(ok.sent,[{type:'offer',sdp}]);
    assert.deepEqual(ok.failures,[]);
  } finally { ok.window.callStop(); }
  for(const [d,ignore] of [[sdp,true],[sdp.replace('typ relay','typ host'),false],
      [sdp.replace('raddr 0.0.0.0','raddr 10.0.0.1'),false],[sdp.replace('c=IN IP4 192.0.2.2','c=IN IP4 10.0.0.1'),false],
      [sdp+'a=candidate:2 1 udp 100 10.0.0.1 3000 typ srflx\r\n',false]]) {
    const rejected=phone(d,ignore);
    try {
      rejected.window.callStart(true,true,true,relay,true);
      rejected.window.callReceive({type:'accept'});
      await next();
      assert.equal(rejected.sent.length,0);
      assert.deepEqual(rejected.failures,['route']);
      assert.equal(rejected.audio.stopped,true);
    } finally { rejected.window.callStop(); }
  }
});

test('switching cameras releases the old capture and a lock cancels any new capture',async()=>{
  const p=phone();
  try {
    p.window.callStart(true,true,false);
    p.window.callReceive({type:'accept'});
    await next();
    p.window.callSwitchCamera();
    assert.equal(p.front.stopped,true);
    assert.equal(p.videoSender().track,null);
    assert.equal(p.captures.at(-1).video.facingMode.exact,'environment');
    const rear=p.releaseCamera();
    await next();
    assert.equal(p.videoSender().track,rear);
    p.window.callSwitchCamera();
    assert.equal(rear.stopped,true);
    p.window.callCamera(false);
    const interrupted=p.releaseCamera();
    await next();
    assert.equal(interrupted.stopped,true);
    assert.equal(p.videoSender().track,null);
    assert.deepEqual(p.tracks,[p.audio]);
    assert.equal(p.audio.stopped,undefined);
    assert.deepEqual(p.failures,[]);
  } finally {p.window.callStop();}
});

test('optional reaction channels are peer-bound, rate-limited, ephemeral and closed to free text',()=>{
  const received=[],wire=[];
  let now=0;
  const window={};
  vm.runInNewContext(controls,{window,performance:{now:()=>now},setTimeout,clearTimeout});
  const events=window.VellivexCallControls;
  const channel={label:'vellivex-call-events-v1',readyState:'open',bufferedAmount:0,send:x=>wire.push(x)};
  const peer={};
  events.attach(peer,false,1,(seat,value)=>received.push([seat,value]));
  const malformed={label:'another',close(){this.closed=true;}};
  peer.ondatachannel({channel:malformed});
  assert.equal(malformed.closed,true);
  peer.ondatachannel({channel});
  channel.onopen();
  events.share('heart');
  assert.deepEqual(wire,['hello']);
  for (const data of ['up','left','private chat text',{},new Uint8Array(4)])channel.onmessage({data});
  assert.equal(received.length,0);
  channel.onmessage({data:'hello'});
  channel.onmessage({data:'up'});
  channel.onmessage({data:'down'});
  now+=200;
  for (const data of ['camerr','ready','left','hello','anything'])channel.onmessage({data});
  channel.onmessage({data:'down'});
  events.share('heart');
  events.share('room-id');
  channel.bufferedAmount=1024;
  events.share('clap');
  channel.onclose();
  now+=200;
  channel.onmessage({data:'up'});
  assert.deepEqual(wire,['hello','heart']);
  assert.deepEqual(received,[[1,'ready'],[1,'up'],[1,'down'],[1,'left']]);
});

test('all three private seats reject missing relay before opening microphone',async()=>{
  const {seats,agree}=await fixture(true);
  await agree();
  for (const seat of seats) {
    assert.throws(()=>new GroupCallMesh(seat,{relayOnly:true}),/Relay unavailable/);
    seat.close();
  }
});
