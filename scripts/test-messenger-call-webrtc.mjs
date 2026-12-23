// Two separate Chromium processes run the same camera/microphone client shipped in the Android APK.
// Run with the repository's pinned Playwright and CHROME_EXECUTABLE or an installed Playwright Chromium.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createSocket } from 'node:dgram';
import { chromium } from 'playwright';
import { randomBytes } from 'node:crypto';
import { library, media } from './messenger-call-worker.mjs';

const assets = new URL('../apps/messenger/android/app/src/main/assets/messenger-call/', import.meta.url);
const index = await readFile(new URL('index.html', assets));
const script = await readFile(new URL('client.js', assets));
const controls = await readFile(new URL('controls.js', assets));
const server = createServer((request, response) => {
  if (request.url === '/client.js') { response.setHeader('Content-Type','application/javascript'); response.end(script); }
  else if (request.url === '/media-library.js') { response.setHeader('Content-Type','application/javascript'); response.end(library); }
  else if (request.url === '/media.js') { response.setHeader('Content-Type','application/javascript'); response.end(media); }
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
const tcpFallback=process.env.MESSENGER_TEST_TURN_TCP_ONLY === '1';
const turnCase=turnFixture && process.env.MESSENGER_TEST_TURN_CASE;
try {
  for (let i = 0; i < 2; i++) browsers.push(await chromium.launch({
    executablePath: process.env.CHROME_EXECUTABLE || undefined, headless: true,
    args: ['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream','--autoplay-policy=no-user-gesture-required',
      // The local coturn fixture binds only to loopback. An isolated test
      // runner can also opt in when there is no non-loopback interface.
      ...(turnFixture || process.env.MESSENGER_TEST_LOOPBACK === '1' ? ['--allow-loopback-in-peer-connection'] : [])],
  }));
  const relayCases = new Map([
    ['voice',[false,[true,true]]],['video',[true,[true,true]]],
    ['caller',[true,[true,true],[null,'audioOnly'],false,-1,'caller']],
    ['recipient',[true,[true,true],[null,'audioOnly'],false,-1,'recipient']],
    ['caller-outage',[true,[true,true],[null,'audioOnly'],false,-1,'caller']],
    ['recipient-outage',[true,[true,true],[null,'audioOnly'],false,-1,'recipient']],
    ['pair',[false,[true,true],[null,null],true]],
    ['pair-udp-tcp',[false,[true,true],[null,null],true]],
    ['pair-tcp-udp',[false,[true,true],[null,null],true]],
    ['both-silent',[false,[true,true]]],['caller-silent',[false,[true,true]]],['recipient-silent',[false,[true,true]]],
  ]);
  if (turnCase) assert.ok(relayCases.has(turnCase),'Unknown TURN fixture case');
  const cases=turnFixture ? (turnCase?[relayCases.get(turnCase)]:[...relayCases.values()].slice(0,4)) : [
    [false,[false,false]],[true,[true,false]],[false,[false,true]],
    [true,[false,false],['ringing',null]],
    [true,[false,false],[null,'awaitOffer']],
    [true,[false,false],['prestart','prestart']],
    [true,[false,false],['racing','denied']],
    [false,[false,false],[null,null],true],
    [false,[false,false],[null,null],false,0],
    [true,[false,false],[null,null],false,1],
    ...['caller','recipient'].map(side=>[true,[false,false],[null,'audioOnly'],false,-1,side]),
  ];
  for (const [video, consent, pauses = [null,null], loseRoutes = false, hideCandidates = -1, handoff = false] of cases) {
    // The named side receives no initial packets. Stop only the opposite
    // sender, preserving a real authenticated ICE pair and data channel.
    const silent=['caller','recipient'].map(side=>turnCase==='both-silent'||turnCase===side+'-silent');
    const noAudio=silent.some(Boolean);
    const retryPair=Boolean(turnFixture && loseRoutes);
    const available=turnCase==='pair-udp-tcp' ? ['udp','tcp'] : turnCase==='pair-tcp-udp' ? ['tcp','udp'] : null;
    const expectTcp=silent.map(stalled=>tcpFallback || stalled);
    const previousRequests = stunRequests;
    const contexts = await Promise.all(browsers.map(browser => browser.newContext({permissions:['camera','microphone']})));
    try {
      const pages = await Promise.all(contexts.map(context => context.newPage()));
      const failures = [], signals = [[],[]];
      for (const [i,page] of pages.entries()) {
        await page.exposeFunction('testSend', async message => {
          const event = JSON.parse(message);
          signals[i].push(event.type + (event.restart ? '-restart' : ''));
          if (turnFixture && event.sdp) {
            const rows=event.sdp.split(/\r?\n/).filter(line=>line.startsWith('a=candidate:'));
            assert.ok(rows.length && rows.every(line=>/ typ relay(?: |$)/.test(line)),
              'a relay call signalled an unexpected candidate');
          }
          if (loseRoutes && event.sdp && !event.restart) {
            // Simulate a Wi-Fi path that vanishes after answer. The original
            // descriptions have no usable path. The retry uses real ICE.
            event.sdp = event.sdp.replace(/^a=candidate:.*\r?\n/gm,'');
          }
          await pages[1-i].evaluate(data => window.callReceive(data),event);
        });
        await page.exposeFunction('testFailure', reason => failures.push(reason));
        await page.addInitScript(({stunPort,turn,pause,hide,expectTcp,retryPair,available,holdSender}) => {
          window.testTracks = [];
          window.testStates = [];
          window.testForeground = pause !== 'prestart';
          window.testCaptures = [];
          window.testPause = () => { window.testForeground = false; window.callCamera(false); };
          const get = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
          navigator.mediaDevices.getUserMedia = async (...args) => {
            const camera = Boolean(args[0].video);
            if (camera && !window.testForeground) throw Error('Background camera request');
            window.testCaptures.push(camera);
            if (camera && window.testCaptures.length === 1 && pause === 'denied') {
              window.testPause();
              throw new DOMException('Simulated privacy transition', 'NotAllowedError');
            }
            const stream = await get(...args);
            window.testTracks.push(...stream.getTracks());
            if (camera && window.testCaptures.length === 1 && pause === 'racing') window.testPause();
            return stream;
          };
          const Peer = window.RTCPeerConnection;
          window.requestedRelays = [];
          function checkRelay(config) {
            const index = window.requestedRelays.length;
            if (config.iceTransportPolicy !== 'relay' || index > (expectTcp || retryPair ? 1 : 0))
              throw Error('Unexpected relay policy or extra allocation attempt');
            const urls = index === 1 && retryPair ? [turn.urls[1],turn.urls[0]] : [turn.urls[index]];
            const expected = {...turn,urls};
            if (JSON.stringify(config.iceServers) !== JSON.stringify([expected]))
              throw Error('Unexpected ICE service');
            window.requestedRelays.push(urls.map(url=>url.endsWith('=tcp')?'tcp':'udp'));
          }
          window.RTCPeerConnection = class extends Peer {
            setConfiguration(config) {
              if (retryPair) throw Error('No-pair retry must replace the original transport');
              if (turn) checkRelay(config);
              return super.setConfiguration(config);
            }
            // Mask only the first local candidate list on one endpoint.
            // The other endpoint may already have a peer-reflexive route.
            async setLocalDescription(description) {
              this.hide = hide;
              hide = false;
              if (holdSender && !this.held) {
                this.held = true;
                window.heldSender = this.getSenders().find(sender=>sender.track?.kind==='audio');
                window.heldMic = window.heldSender.track;
                await window.heldSender.replaceTrack(null);
              }
              return super.setLocalDescription(description);
            }
            get localDescription() {
              const value = super.localDescription;
              if (!value || !this.hide) return value;
              window.maskedRoute = true;
              return {type:value.type,sdp:value.sdp.replace(/^a=candidate:.*\r?\n/gm,'')};
            }
            constructor(config) {
              if(config.encodedInsertableStreams!==true) throw Error('Missing encoded frame protection');
              window.requestedIceServers = config.iceServers;
              if (turn) checkRelay(config);
              else if (config.iceServers.length) {
                const expected=[{urls:'stun:stun.cloudflare.com:3478'}];
                if (JSON.stringify(config.iceServers) !== JSON.stringify(expected)) {
                  throw Error('Unexpected ICE service');
                }
                config={...config,iceServers:[{urls:'stun:127.0.0.1:'+stunPort}]};
              }
              if (turn && window.testPeer && window.testPeer.signalingState !== 'closed')
                throw Error('Parallel relay transports');
              // Only the fixture restricts the allowed allocation, after checking
              // both original URLs, credentials and policy. The unmasked pair
              // case also exercises both allocations together. Never fake stats.
              if (available && window.testPeer) {
                const urls=config.iceServers[0].urls.filter(url=>url.endsWith('?transport='+available));
                if (urls.length!==1) throw Error('Missing expected TURN transport');
                config={...config,iceServers:[{...turn,urls}]};
              }
              super(config);
              if (!window.firstPeer) window.firstPeer=this;
              window.testPeer = this;
            }
          };
          window.receivedGestures = [];
          window.playbackStates = [];
          window.MessengerCall = {ready:()=>{},callActivity:(seat,token)=>window.receivedGestures.push([seat,token]),
            canCaptureCamera:()=>window.testForeground, cameraUnavailable:()=>{},
            playbackPaused:paused=>window.playbackStates.push(paused),
            send:window.testSend,failure:window.testFailure,status(status){window.testStatus=status;window.testStates.push(status);}};
        }, {stunPort:stun.address().port,turn:turnFixture?.[i],pause:pauses[i],hide:hideCandidates===i,
          expectTcp:expectTcp[i],retryPair,available:available?.[i],holdSender:silent[1-i]});
        await page.goto(origin);
      }
      const mediaKeys = [0,1].map(()=>randomBytes(32).toString('base64url'));
      const start = i => pages[i].evaluate(([outgoing,v,stun,turn,pause,keys]) => {
        window.callStart(outgoing,v,stun,turn,Boolean(turn),pause !== 'prestart',pause === 'audioOnly',false,false,keys);
        if (pause === 'ringing' || pause === 'awaitOffer') window.testPause();
      },[i===0,video,consent[i],turnFixture?.[i],pauses[i],[mediaKeys[i],mediaKeys[1-i]]]);
      await start(0);
      assert.equal(await pages[0].evaluate(()=>window.testTracks.length),0,'no capture before answer');
      assert.equal(stunRequests,previousRequests,'no STUN before acceptance');
      await start(1);
      const deadline = Date.now() + 45_000;
      let endpoints, restored=false, sawInitial=false;
      do {
        assert.deepEqual(failures,[]);
        endpoints = await Promise.all(pages.map(page => page.evaluate(async () => {
          const stats = window.testPeer && await window.testPeer.getStats();
          const inbound = stats ? [...stats.values()]
            .filter(report => report.type === 'inbound-rtp' && report.bytesReceived > 0 && report.packetsReceived > 0)
            .map(report => report.kind) : [];
          const transport=stats && [...stats.values()].find(s=>s.type==='transport' && s.selectedCandidatePairId);
          const pair=stats?.get(transport?.selectedCandidatePairId);
          return {status:window.testStatus ?? 'waiting', inbound,
            protocol:stats?.get(pair?.localCandidateId)?.relayProtocol};
        })));
        // WebRTC can recover audio before the async bridge callback for
        // the second SDP arrives. Require both signals and live media.
        const replied = !(loseRoutes || noAudio) || (signals[0].includes('offer-restart') && signals[1].includes('answer-restart'));
        if (noAudio && !restored) {
          if (!signals[0].includes('offer-restart') && endpoints.every((endpoint,i)=>
            endpoint.protocol==='udp' && endpoint.inbound.includes('audio')===!silent[i])) sawInitial=true;
          if (replied && endpoints.every((endpoint,i)=>endpoint.protocol===(expectTcp[i]?'tcp':'udp'))) {
            assert.ok(sawInitial,'the initial UDP pair must have the injected audio loss');
            for(const [i,page] of pages.entries())if(silent[1-i]){
              await page.evaluate(()=>window.heldSender.replaceTrack(window.heldMic));
            }
            restored=true;
          }
        }
        if (replied && endpoints.every((endpoint,i) => endpoint.status === 'connected' && endpoint.inbound.includes('audio') &&
            (!video || pauses[1-i] || endpoint.inbound.includes('video')))) break;
        if (Date.now() >= deadline) assert.fail('No bidirectional media before timeout: '+JSON.stringify(endpoints));
        await new Promise(resolve => setTimeout(resolve,100));
      } while (true);
      assert.deepEqual(failures,[]);
      // Real audio must play on an independent element, including when video
      // starts muted or changes during a call. Never infer output from RTP only.
      for (const page of pages) {
        await page.waitForFunction(() => {
          const sound = document.getElementById('remote');
          return sound.tagName === 'AUDIO' && !sound.paused && !sound.muted && sound.currentTime > 0 &&
            sound.srcObject?.getTracks().length === 1 && sound.srcObject.getAudioTracks()[0]?.readyState === 'live';
        }, undefined, {timeout:8000});
        assert.equal(await page.evaluate(() => {
          window.testAudioStream = document.getElementById('remote').srcObject;
          const picture = document.getElementById('picture');
          return picture.muted && !picture.srcObject?.getAudioTracks().length &&
            Array.from(document.querySelectorAll('video')).every(el=>el.muted);
        }),true);
      }
      if (!video && !loseRoutes && hideCandidates < 0) {
        const sentBeforePause = signals.map(events=>[...events]);
        await pages[1].evaluate(()=>{ window.callMute(true); document.getElementById('remote').pause(); });
        await pages[1].waitForFunction(()=>window.playbackStates.at(-1)===true,undefined,{timeout:5000});
        await pages[1].evaluate(()=>window.callResumeAudio());
        await pages[1].waitForFunction(()=>window.playbackStates.at(-1)===false &&
          !document.getElementById('remote').paused,undefined,{timeout:5000});
        assert.equal(await pages[1].evaluate(()=>window.testTracks.find(track=>track.kind==='audio').enabled),false);
        assert.deepEqual(await pages[1].evaluate(()=>window.testCaptures),[false]);
        assert.deepEqual(signals,sentBeforePause);
        await pages[1].evaluate(()=>window.callMute(false));
      }
      if (hideCandidates >= 0) {
        assert.equal(await pages[hideCandidates].evaluate(()=>window.maskedRoute),true);
        for (const page of pages) assert.deepEqual(await page.evaluate(()=>window.testCaptures),[video]);
      }
      if (loseRoutes || noAudio) {
        if(noAudio)assert.ok(restored);
        assert.deepEqual(signals,[['offer','offer-restart'],['accept','answer','answer-restart']]);
        for (const page of pages) assert.deepEqual(await page.evaluate(()=>window.testCaptures),[false]);
      }
      for (const [i,pause] of pauses.entries()) if (pause) {
        const page = pages[i];
        assert(!endpoints[1-i].inbound.includes('video'),'Video leaked during audio negotiation');
        const requested = await page.evaluate(()=>window.testCaptures);
        assert.deepEqual(requested,pause==='racing'?[true]:pause==='denied'?[true,false]:[false]);
        assert.equal(await page.evaluate(() => {
          window.testForeground = true;
          return window.testTracks.every(t=>t.kind==='audio'||t.readyState==='ended') &&
            window.testPeer.getSenders().every(s=>s.track?.kind!=='video');
        }),true,'An interrupted camera remained active');
        await page.waitForTimeout(300);
        assert.deepEqual(await page.evaluate(()=>window.testCaptures),requested,'Wake restarted the camera');
        await page.evaluate(()=>window.callCamera(true));
        if (pause === 'audioOnly') {
          await page.evaluate(()=>window.callSwitchCamera());
          assert.deepEqual(await page.evaluate(()=>window.testCaptures),[false]);
          continue;
        }
        const resumeLimit=Date.now()+12000;
        while (!await pages[1-i].evaluate(async()=> {
          const stats = await window.testPeer.getStats();
          const tracks = [...stats.values()].filter(x=>x.type==='inbound-rtp' && x.bytesReceived>0);
          return tracks.some(x=>x.kind==='video'&&x.framesDecoded>0) && tracks.some(x=>x.kind==='audio') &&
            document.getElementById('remote').srcObject?.getAudioTracks().some(t=>t.readyState==='live');
        })) {
          assert.deepEqual(failures,[]);
          if (Date.now()>=resumeLimit) assert.fail('No decoded video after the explicit camera restart');
          await new Promise(resolve=>setTimeout(resolve,100));
        }
      }
      if (handoff) {
        // Only the endpoint that loses audio gets the Android network hint.
        // The opposite direction keeps receiving audio over the original ICE pair.
        const receiver=handoff==='caller'?0:1;
        const sender=1-receiver;
        await Promise.all(pages.map(p=>p.waitForFunction(()=>window.receivedGestures.some(([s,v])=>s===0&&v==='ready'),undefined,{timeout:8000})));
        await Promise.all(pages.map(page=>page.evaluate(() => {
          window.originalPeer = window.testPeer;
          window.hints = [];
          const send = RTCDataChannel.prototype.send;
          RTCDataChannel.prototype.send = function(token) {
            if (['stall','check','still'].includes(token)) window.hints.push(token);
            return send.call(this,token);
          };
          window.audioPackets = async () => [...(await window.testPeer.getStats()).values()]
            .filter(row=>row.type==='inbound-rtp' && row.kind==='audio')
            .reduce((total,row)=>total+row.packetsReceived,0);
        })));
        await pages[receiver].evaluate(()=>window.callMute(true));
        await pages[sender].evaluate(async()=>{
          window.beforeStall = await window.audioPackets();
          window.sender = window.testPeer.getSenders().find(sender=>sender.track?.kind==='audio');
          window.originalMic = window.sender.track;
          await window.sender.replaceTrack(null);
        });
        // Drain packets in flight before sending the network hint.
        await pages[0].waitForTimeout(650);
        const outage = turnCase && turnCase.endsWith('-outage');
        if (outage) {
          await contexts[receiver].setOffline(true);
          await pages[receiver].waitForFunction(()=>navigator.onLine===false,undefined,{timeout:3000});
        }
        await pages[receiver].evaluate(()=>{window.callNetworkChanged(); window.callNetworkChanged();});
        if (outage) {
          await pages[receiver].waitForTimeout(4500);
          assert.equal(signals[0].includes('offer-restart'),false);
          assert.equal(await pages[receiver].evaluate(()=>window.testStatus),'reconnecting');
          await contexts[receiver].setOffline(false);
          await pages[receiver].waitForFunction(()=>navigator.onLine===true,undefined,{timeout:3000});
          await pages[receiver].evaluate(()=>window.callNetworkChanged());
        }
        const until = Date.now()+20000;
        while (!signals[1].includes('answer-restart')) {
          assert.deepEqual(failures,[]);
          if (Date.now()>=until) assert.fail('A stale established path did not complete ICE recovery');
          await new Promise(resolve=>setTimeout(resolve,100));
        }
        assert.deepEqual(signals,[['offer','offer-restart'],['accept','answer','answer-restart']]);
        assert.equal(await pages[receiver].evaluate(()=>window.testStatus),'reconnecting',
          'Old packet counts must not end recovery while incoming audio is absent');
        assert.ok(await pages[sender].evaluate(async()=>await window.audioPackets()>window.beforeStall));
        assert.deepEqual(await Promise.all(pages.map(page=>page.evaluate(()=>window.hints))),
          receiver===1?[['check'],['stall','still']]:[[],[]]);
        for (const page of pages) await page.evaluate(async()=>{window.beforeRestore = await window.audioPackets();});
        await pages[sender].evaluate(()=>window.sender.replaceTrack(window.originalMic));
        const recoveryDeadline=Date.now()+12000;
        while (true) {
          const resumed = await Promise.all(pages.map(page=>page.evaluate(async()=>
            window.testStatus==='connected' && window.testStates.filter(s=>s==='connected').length>=2 &&
            await window.audioPackets()>window.beforeRestore)));
          if (resumed.every(Boolean)) break;
          assert.deepEqual(failures,[]);
          if (Date.now()>=recoveryDeadline) assert.fail('Audio did not resume on both peers after handoff');
          await new Promise(resolve=>setTimeout(resolve,100));
        }
        assert.deepEqual(failures,[]);
        assert.equal(await pages[receiver].evaluate(()=>window.testTracks.find(t=>t.kind==='audio').enabled),false);
        assert.equal(await pages[0].evaluate(()=>window.testStates.includes('reconnecting')),true);
        for (const [i,page] of pages.entries()) {
          assert.equal(await page.evaluate(()=>window.testPeer===window.originalPeer),true);
          assert.deepEqual(await page.evaluate(()=>window.testCaptures),[i===0]);
        }
        await pages[1].evaluate(()=>{window.callCamera(true); window.callSwitchCamera();});
        assert.deepEqual(await pages[1].evaluate(()=>window.testCaptures),[false]);
        assert.equal(await pages[1].evaluate(()=>window.testPeer.getSenders().every(s=>s.track?.kind!=='video')),true);
      }
      await Promise.all(pages.map(p=>p.waitForFunction(()=>window.receivedGestures.some(([s,v])=>s===0&&v==='ready'),undefined,{timeout:8000})));
      await pages[0].evaluate(()=>window.VellivexCallControls.share('up'));
      await pages[1].evaluate(()=>window.VellivexCallControls.share('clap'));
      for(const [i,p] of pages.entries()) await p.waitForFunction(token=>
        window.receivedGestures.some(([s,v])=>s===0&&v===token),i===0?'clap':'up',{timeout:6000});
      for (const [i,page] of pages.entries()) {
        if(turnFixture) {
          const requested=retryPair ? [['udp'],['tcp','udp']] : expectTcp[i] ? [['udp'],['tcp']] : [['udp']];
          assert.deepEqual(await page.evaluate(()=>window.requestedRelays),requested);
          const allowed=available ? [available[i]] : requested.at(-1);
          assert.ok(allowed.includes(endpoints[i].protocol),'unexpected transport to the TURN server');
          if(noAudio || loseRoutes)assert.equal(await page.evaluate(()=>window.testPeer!==window.firstPeer),retryPair || expectTcp[i]);
          assert.deepEqual(await page.evaluate(()=>window.testCaptures),[video && pauses[i]!=='audioOnly']);
          const types=await page.evaluate(async()=>{
            const stats=await window.testPeer.getStats();
            const transport=[...stats.values()].find(s=>s.type==='transport' && s.selectedCandidatePairId);
            const pair=stats.get(transport?.selectedCandidatePairId);
            return [stats.get(pair?.localCandidateId)?.candidateType, stats.get(pair?.remoteCandidateId)?.candidateType,
              pair?.state, pair?.nominated, stats.get(pair?.localCandidateId)?.relayProtocol];
          });
          assert.deepEqual(types,['relay','relay','succeeded',true,endpoints[i].protocol],
            'the selected relay pair must stay nominated and keep its transport');
        } else {
          assert.deepEqual(await page.evaluate(()=>window.requestedIceServers),consent[i]?[{urls:'stun:stun.cloudflare.com:3478'}]:[]);
        }
      }
      if (turnFixture) assert.equal(stunRequests,previousRequests,'relay-only fixture does not need STUN');
      else if (consent.some(Boolean)) assert.ok(stunRequests > previousRequests, 'consented local STUN contact');
      else assert.equal(stunRequests,previousRequests,'STUN off by default');
      for (const [i,page] of pages.entries()) {
        assert.equal(await page.evaluate(()=>{window.callMute(true);return window.testTracks.find(t=>t.kind==='audio').enabled;}),false);
        if (video && pauses[i] !== 'audioOnly') {
          assert.equal(await page.evaluate(() => {
            window.previousVideo = window.testPeer.getSenders().find(s=>s.track?.kind==='video').track;
            window.callCamera(false);
            return window.previousVideo.readyState;
          }), 'ended', 'camera device released while audio remains active');
          await page.evaluate(() => window.callCamera(true));
          await page.waitForFunction(() => window.testPeer.getSenders().some(s => s.track?.kind === 'video' &&
            s.track.readyState === 'live' && s.track !== window.previousVideo));
        }
      }
      for (const page of pages) {
        assert.equal(await page.evaluate(() => {
          const sound = document.getElementById('remote');
          const picture = document.getElementById('picture');
          return !sound.paused && !sound.muted && sound.srcObject === window.testAudioStream &&
            sound.srcObject.getTracks().length === 1 && picture.muted && !picture.srcObject?.getAudioTracks().length;
        }),true,'Camera operations must preserve the exact audio stream and one audible player');
      }
      for (const page of pages) {
        assert.equal(await page.evaluate(()=>{window.callStop();return window.testTracks.every(t=>t.readyState==='ended');}),true);
        assert.equal(await page.evaluate(()=>!document.getElementById('remote').srcObject &&
          !document.getElementById('picture').srcObject),true);
      }
      console.log('Passed two-peer '+(video?'video and audio':'audio')+' media, consent, mute and track release.'+
        (handoff?' Recovered a '+handoff+' audio interruption with mute and camera-free answer intact.':
        pauses.some(Boolean)?' Camera pauses '+JSON.stringify(pauses)+' and explicit resume.':'')+
        (hideCandidates>=0?' Recovered after temporarily hiding local candidates on endpoint '+hideCandidates+'.':'')+
        (loseRoutes?' Recovered from initial route loss with one ICE restart and no new capture.':'')+
        (retryPair?' Selected TURN transports (caller, recipient) '+endpoints.map(e=>e.protocol).join(', ')+'.':'')+
        (noAudio?' Recovered '+turnCase+' on the existing capture with one ICE restart.':'')+
        (turnFixture?' Both selected ICE candidates were authenticated TURN allocations.':''));
    } finally { await Promise.all(contexts.map(context=>context.close())); }
  }
} finally {
  await Promise.all(browsers.map(browser => browser.close()));
  await new Promise(resolve => server.close(resolve));
  await new Promise(resolve => stun.close(resolve));
}
