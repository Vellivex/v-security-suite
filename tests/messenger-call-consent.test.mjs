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
test('callee only acknowledges after explicitly starting and waits for caller offer before capture',()=>{
  const {window,captures,networks,sent}=endpoint();
  assert.deepEqual(sent,[]);
  window.callStart(false,true,true);
  assert.deepEqual(sent,[{type:'accept'}]);
  assert.equal(captures.length,0); assert.deepEqual(networks,[]);
  window.callStop();
});
