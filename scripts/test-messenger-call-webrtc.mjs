// Two separate Chromium processes run the same camera/microphone client shipped in the Android APK.
// Run with the repository's pinned Playwright and CHROME_EXECUTABLE or an installed Playwright Chromium.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createSocket } from 'node:dgram';
import { chromium } from 'playwright';

const assets = new URL('../apps/messenger/android/app/src/main/assets/messenger-call/', import.meta.url);
const index = await readFile(new URL('index.html', assets));
const script = await readFile(new URL('client.js', assets));
const controls = await readFile(new URL('controls.js', assets));
const server = createServer((request, response) => {
  if (request.url === '/client.js') { response.setHeader('Content-Type','application/javascript'); response.end(script); }
  else if (request.url === '/controls.js') { response.setHeader('Content-Type','application/javascript'); response.end(controls); }
  else if (request.url === '/') { response.setHeader('Content-Type','text/html'); response.end(index); }
  else { response.writeHead(404); response.end(); }
});
await new Promise((resolve,reject) => server.once('error',reject).listen(0,'127.0.0.1',resolve));
// A local UDP binding responder stands in for the consented STUN hostname; these tests never use it live.
const stun = createSocket('udp4');
let stunRequests = 0;
stun.on('message',(msg,peer) => {
  if (msg.length < 20 || msg.readUInt16BE(0) !== 1 || msg.readUInt32BE(4) !== 0x2112a442) return;
  stunRequests++;
  const reply = Buffer.alloc(32);
  reply.writeUInt16BE(0x101,0); reply.writeUInt16BE(12,2); msg.copy(reply,4,4,20);
  reply.writeUInt16BE(0x20,20); reply.writeUInt16BE(8,22); reply[25] = 1;
  reply.writeUInt16BE(peer.port ^ 0x2112,26);
  const octets = peer.address.split('.').map(Number);
  for (let i=0; i<4; i++) reply[28+i] = octets[i] ^ reply[4+i];
  stun.send(reply, peer.port, peer.address);
});
await new Promise((resolve,reject) => stun.once('error',reject).bind(0,'127.0.0.1',resolve));
const browsers = [];
const origin = 'http://127.0.0.1:' + server.address().port;
const turnFixture=process.env.MESSENGER_LOCAL_TURN_FIXTURE
  ? JSON.parse(await readFile(process.env.MESSENGER_LOCAL_TURN_FIXTURE,'utf8')) : null;
