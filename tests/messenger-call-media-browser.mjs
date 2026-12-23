// Offline browser exercise for the bundled LiveKit implementation. Test the
// complete worker queue and both direction keys without STUN, TURN or peers.
// The two scripts/test-messenger-*.mjs WebRTC suites cover real RTP exchange.
import { createRequire } from 'node:module';
import { randomBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
import { library,media } from '../scripts/messenger-call-worker.mjs';
const {chromium} = createRequire(import.meta.url)('playwright');
const assets = new URL('../apps/messenger/android/app/src/main/assets/messenger-call/',import.meta.url);
const key = () => randomBytes(32).toString('base64url');
const browser = await chromium.launch({executablePath:process.env.CHROME_EXECUTABLE, args:[
  '--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream','--disable-background-networking',
]});
const origin = 'https://appassets.androidplatform.net';
async function phone(mode) {
  const page=await browser.newPage();
  page.setDefaultTimeout(10000);
  await page.route('**/*', async route=>{
    const url=new URL(route.request().url());
    if(url.origin!==origin) return route.abort();
    const name=url.pathname.substring(1);
    let body;
    if(name==='call.html') body=readFileSync(new URL('index.html',assets));
    if(['client.js','controls.js'].includes(name)) body=readFileSync(new URL(name,assets));
    if(name==='media.js') body=media;
    if(name==='media-library.js' && mode!=='missing') body=library;
    if(!body) return route.abort();
    return route.fulfill({status:200,contentType:name.endsWith('.html')?'text/html':'application/javascript',body});
  });
  await page.addInitScript(mode=>{
    const state=window.report={queue:[],ready:false,failures:[],capture:0};
    window.MessengerCall={
      ready(){state.ready=true;},send(raw){state.queue.push(JSON.parse(raw));},
      status(){},failure(reason){state.failures.push(reason);},canCaptureCamera(){return true;},
    };
    const capture=navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    navigator.mediaDevices.getUserMedia=(...args)=>{state.capture++;return capture(...args);};
    if(mode==='unsupported') RTCRtpSender.prototype.createEncodedStreams=undefined;
    if(mode==='fixture') {
      // Synthetic frame objects cannot transfer JS methods. Supply the normal
      // WebRTC metadata accessor at the input boundary, inside the worker.
      // No changes to key setup or to the SDK encode/decode functions.
      let source;
      Object.defineProperty(window,'VellivexFrameSource',{configurable:true,
        set(value){source=value;}, get(){return source+'\n;('+metadata.toString()+')();';}});
      function metadata() {
        const receive=self.onmessage;
        self.onmessage=event=>{
          const {kind,data}=event.data;
          if(kind==='encode'||kind==='decode') data.readableStream=data.readableStream.pipeThrough(new TransformStream({
            transform(frame,controller) {
              Object.defineProperty(frame,'getMetadata',{value:()=>({
                synchronizationSource:frame.type?100:200,payloadType:frame.type?96:111,
              })});
              controller.enqueue(frame);
            },
          }));
          receive(event);
        };
      }
    }
  },mode);
  await page.goto(origin+'/call.html');
  await page.waitForFunction(()=>report.ready);
  return page;
}
async function unavailable(mode) {
  const page=await phone(mode);
  await page.evaluate(keys=>{
    callStart(true,true,false,null,false,true,false,false,false,keys);
    callReceive({type:'accept'});
  },[key(),key()]);
  await page.waitForFunction(()=>report.failures.length);
  const result=await page.evaluate(()=>report);
  assert.deepEqual(result.failures,['protection']);
  assert.equal(result.capture,0);
  assert.equal(result.queue.length,0);
  await page.close();
}
async function attachment() {
  const page=await phone('native');
  const result=await page.evaluate(async keys=>{
    let errors=0;
    const frames=await VellivexMedia(keys,'Vellivex direct media 2',()=>{errors++;});
    const other=await VellivexMedia(keys.slice().reverse(),'Vellivex direct media 2',()=>{errors++;});
    const pc=new RTCPeerConnection({encodedInsertableStreams:true,iceServers:[]});
    const peer=new RTCPeerConnection({encodedInsertableStreams:true,iceServers:[]});
    try {
      pc.addTransceiver('audio');
      pc.addTransceiver('video');
      frames.attach(pc);
      frames.attach(pc);
      const offer=await pc.createOffer();
      const {sdp}=offer;
      await pc.setLocalDescription(offer);
      // Answering without a camera creates a new receiver after the offer.
      // It must get a decoder before allowing the answer to leave the page.
      const mic=await navigator.mediaDevices.getUserMedia({audio:true,video:false});
      peer.addTrack(mic.getAudioTracks()[0],mic);
      other.attach(peer);
      await peer.setRemoteDescription(offer);
      other.attach(peer);
      const answer=await peer.createAnswer();
      await peer.setLocalDescription(answer);
      await pc.setRemoteDescription(answer);
      frames.attach(pc);
      mic.getTracks().forEach(t=>t.stop());
      return [errors,pc.getSenders().length,peer.getReceivers().length,
        sdp.includes('opus/48000'),sdp.includes('VP8/90000'),sdp.includes('H264/'),
        peer.getTransceivers().some(t=>t.receiver.track.kind==='video'&&t.currentDirection==='recvonly')];
    } finally {pc.close();peer.close();frames.close();other.close();}
  },[key(),key()]);
  assert.deepEqual(result,[0,2,2,true,true,false,true]);
  await page.close();
}
async function transform(mode) {
  const page=await phone('fixture');
  const result=await page.evaluate(async ({mode,a,b,c})=>{
    const failures=[];
    const sender=await VellivexMedia([a,b],'link A',()=>failures.push('sender'));
    const receiver=await VellivexMedia([b,mode==='wrong-key'?c:a],mode==='different-link'?'link B':'link A',()=>failures.push('receiver'));
    const endpoint=kind=>{
      const outgoing=new TransformStream();
      const written=[];
      return {kind,track:{kind},written,source:outgoing.writable.getWriter(),
        createEncodedStreams(){return {readable:outgoing.readable,writable:new WritableStream({write(value){written.push(value);}})};}};
    };
    const link=()=>{
      const slots=['audio','video'].map(kind=>({
        sender:endpoint(kind),receiver:endpoint(kind),setCodecPreferences(codecs){if(!codecs.length)throw Error();},
      }));
      return {slots,getConfiguration:()=>({encodedInsertableStreams:true}),getTransceivers:()=>slots,
        getSenders:()=>slots.map(s=>s.sender),getReceivers:()=>slots.map(s=>s.receiver)};
    };
    const wait=async values=>{
      for(let i=0;i<250 && !values.length && !failures.length;i++)await new Promise(r=>setTimeout(r,10));
      return values.shift();
    };
    try {
      const first=link(),second=link();
      sender.attach(first);
      receiver.attach(second);
      let decoded=0;
      for(const [i,slot] of first.slots.entries()) {
        const plaintext=crypto.getRandomValues(new Uint8Array(256));
        const frame={timestamp:3116000+i,data:plaintext.slice().buffer};
        if(i) frame.type='key';
        await slot.sender.source.write(frame);
        const wire=await wait(slot.sender.written);
        if(!wire || wire.data.byteLength<=plaintext.length ||
          new Uint8Array(wire.data).subarray(12,200).every((v,j)=>v===plaintext[j+12])) throw Error('Unprotected frame');
        if(mode==='tamper') new Uint8Array(wire.data)[20]^=1;
        const target=second.slots[i].receiver;
        await target.source.write(wire);
        const clear=await wait(target.written);
        if(!clear)break;
        if(clear.data.byteLength!==plaintext.length ||
          !new Uint8Array(clear.data).every((v,j)=>v===plaintext[j])) throw Error('Wrong decoded frame');
        decoded++;
      }
      return [decoded,failures];
    } finally {sender.close();receiver.close();}
  },{mode,a:key(),b:key(),c:key()});
  assert.deepEqual(result,mode==='valid'?[2,[]]:[0,['receiver']],mode);
  await page.close();
}
try {
  await unavailable('unsupported');
  await unavailable('missing');
  console.log('Missing worker and unsupported WebRTC rejected before capture');
  await attachment();
  console.log('LiveKit attached to Chromium audio and video RTP senders and receivers');
  for(const mode of ['valid','wrong-key','different-link','tamper']) {
    await transform(mode);
    console.log('LiveKit synthetic audio/video frame check passed: '+mode);
  }
} finally {await browser.close();}
