import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import vm from 'node:vm';

const script = await readFile(new URL('../apps/messenger/android/app/src/main/assets/messenger-call/client.js',import.meta.url),'utf8');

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