try {
  for (let i = 0; i < 2; i++) browsers.push(await chromium.launch({
    executablePath: process.env.CHROME_EXECUTABLE || undefined, headless: true,
    args: ['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream','--autoplay-policy=no-user-gesture-required'],
  }));
  const cases=turnFixture?[[false,[true,true]],[true,[true,true]]]:[[false,[false,false]],[true,[true,false]],[false,[false,true]]];
  for (const [video, consent] of cases) {
    const previousRequests = stunRequests;
    const contexts = await Promise.all(browsers.map(browser => browser.newContext({permissions:['camera','microphone']})));
    try {
      const pages = await Promise.all(contexts.map(context => context.newPage()));
      const failures = [];
      for (const [i,page] of pages.entries()) {
        await page.exposeFunction('testSend', async message => {
          await pages[1-i].evaluate(data => window.callReceive(JSON.parse(data)),message);
        });
        await page.exposeFunction('testFailure', reason => failures.push(reason));
        await page.addInitScript(({stunPort,turn}) => {
          window.testTracks = [];
          const get = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
          navigator.mediaDevices.getUserMedia = async (...args) => {
            const stream = await get(...args);
            window.testTracks.push(...stream.getTracks());
            return stream;
          };
          const Peer = window.RTCPeerConnection;
          window.RTCPeerConnection = class extends Peer {
            constructor(config) {
              window.requestedIceServers = config.iceServers;
              if (config.iceServers.length) {
                const expected=turn ? [turn] : [{urls:'stun:stun.cloudflare.com:3478'}];
                if(turn && config.iceTransportPolicy !== 'relay')throw Error('Relay privacy disabled');
                if (JSON.stringify(config.iceServers) !== JSON.stringify(expected)) {
                  throw Error('Unexpected ICE service');
                }
                if(!turn)config={...config,iceServers:[{urls:'stun:127.0.0.1:'+stunPort}]};
              }
              super(config);
              window.testPeer = this;
            }
          };
          window.receivedGestures = [];
          window.MessengerCall = {ready:()=>{},callActivity:(seat,token)=>window.receivedGestures.push([seat,token]),send:window.testSend,failure:window.testFailure,status(status){window.testStatus=status;}};
        }, {stunPort:stun.address().port,turn:turnFixture?.[i]});
        await page.goto(origin);
      }
      await pages[0].evaluate(([v,stun,turn]) => window.callStart(true,v,stun,turn,Boolean(turn)),[video,consent[0],turnFixture?.[0]]);
      assert.equal(await pages[0].evaluate(()=>window.testTracks.length),0,'no capture before answer');
      assert.equal(stunRequests,previousRequests,'no STUN before acceptance');
      await pages[1].evaluate(([v,stun,turn]) => window.callStart(false,v,stun,turn,Boolean(turn)),[video,consent[1],turnFixture?.[1]]);
      const deadline = Date.now() + 45_000;
      let endpoints;
      do {
        assert.deepEqual(failures,[]);
        endpoints = await Promise.all(pages.map(page => page.evaluate(async () => {
          const inbound = window.testPeer ? [...(await window.testPeer.getStats()).values()]
            .filter(report => report.type === 'inbound-rtp' && report.bytesReceived > 0 && report.packetsReceived > 0)
            .map(report => report.kind) : [];
          return {status:window.testStatus ?? 'waiting', inbound};
        })));
        const kinds = video ? ['audio','video'] : ['audio'];
        if (endpoints.every(endpoint => endpoint.status === 'connected' && kinds.every(kind => endpoint.inbound.includes(kind)))) break;
        if (Date.now() >= deadline) assert.fail('No bidirectional media before timeout: '+JSON.stringify(endpoints));
        await new Promise(resolve => setTimeout(resolve,100));
      } while (true);
      assert.deepEqual(failures,[]);
      await Promise.all(pages.map(p=>p.waitForFunction(()=>window.receivedGestures.some(([s,v])=>s===0&&v==='ready'),undefined,{timeout:8000})));
      await pages[0].evaluate(()=>window.VellivexCallControls.share('up'));
      await pages[1].evaluate(()=>window.VellivexCallControls.share('clap'));
      for(const [i,p] of pages.entries()) await p.waitForFunction(token=>
        window.receivedGestures.some(([s,v])=>s===0&&v===token),i===0?'clap':'up',{timeout:6000});
      for (const [i,page] of pages.entries()) {
        if(turnFixture) {
          const types=await page.evaluate(async()=>{
            const stats=await window.testPeer.getStats();
            const transport=[...stats.values()].find(s=>s.type==='transport' && s.selectedCandidatePairId);
            const pair=stats.get(transport?.selectedCandidatePairId);
            return [stats.get(pair?.localCandidateId)?.candidateType, stats.get(pair?.remoteCandidateId)?.candidateType];
          });
          assert.deepEqual(types,['relay','relay'],'selected ICE pair must use the media relay at both ends');
        } else {
          assert.deepEqual(await page.evaluate(()=>window.requestedIceServers),consent[i]?[{urls:'stun:stun.cloudflare.com:3478'}]:[]);
        }
      }
      if (turnFixture) assert.equal(stunRequests,previousRequests,'relay-only fixture does not need STUN');
      else if (consent.some(Boolean)) assert.ok(stunRequests > previousRequests, 'consented local STUN contact');
      else assert.equal(stunRequests,previousRequests,'STUN off by default');
      for (const page of pages) {
        assert.equal(await page.evaluate(()=>{window.callMute(true);return window.testTracks.find(t=>t.kind==='audio').enabled;}),false);
        if (video) {
          assert.equal(await page.evaluate(() => {
            window.callCamera(false);
            return window.testTracks.find(t => t.kind === 'video').readyState;
          }), 'ended', 'camera device released while audio remains active');
          await page.evaluate(() => window.callCamera(true));
          await page.waitForFunction(() => window.testPeer.getSenders().some(s => s.track?.kind === 'video' &&
            s.track.readyState === 'live' && s.track !== window.testTracks.find(t => t.kind === 'video')));
        }
        assert.equal(await page.evaluate(()=>{window.callStop();return window.testTracks.every(t=>t.readyState==='ended');}),true);
      }
      console.log('Passed two-peer '+(video?'video and audio':'audio')+' media, consent, mute and track release.'+
        (turnFixture?' Both selected ICE candidates were authenticated TURN allocations.':''));
    } finally { await Promise.all(contexts.map(context=>context.close())); }
  }
} finally {
  await Promise.all(browsers.map(browser => browser.close()));
  await new Promise(resolve => server.close(resolve));
  await new Promise(resolve => stun.close(resolve));
}
